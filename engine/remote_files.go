package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"

	"dev.axiomcap/remote"
)

const (
	maxTransfers  = 32
	transferLimit = sessionFileLimit // separate upload and download pools
	chunkLimit    = remote.FileChunkBytes
	maxChunkInput = remote.FileInput
	fileLifetime  = 30 * time.Minute // idle time, renewed on successful chunks
)

// One pool per paired computer. Unlink on creation so that even process death leaves
// no readable copy behind. The host supplies the private directory; a client
// filename is display metadata and is never used to open a file.
type transferPool struct {
	mu    sync.Mutex
	files map[string]*transfer
}

type transfer struct {
	file                   *os.File
	id, upload, name, kind string
	size, written          int
	expires                int64
	timer                  *time.Timer
	claim                  *diskClaim
	reading                bool
}

type stageChunk struct {
	Upload string     `json:"uploadId"`
	Name   string     `json:"name"`
	Size   int        `json:"size"`
	Offset int        `json:"offset"`
	Data   uploadData `json:"data"`
}

// []byte's default decoder also accepts a JSON array of integers.
type uploadData []byte

func (b *uploadData) UnmarshalJSON(raw []byte) error {
	var encoded string
	if json.Unmarshal(raw, &encoded) != nil || len(encoded) == 0 || len(encoded) > base64.StdEncoding.EncodedLen(chunkLimit) ||
		strings.ContainsAny(encoded, "\r\n") {
		return errReadInvalid
	}
	data, err := base64.StdEncoding.Strict().DecodeString(encoded)
	if err != nil {
		return errReadInvalid
	}
	*b = data
	return nil
}

type readChunk struct {
	File   string `json:"fileId"`
	Offset int    `json:"offset"`
}

type fileChunk struct {
	File    string `json:"fileId"`
	Size    int    `json:"size"`
	Next    int    `json:"next"`
	Expires int64  `json:"expiresMs"`
	Data    []byte `json:"data,omitempty"`
}

func temporaryFile(root string) (*os.File, error) {
	if !filepath.IsAbs(root) {
		return nil, errStorage
	}
	if err := os.MkdirAll(root, 0700); err != nil {
		return nil, storageFailure(err)
	}
	f, err := os.CreateTemp(root, ".transfer-")
	if err != nil {
		return nil, storageFailure(err)
	}
	if os.Remove(f.Name()) != nil {
		f.Close()
		return nil, errStorage
	}
	return f, nil
}

func (b *transferPool) discardLocked(t *transfer) {
	t.timer.Stop()
	delete(b.files, t.id)
	t.claim.release()
	t.file.Close()
}

func (b *transferPool) close() {
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, t := range b.files {
		b.discardLocked(t)
	}
}

func (b *transferPool) admitLocked(uploads bool, size int) error {
	total, count := 0, 0
	now := time.Now().UnixMilli()
	for _, t := range b.files {
		if !t.reading && t.expires <= now {
			b.discardLocked(t)
			continue
		}
		if (t.upload != "") == uploads {
			total += t.size
			count++
		}
	}
	if count >= maxTransfers || total+size > transferLimit {
		return errReadBusy
	}
	return nil
}

func (p *remotePeer) keepFileLocked(t *transfer) {
	b := &p.files
	if b.files == nil {
		b.files = make(map[string]*transfer)
		context.AfterFunc(p.ctx, b.close)
	}
	t.id = uid()
	b.files[t.id] = t
	b.renewLocked(t)
}

func (b *transferPool) renewLocked(t *transfer) {
	t.expires = time.Now().Add(fileLifetime).UnixMilli()
	if t.timer != nil {
		t.timer.Reset(fileLifetime)
		return
	}
	t.timer = time.AfterFunc(fileLifetime, func() {
		b.mu.Lock()
		defer b.mu.Unlock()
		// A callback queued just before Reset must not discard an active
		// transfer. A reader pins its descriptor until the pass completes.
		if b.files[t.id] != t || t.reading {
			return
		}
		if wait := time.Until(time.UnixMilli(t.expires)); wait > 0 {
			t.timer.Reset(wait)
		} else {
			b.discardLocked(t)
		}
	})
}

func (p *remotePeer) stage(q stageChunk) (fileChunk, error) {
	var empty fileChunk
	if !operationID.MatchString(q.Upload) || q.Size < 1 || q.Size > transferLimit || q.Offset < 0 || len(q.Data) < 1 || len(q.Data) > chunkLimit || q.Offset > q.Size-len(q.Data) ||
		q.Name == "" || len(q.Name) > 256 || !utf8.ValidString(q.Name) || strings.ContainsAny(q.Name, "/\\:") ||
		strings.TrimSpace(q.Name) != q.Name || strings.IndexFunc(q.Name, func(r rune) bool { return unicode.IsControl(r) || unicode.Is(unicode.Cf, r) }) >= 0 {
		return empty, errReadInvalid
	}
	kind := strings.TrimPrefix(strings.ToLower(filepath.Ext(q.Name)), ".")
	if kind == "axcap" {
		kind = "json"
	}
	var limit int
	switch kind {
	case "proto":
		limit = protoSourceLimit
	case "protoset":
		limit = protoSetLimit
	default:
		var err error
		limit, err = importLimit(kind)
		if err != nil {
			return empty, err
		}
	}
	if q.Size > limit {
		return empty, errReadInvalid
	}
	b := &p.files
	b.mu.Lock()
	defer b.mu.Unlock()
	if p.revoked() {
		return empty, errUnauthorized
	}
	var t *transfer
	for _, v := range b.files {
		if v.upload == q.Upload {
			t = v
			break
		}
	}
	if t == nil {
		if q.Offset != 0 {
			return empty, errReadMissing
		}
		if err := b.admitLocked(true, q.Size); err != nil {
			return empty, err
		}
		claim, err := p.reader.e.remote.space.reserve(p.reader.root, int64(q.Size))
		if err != nil {
			return empty, err
		}
		f, err := temporaryFile(p.reader.root)
		if err != nil {
			claim.release()
			return empty, err
		}
		t = &transfer{file: f, upload: q.Upload, name: q.Name, kind: kind, size: q.Size, claim: claim}
		p.keepFileLocked(t)
	}
	if t.name != q.Name || t.size != q.Size || q.Offset > t.written || t.reading || time.Now().UnixMilli() >= t.expires {
		return empty, errReadRevision
	}
	if q.Offset < t.written {
		// An upload can resume after an interrupted chunk response. No
		// previously accepted byte can ever change under an existing ID.
		buf := make([]byte, len(q.Data))
		if _, err := t.file.ReadAt(buf, int64(q.Offset)); err != nil || !bytes.Equal(buf, q.Data) {
			return empty, errReadRevision
		}
	} else {
		if err := t.claim.take(len(q.Data)); err != nil {
			b.discardLocked(t)
			return empty, err
		}
		if _, err := t.file.WriteAt(q.Data, int64(q.Offset)); err != nil {
			b.discardLocked(t)
			return empty, storageFailure(err)
		}
		t.written += len(q.Data)
	}
	b.renewLocked(t)
	return fileChunk{File: t.id, Size: t.size, Next: t.written, Expires: t.expires}, nil
}

type uploadView struct {
	*io.SectionReader
	pool *transferPool
	file *transfer
}

func (v *uploadView) finish() int64 {
	b, t := v.pool, v.file
	b.mu.Lock()
	defer b.mu.Unlock()
	t.reading = false
	if b.files[t.id] == t {
		b.renewLocked(t)
	}
	return t.expires
}

// Only completed, immutable uploads can be read. A new section reader
// starts at byte zero for each pass and cannot escape the staged extent.
// Revocation still closes the underlying file immediately.
func (p *remotePeer) uploadReader(id string, schema bool) (*uploadView, error) {
	b := &p.files
	b.mu.Lock()
	defer b.mu.Unlock()
	t := b.files[id]
	if t == nil || t.upload == "" || t.size != t.written || time.Now().UnixMilli() >= t.expires || schema != (t.kind == "proto" || t.kind == "protoset") {
		return nil, errReadMissing
	}
	if p.revoked() {
		return nil, errUnauthorized
	}
	if t.reading {
		return nil, errReadBusy
	}
	t.reading = true
	t.timer.Stop()
	return &uploadView{io.NewSectionReader(t.file, 0, int64(t.size)), b, t}, nil
}

func (p *remotePeer) uploadedSchema(id string) (schemaFile, int64, error) {
	r, err := p.uploadReader(id, true)
	if err != nil {
		return schemaFile{}, 0, err
	}
	data := make([]byte, r.Size())
	_, err = io.ReadFull(r, data)
	expires := r.finish()
	if err != nil {
		return schemaFile{}, 0, errStorage
	}
	return schemaFile{r.file.name, data}, expires, nil
}

func (p *remotePeer) releaseFiles(ids ...string) {
	b := &p.files
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, id := range ids {
		if t := b.files[id]; t != nil {
			b.discardLocked(t)
		}
	}
}

// Only completed exports can be read. Upload handles cannot
// be used for download, nor can another peer guess its way into this pool.
func (p *remotePeer) download(q readChunk) (fileChunk, error) {
	b := &p.files
	b.mu.Lock()
	defer b.mu.Unlock()
	if p.revoked() {
		return fileChunk{}, errUnauthorized
	}
	t := b.files[q.File]
	if t == nil || t.upload != "" || time.Now().UnixMilli() >= t.expires {
		return fileChunk{}, errReadMissing
	}
	if q.Offset < 0 || q.Offset >= t.size {
		return fileChunk{}, errReadInvalid
	}
	data := make([]byte, min(chunkLimit, t.size-q.Offset))
	if _, err := t.file.ReadAt(data, int64(q.Offset)); err != nil {
		return fileChunk{}, errStorage
	}
	b.renewLocked(t)
	return fileChunk{File: t.id, Size: t.size, Next: q.Offset + len(data), Expires: t.expires, Data: data}, nil
}

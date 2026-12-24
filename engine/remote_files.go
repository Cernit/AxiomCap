package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	maxTransfers  = 32
	chunkLimit    = 192 << 10
	maxChunkInput = 257 << 10
	fileLifetime  = 5 * time.Minute
)

// One pool per grant. Unlink on creation so that even process death leaves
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
	if !filepath.IsAbs(root) || os.MkdirAll(root, 0700) != nil {
		return nil, errStorage
	}
	f, err := os.CreateTemp(root, ".transfer-")
	if err != nil {
		return nil, errStorage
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
	t.file.Close()
}

func (b *transferPool) close() {
	b.mu.Lock()
	defer b.mu.Unlock()
	for _, t := range b.files {
		b.discardLocked(t)
	}
}

func (b *transferPool) usageLocked(uploads bool) (total, count int) {
	for _, t := range b.files {
		if (t.upload != "") == uploads {
			total += t.size
			count++
		}
	}
	return
}

func (p *remotePeer) keepFileLocked(t *transfer) {
	b := &p.files
	if b.files == nil {
		b.files = make(map[string]*transfer)
		context.AfterFunc(p.ctx, b.close)
	}
	t.id = uid()
	t.expires = min(p.info.ExpiresMs, time.Now().Add(fileLifetime).UnixMilli())
	b.files[t.id] = t
	t.timer = time.AfterFunc(time.Until(time.UnixMilli(t.expires)), func() {
		b.mu.Lock()
		defer b.mu.Unlock()
		if b.files[t.id] == t {
			b.discardLocked(t)
		}
	})
}

func (p *remotePeer) stage(q stageChunk) (fileChunk, error) {
	var empty fileChunk
	if !operationID.MatchString(q.Upload) || q.Size < 1 || q.Size > sessionFileLimit || q.Offset < 0 || len(q.Data) < 1 || len(q.Data) > chunkLimit || q.Offset > q.Size-len(q.Data) ||
		q.Name == "" || len(q.Name) > 256 || !utf8.ValidString(q.Name) || strings.ContainsAny(q.Name, "/\\:") ||
		strings.TrimSpace(q.Name) != q.Name || strings.IndexFunc(q.Name, func(r rune) bool { return unicode.IsControl(r) || unicode.Is(unicode.Cf, r) }) >= 0 {
		return empty, errReadInvalid
	}
	kind := strings.ToLower(filepath.Ext(q.Name))
	action := "session_import"
	limit := sessionFileLimit
	switch kind {
	case ".json", ".axcap":
	case ".har":
		limit = harLimit
	case ".proto":
		action, limit = "schema_import", protoSourceLimit
	case ".protoset":
		action, limit = "schema_import", protoSetLimit
	default:
		return empty, errReadInvalid
	}
	if !p.permits(action) {
		return empty, errReadForbidden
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
		total, count := b.usageLocked(true)
		if count >= maxTransfers || total+q.Size > sessionFileLimit {
			return empty, errReadBusy
		}
		f, err := temporaryFile(p.reader.root)
		if err != nil {
			return empty, err
		}
		t = &transfer{file: f, upload: q.Upload, name: q.Name, kind: kind, size: q.Size}
		p.keepFileLocked(t)
	}
	if t.name != q.Name || t.size != q.Size || q.Offset > t.written || time.Now().UnixMilli() >= t.expires {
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
		if _, err := t.file.WriteAt(q.Data, int64(q.Offset)); err != nil {
			b.discardLocked(t)
			return empty, errStorage
		}
		t.written += len(q.Data)
	}
	return fileChunk{File: t.id, Size: t.size, Next: t.written, Expires: t.expires}, nil
}

// Caller must re-read at confirmation. File identity alone is not consent.
func (p *remotePeer) uploaded(id string, schema bool) (schemaFile, int64, error) {
	b := &p.files
	b.mu.Lock()
	defer b.mu.Unlock()
	t := b.files[id]
	if t == nil || t.upload == "" || t.size != t.written || time.Now().UnixMilli() >= t.expires || schema != (t.kind == ".proto" || t.kind == ".protoset") {
		return schemaFile{}, 0, errReadMissing
	}
	if p.revoked() {
		return schemaFile{}, 0, errUnauthorized
	}
	data := make([]byte, t.size)
	if _, err := t.file.ReadAt(data, 0); err != nil {
		return schemaFile{}, 0, errStorage
	}
	return schemaFile{t.name, data}, t.expires, nil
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

// Only exports that passed phone review can be read. Upload handles cannot
// be used for download, nor can another peer guess its way into this pool.
func (p *remotePeer) download(q readChunk) (fileChunk, error) {
	if !p.permits("session_export") {
		return fileChunk{}, errReadForbidden
	}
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
	return fileChunk{File: t.id, Size: t.size, Next: q.Offset + len(data), Expires: t.expires, Data: data}, nil
}

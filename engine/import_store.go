package main

import (
	"bytes"
	"cmp"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
)

// A preview needs only timestamp and cache cost per row. During commit,
// offsets let us recover the bounded working set from the private recording.
type importPosition struct {
	at, offset int64
	weight     int
}

type sessionImport struct {
	importReport
	root, session string
	marks         []moment
	hosts         map[[32]byte]struct{}
	positions     []importPosition
	rows          []Exchange // only the cache window, or small in-memory practice data
	practiceBytes int
	paired        *remoteImport
	frameBytes    int64
	writer        *recordWriter
	buffer        []byte
}

func (b *sessionImport) close() {
	if w := b.writer; w != nil {
		w.closeTail()
		if w.f != nil {
			w.f.Close()
		}
		os.RemoveAll(w.dir)
	}
}

func (b *sessionImport) stage() error {
	temp, err := stageDirectory(b.root)
	if err != nil {
		return err
	}
	b.writer, err = (recordStore{temp}).importWriter(b.session)
	if err != nil {
		os.RemoveAll(temp)
	} else if b.paired != nil {
		b.writer.space = b.paired.claim
	}
	return err
}

func (b *sessionImport) add(x Exchange) error {
	if b.paired != nil && b.paired.peer.revoked() {
		return errUnauthorized
	}
	if b.Count >= maxFrames {
		return errors.New("会话超过 150000 条记录，请拆分后导入")
	}
	if x.Host != "" {
		// No arbitrary-length host strings are kept for the whole import.
		b.hosts[sha256.Sum256([]byte(x.Host))] = struct{}{}
	}
	p := importPosition{at: x.At, weight: x.weight()}
	if b.writer != nil {
		p.offset = b.writer.pos
		if err := b.writer.appendImport(x); err != nil {
			return err
		}
	} else if b.paired != nil {
		// Estimate the on-disk representation rather than charging the
		// input twice. Base64 tails shrink, small HAR rows can expand.
		x.describeRecord()
		raw, err := json.Marshal(x)
		if err != nil || len(raw) > maxFrame {
			return errReadInvalid
		}
		index, err := json.Marshal(makeDiskIndex(x, b.frameBytes))
		if err != nil || len(index) > 64<<10 {
			return errReadInvalid
		}
		n := int64(frameHeader + len(index) + len(raw))
		b.frameBytes += n
		b.diskBytes += n
	} else if b.root == "" {
		// Practice has no archive to page back from.
		b.practiceBytes += p.weight
		if len(b.rows) >= rowLimit || b.practiceBytes > byteLimit {
			return errReadScope
		}
		b.rows = append(b.rows, x)
	}
	b.positions = append(b.positions, p)
	b.Count++
	return nil
}

func (w *recordWriter) stagedRow(pos int64) (Exchange, error) {
	var x Exchange
	h, err := readFrame(w.f, pos)
	if err != nil || w.readPart(w.f, h, false, &x) != nil || x.ID != string(h.header[:24]) || x.Session != w.meta.ID {
		return Exchange{}, errRecording
	}
	return x, nil
}

// Retain the stable chronological import order, including third-party HARs
// with entries out of order. Rewrite only preview frames when needed. Body
// files are already keyed by final IDs and never need to be copied.
func (b *sessionImport) sort() error {
	less := func(a, b importPosition) int { return cmp.Compare(a.at, b.at) }
	if slices.IsSortedFunc(b.positions, less) {
		return nil
	}
	slices.SortStableFunc(b.positions, less)
	if b.writer == nil {
		b.diskBytes += b.frameBytes // both frame files coexist during sorting
		slices.SortStableFunc(b.rows, func(x, y Exchange) int { return cmp.Compare(x.At, y.At) })
		return nil
	}
	old := b.writer
	name := filepath.Join(old.dir, ".unsorted")
	if err := os.Rename(old.f.Name(), name); err != nil {
		return err
	}
	w, err := old.importWriter(b.session)
	if err != nil {
		return err
	}
	defer old.f.Close()
	old.seen = nil // the replacement writer rebuilds its own per-ID counts
	b.writer = w
	w.space = old.space
	w.meta.Bytes = old.meta.Bytes - old.pos
	for i, p := range b.positions {
		if b.paired != nil && b.paired.peer.revoked() {
			return errUnauthorized
		}
		x, err := old.stagedRow(p.offset)
		if err != nil {
			return err
		}
		b.positions[i].offset = w.pos
		if err := w.appendImport(x); err != nil {
			return err
		}
	}
	return os.Remove(name)
}

// Select the same recent suffix on preview and commit. A large import
// should never need more room in the engine than opening its saved history.
func (b *sessionImport) window(maxRows, maxBytes int) (int, int) {
	count, weight := 0, 0
	for i := len(b.positions) - 1; i >= 0 && count < maxRows; i-- {
		next := weight + b.positions[i].weight
		if next > maxBytes {
			break
		}
		count++
		weight = next
	}
	return count, weight
}

func (b *sessionImport) finish() error {
	if b.Count == 0 {
		return errRecording
	}
	if err := b.sort(); err != nil {
		return err
	}
	b.Hosts = len(b.hosts)
	b.hosts = nil
	b.MomentCount = len(b.marks)
	count, _ := b.window(rowLimit, byteLimit)
	b.Cached = count
	if b.root == "" && b.Count != count {
		return errReadScope
	}
	if w := b.writer; w != nil {
		if err := w.finishImport(b.Hosts, b.marks); err != nil {
			return err
		}
		b.rows = make([]Exchange, 0, count)
		for _, p := range b.positions[b.Count-count:] {
			x, err := w.stagedRow(p.offset)
			if err != nil {
				return err
			}
			b.rows = append(b.rows, x)
		}
	}
	return nil
}

// encoding/base64 accepts two padded strings back-to-back if the second
// starts on a decoder buffer boundary. Preserve whole-string validation
// across arbitrary pipe reads without retaining the encoded text.
type base64Input struct {
	io.Reader
	padded bool
}

func (r *base64Input) Read(p []byte) (int, error) {
	n, err := r.Reader.Read(p)
	start := 0
	if !r.padded {
		start = bytes.IndexByte(p[:n], '=')
		if start < 0 {
			return n, err
		}
		r.padded = true
	}
	for _, c := range p[start:n] {
		if c != '=' && c != '\r' && c != '\n' {
			return 0, base64.CorruptInputError(start)
		}
	}
	return n, err
}

func decodeBody(text io.Reader) io.Reader {
	return base64.NewDecoder(base64.StdEncoding, &base64Input{Reader: text})
}

// Only the initial page belongs in an Exchange. Each subsequent page has
// the same size and CRC framing as live traffic, including a short last page.
type importedBody struct {
	preview []byte
	size    int
}

func (b *sessionImport) readBody(id, side string, data io.Reader) (importedBody, error) {
	var body importedBody
	if b.buffer == nil {
		b.buffer = make([]byte, tailChunk)
	}
	for {
		// Keep the decoder's own unexpected EOF distinct from an ordinary
		// short final block. A truncated Base64 quartet must never succeed.
		n, end := 0, false
		for n < len(b.buffer) {
			m, err := data.Read(b.buffer[n:])
			n += m
			if err == io.EOF {
				end = true
				break
			}
			if err != nil {
				return body, err
			}
		}
		if body.size+n > maxStoredBody {
			return body, errors.New("单侧 HTTP 正文超过 64 MiB")
		}
		if body.size == 0 {
			body.preview = slices.Clone(b.buffer[:n])
		} else if n > 0 && b.writer != nil {
			if err := b.writer.appendChunk(recordEvent{tail: id + "." + side, chunk: b.buffer[:n]}); err != nil {
				return body, err
			}
		}
		body.size += n
		if end {
			break
		}
	}
	if w := b.writer; w != nil && w.tailFile != nil {
		f := w.tailFile
		w.tailFile = nil
		err := f.Sync()
		closeErr := f.Close()
		if err != nil {
			return body, err
		}
		if closeErr != nil {
			return body, closeErr
		}
	}
	if suffix := body.size - bodyLimit; b.paired != nil && b.writer == nil && suffix > 0 {
		b.diskBytes += int64(suffix + ((suffix+tailChunk-1)/tailChunk)*chunkHeader)
	}
	return body, nil
}

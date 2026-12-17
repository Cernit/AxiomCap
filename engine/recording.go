package main

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Continuous capture is opt-in. The network path only hands immutable snapshots
// to a bounded queue. Never wait on a slow disk while holding the engine lock.
const (
	recordQueueBytes = 24 << 20
	maxFrames        = 150000
	maxFrame         = 4 << 20
	frameHeader      = 24 + 4 + 4 // random record id and encrypted index/payload lengths
	tailChunk        = 64 << 10
)

var (
	recordID      = regexp.MustCompile("^[0-9a-f]{24}$")
	errRecording  = errors.New("持续抓包文件损坏，或无法使用本机密钥解密")
	errRecordFull = errors.New("已达存储上限，后续仅保留内存记录")
)

type recordingOptions struct {
	Dir       string
	Key       []byte
	BudgetMiB int
	BodyKiB   int
}

func (o recordingOptions) valid() bool {
	return filepath.IsAbs(o.Dir) && len(o.Key) == 32 && o.BudgetMiB >= 16 && o.BudgetMiB <= 4096 &&
		o.BodyKiB >= 64 && o.BodyKiB <= 8192
}

type recordingStatus struct {
	Flagged, High, Unchecked           int
	Moments                            []moment `json:",omitempty"`
	ID, Target, Backend, Issue         string
	Started, Ended, Bytes, Limit       int64
	Count, Missed, BodyMisses, BodyKiB int
	Closing, Active                    bool
}

type recordEvent struct {
	row   *Exchange
	tail  string
	chunk []byte
	cost  int64
}

type recorder struct {
	// This lock protects only enqueue and close, never file I/O.
	mu                 sync.Mutex
	closed             bool
	queue              chan recordEvent
	done               chan struct{}
	pending            atomic.Int64
	missed, bodyMisses atomic.Int64
	status             atomic.Pointer[recordingStatus]
	moments            atomic.Pointer[[]moment]
	stopped            atomic.Bool
}

// Use a per-recording key. GCM generates a new nonce for every frame. The
// associated data binds ciphertext to its file, offset and record ID.
type recordStore struct {
	dir  string
	aead cipher.AEAD
}

func openStore(root, id string, key []byte) (recordStore, error) {
	if !recordID.MatchString(id) || !filepath.IsAbs(root) || len(key) != 32 {
		return recordStore{}, errRecording
	}
	sub, err := hkdf.Key(sha256.New, key, []byte(id), "dev.axiomcap.recording.1", 32)
	if err != nil {
		return recordStore{}, err
	}
	defer clear(sub)
	block, err := aes.NewCipher(sub)
	if err != nil {
		return recordStore{}, err
	}
	a, err := cipher.NewGCMWithRandomNonce(block)
	return recordStore{filepath.Join(root, id), a}, err
}

func (s recordStore) metadata() (recordingStatus, error) {
	var m recordingStatus
	b, err := readLimitedFile(filepath.Join(s.dir, "info"), 128<<10)
	if err != nil {
		return m, errRecording
	}
	raw, err := s.aead.Open(nil, nil, b, []byte("info"))
	if err != nil || json.Unmarshal(raw, &m) != nil || m.ID != filepath.Base(s.dir) {
		return m, errRecording
	}
	return m, nil
}

func (s recordStore) writeMeta(m recordingStatus) error {
	raw, err := json.Marshal(m)
	if err != nil {
		return err
	}
	temp := filepath.Join(s.dir, ".info")
	if err = os.WriteFile(temp, s.aead.Seal(nil, nil, raw, []byte("info")), 0600); err != nil {
		return err
	}
	return os.Rename(temp, filepath.Join(s.dir, "info"))
}

func readLimitedFile(name string, n int64) ([]byte, error) {
	f, err := os.Open(name)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	return io.ReadAll(io.LimitReader(f, n+1))
}

func (r *recorder) state() recordingStatus {
	m := *r.status.Load()
	m.Missed = int(r.missed.Load())
	m.BodyMisses = int(r.bodyMisses.Load())
	m.Closing = r.stopped.Load() && m.Ended == 0
	return m
}

func (e *Engine) startRecordingLocked(o recordingOptions, c Config) {
	r := &recorder{queue: make(chan recordEvent, 2048), done: make(chan struct{})}
	m := recordingStatus{ID: e.session, Target: c.Target, Backend: c.Backend, Started: time.Now().UnixMilli(), Limit: int64(o.BudgetMiB) << 20, BodyKiB: o.BodyKiB}
	r.status.Store(&m)
	if e.recordings == nil {
		e.recordings = map[string]*recorder{}
	}
	e.recordings[m.ID] = r
	e.lastRecorder = r
	go func() {
		r.run(o)
		e.mu.Lock()
		delete(e.recordings, m.ID)
		e.mu.Unlock()
		close(r.done)
	}()
}

func (r *recorder) send(ev recordEvent) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed || r.status.Load().Issue != "" {
		return false
	}
	if r.pending.Add(ev.cost) <= recordQueueBytes {
		select {
		case r.queue <- ev:
			return true
		default:
		}
	}
	r.pending.Add(-ev.cost)
	return false
}

func (r *recorder) close() {
	r.mu.Lock()
	defer r.mu.Unlock()
	if !r.closed {
		r.closed = true
		close(r.queue)
	}
}

func (e *Engine) stopRecordingLocked() {
	r := e.recordings[e.session]
	if r == nil {
		return
	}
	r.stopped.Store(true)
	// Drain any pending findings before sealing the recording, without
	// waiting for JS from a foreground-service stop callback.
	if e.passive.running {
		e.passive.jobs = append(e.passive.jobs, &scanJob{finish: r})
	} else {
		r.close()
	}
}

func (e *Engine) writeRecordLocked(x Exchange) {
	r := e.recordings[x.Session]
	if r == nil || x.Parent != "" || x.Ticket != "" {
		return
	}
	if x.Scan == "pending" {
		x.Scan = "skipped"
	}
	if !r.send(recordEvent{row: &x, cost: int64(1024 + x.weight())}) {
		r.missed.Add(1)
	}
}

// Progress snapshots would otherwise continually replace a growing SSE or
// WebSocket payload. Keep the start and final state, plus a periodic tail.
func (e *Engine) recordProgressLocked(x *Exchange, previous Exchange, existed bool) {
	if e.recordings[x.Session] == nil || x.Scan == "pending" || x.Ticket != "" {
		return
	}
	switch x.State {
	case "等待上游", "模拟延迟", "等待请求", "等待响应", pass, edit, "发送中":
		return
	case "连接中", "传输中", "协议升级", "已连接":
		if existed && previous.State == x.State && x.Duration-previous.writtenAt < 5000 {
			return
		}
	}
	x.writtenAt = x.Duration
	e.writeRecordLocked(*x)
}

// The optional suffix begins exactly at the in-memory preview boundary. A
// refused chunk ends this stream permanently: a missing middle cannot be
// mistaken for a complete body.
type bodyTail struct {
	writer *recorder
	key    string
	left   int
	buf    []byte
}

func (e *Engine) bodyTail(session, id, side string) *bodyTail {
	e.mu.Lock()
	r := e.recordings[session]
	e.mu.Unlock()
	if r == nil {
		return nil
	}
	limit := r.status.Load().BodyKiB << 10
	if limit <= bodyLimit {
		return nil
	}
	return &bodyTail{writer: r, key: id + "." + side, left: limit - bodyLimit}
}

func (t *bodyTail) add(b []byte) {
	if t == nil {
		return
	}
	for len(b) > 0 && t.left > 0 {
		n := min(len(b), tailChunk-len(t.buf), t.left)
		t.buf = append(t.buf, b[:n]...)
		t.left -= n
		b = b[n:]
		if len(t.buf) == tailChunk || t.left == 0 {
			t.flush()
		}
	}
}
func (t *bodyTail) flush() {
	if t == nil || len(t.buf) == 0 {
		return
	}
	if !t.writer.send(recordEvent{tail: t.key, chunk: t.buf, cost: int64(len(t.buf))}) {
		t.writer.bodyMisses.Add(1)
		t.left = 0
	}
	t.buf = nil
}

type diskIndex struct {
	ID, App, Host, Method, Protocol, Path, State string
	At, Offset, Size                             int64
	Code, Issues                                 int
	Severity                                     string
	Partial, Large, Marked                       bool
}

func makeDiskIndex(x Exchange, offset int64) diskIndex {
	code := x.DeliveredCode
	if code == 0 {
		code = x.Code
	}
	path, _, _ := strings.Cut(x.Path, "?")
	if len(path) > 1024 {
		path = path[:1024]
	}
	i := diskIndex{ID: x.ID, App: x.App, Host: x.Host, Method: x.Method, Protocol: x.Protocol, Path: path, State: x.State,
		At: x.At, Offset: offset, Size: x.Size, Code: code, Issues: len(x.Findings), Partial: x.Partial, Marked: x.Highlight != "" || x.Comment != ""}
	if i.Issues > 0 {
		i.Severity = x.Findings[0].Severity
	}
	i.Large = x.Request != nil && x.Request.Size > bodyLimit || x.Response != nil && x.Response.Size > bodyLimit
	return i
}

type diskChecks struct{ flagged, high, incomplete bool }

func (m *recordingStatus) countChecks(c diskChecks, delta int) {
	if c.flagged {
		m.Flagged += delta
	}
	if c.high {
		m.High += delta
	}
	if c.incomplete {
		m.Unchecked += delta
	}
}

type recordWriter struct {
	recordStore
	f      *os.File
	pos    int64
	seen   map[string]diskChecks
	frames int
	meta   recordingStatus
}

func (w *recordWriter) appendRow(x Exchange) error {
	if !recordID.MatchString(x.ID) {
		return errRecording
	}
	if w.frames >= maxFrames {
		return errRecordFull
	}
	payload, err := json.Marshal(x)
	if err != nil || len(payload) > maxFrame {
		return errRecording
	}
	summary, err := json.Marshal(makeDiskIndex(x, w.pos))
	if err != nil || len(summary) > 64<<10 {
		return errRecording
	}
	var header [frameHeader]byte
	copy(header[:], x.ID)
	overhead := w.aead.Overhead()
	binary.BigEndian.PutUint32(header[24:], uint32(len(summary)+overhead))
	binary.BigEndian.PutUint32(header[28:], uint32(len(payload)+overhead))
	total := frameHeader + len(summary) + len(payload) + 2*overhead
	if w.meta.Bytes+int64(total) > w.meta.Limit {
		return errRecordFull
	}
	b := make([]byte, 0, total)
	b = append(b, header[:]...)
	b = w.aead.Seal(b, nil, summary, frameAAD("index", w.pos, header[:]))
	b = w.aead.Seal(b, nil, payload, frameAAD("row", w.pos, header[:]))
	if _, err = w.f.Write(b); err != nil {
		return err
	}
	w.pos += int64(total)
	w.meta.Bytes += int64(total)
	w.frames++
	if old, ok := w.seen[x.ID]; ok {
		w.meta.countChecks(old, -1)
	} else {
		w.meta.Count++
	}
	next := diskChecks{flagged: len(x.Findings) > 0, high: len(x.Findings) > 0 && x.Findings[0].Severity == "high", incomplete: x.Scan != "" && x.Scan != "done"}
	w.seen[x.ID] = next
	w.meta.countChecks(next, 1)
	return nil
}

func frameAAD(name string, pos int64, hdr []byte) []byte {
	return append(binary.BigEndian.AppendUint64([]byte(name), uint64(pos)), hdr...)
}

func (w *recordWriter) appendChunk(ev recordEvent) error {
	if len(ev.chunk) > tailChunk || !validSideName(ev.tail) {
		return errRecording
	}
	size := len(ev.chunk) + w.aead.Overhead()
	// Always reserve room for the exchange referencing this suffix.
	if w.meta.Bytes+int64(size+4)+maxFrame > w.meta.Limit {
		return errRecordFull
	}
	f, err := os.OpenFile(filepath.Join(w.dir, ev.tail), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	defer f.Close()
	offset, err := f.Seek(0, io.SeekEnd)
	if err != nil {
		return err
	}
	header := binary.BigEndian.AppendUint32(nil, uint32(size))
	b := w.aead.Seal(header, nil, ev.chunk, frameAAD(ev.tail, offset, header))
	if _, err = f.Write(b); err != nil {
		return err
	}
	w.meta.Bytes += int64(len(b))
	return nil
}

func validSideName(name string) bool {
	id, side, _ := strings.Cut(name, ".")
	return recordID.MatchString(id) && (side == "req" || side == "res")
}

func (r *recorder) run(o recordingOptions) {
	m := r.state()
	m.Closing = false // transient state, never store it on disk
	s, err := openStore(o.Dir, m.ID, o.Key)
	if err != nil || !o.valid() || os.MkdirAll(o.Dir, 0700) != nil || os.Mkdir(s.dir, 0700) != nil {
		r.failed(m)
		return
	}
	f, err := os.OpenFile(filepath.Join(s.dir, "traffic"), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		r.failed(m)
		return
	}
	defer f.Close()
	w := recordWriter{recordStore: s, f: f, seen: make(map[string]diskChecks), meta: m}
	var marks *[]moment
	flush := func(done bool) {
		marks = r.moments.Load()
		if marks != nil {
			w.meta.Moments = *marks
		}
		w.meta.Missed = int(r.missed.Load())
		w.meta.BodyMisses = int(r.bodyMisses.Load())
		if done {
			w.meta.Ended = time.Now().UnixMilli()
		}
		if f.Sync() != nil || s.writeMeta(w.meta) != nil {
			w.meta.Issue = "无法写入持续抓包文件，请检查存储空间"
		}
		status := w.meta
		status.Moments = nil
		r.status.Store(&status)
	}
	flush(false)
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	dirty := false
	// A later, shorter chunk may still fit after we reject a full block. Never
	// append it across the gap, even when the row itself can still be stored.
	blocked := make(map[string]bool)
	for {
		select {
		case <-tick.C:
			if dirty || r.moments.Load() != marks {
				flush(false)
				dirty = false
			}
		case ev, ok := <-r.queue:
			if !ok {
				flush(true)
				return
			}
			if w.meta.Issue == "" {
				if ev.row != nil {
					err = w.appendRow(*ev.row)
				} else if blocked[ev.tail] {
					r.pending.Add(-ev.cost)
					continue
				} else {
					err = w.appendChunk(ev)
				}
				if err != nil {
					if ev.row == nil && errors.Is(err, errRecordFull) {
						blocked[ev.tail] = true
						r.bodyMisses.Add(1)
					} else {
						if errors.Is(err, errRecordFull) {
							w.meta.Issue = errRecordFull.Error()
						} else {
							w.meta.Issue = "持续抓包写入失败，后续仅保留内存记录"
						}
						r.missed.Add(1)
						flush(false)
					}
				}
			} else {
				r.missed.Add(1)
			}
			r.pending.Add(-ev.cost)
			dirty = true
		}
	}
}

func (r *recorder) failed(m recordingStatus) {
	m.Issue = "无法创建持续抓包文件，当前仅保留内存记录"
	status := m
	r.status.Store(&status)
	for ev := range r.queue {
		r.pending.Add(-ev.cost)
		r.missed.Add(1)
	}
	m.Ended = time.Now().UnixMilli()
	r.status.Store(&m)
}

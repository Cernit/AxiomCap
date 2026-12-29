package main

import (
	"encoding/binary"
	"encoding/json"
	"errors"
	"hash/crc32"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"dev.axiomcap/engine/internal/packets"
	"dev.axiomcap/remote"
)

// Live traffic hands immutable snapshots to a bounded queue. Disk I/O must
// never hold the engine lock or delay network forwarding. The app supplies its
// private, backup-excluded directory for every capture.
const (
	recordQueueBytes = 24 << 20
	recordQueueRows  = 2048
	maxStoredBody    = remote.MaxStoredBodyBytes
	maxFrames        = 150000
	maxFrame         = 4 << 20
	frameHeader      = 24 + 4 + 4 + 4 + 4 // record ID, index/payload lengths and CRCs
	chunkHeader      = 4 + 4              // size and CRC of an unencoded body chunk
	tailChunk        = 64 << 10
)

var (
	recordID      = regexp.MustCompile("^[0-9a-f]{24}$")
	errRecording  = errors.New("抓包记录不存在或文件损坏")
	errRecordFull = errors.New("已达单次存储上限，后续记录仅在实时列表中显示")
)

type recordingOptions struct {
	Dir             string
	BudgetMiB       int
	BodyKiB         int
	Packets         bool `json:",omitempty"`
	ServerFirstPort int  `json:",omitempty"`
}

func (o recordingOptions) valid() bool {
	return filepath.IsAbs(o.Dir) && o.BudgetMiB >= 16 && o.BudgetMiB <= 4096 &&
		o.BodyKiB >= 64 && o.BodyKiB <= maxStoredBody>>10 &&
		(o.ServerFirstPort == 0 || o.Packets && remote.ValidServerFirstPort(o.ServerFirstPort))
}

type recordingStatus struct {
	Packets                                       *packets.Status        `json:",omitempty"`
	Payloads                                      *packets.PayloadStatus `json:",omitempty"`
	Flagged, High, Unchecked                      int
	Replays, Modified, Blocked, Hits, Annotations int
	Source, App, OfflineTitle                     string
	Sample                                        string `json:",omitempty"`
	HostCount                                     int    `json:",omitempty"`
	Frames                                        int
	Moments                                       []moment `json:",omitempty"`
	ID, Target, Backend, Issue                    string
	Apps                                          *captureApps `json:",omitempty"`
	Started, Ended, Bytes, Limit                  int64
	Count, Missed, BodyMisses, BodyKiB            int
	Closing, Active                               bool
}

// Older Android builds installed closed examples automatically. Edits append
// a frame, including clearing a supplied comment. Keep those sessions visible
// as ordinary imports. Never remove files or infer provenance from their data.
func (m recordingStatus) untouchedSample() bool {
	switch m.Sample {
	case "shop-actions.axcap", "shop.har", "netlab.axcap":
		return m.Count > 0 && m.Frames == m.Count && m.Ended != 0 && m.Issue == "" && m.Missed == 0 && m.BodyMisses == 0
	}
	return false
}

type recordEvent struct {
	checkpoint chan<- recordingCheckpoint
	row        *Exchange
	tail       string
	chunk      []byte
	cost       int64
}

type recorder struct {
	feed     listFeed
	edited   map[string]annotationView   // Notes surviving late completions, protected by Engine.mu.
	streams  map[string]*recordingStream // Active original HTTP bodies, protected by Engine.mu.
	tap      *packets.Tap
	payloads *packets.Tap // application-side streams and datagrams, independent of IP recording
	// This lock protects only enqueue and close, never file I/O.
	mu                 sync.Mutex
	closed             bool
	queue              chan recordEvent
	done               chan struct{}
	pending            atomic.Int64
	checkpoints        atomic.Int32
	peakBytes, refused int64 // protected by mu, per recording, never written to disk
	missed, bodyMisses atomic.Int64
	status             atomic.Pointer[recordingStatus]
	moments            atomic.Pointer[[]moment]
	stopped            atomic.Bool
}

type recordStore struct {
	dir string
}

func openStore(root, id string) (recordStore, error) {
	if !recordID.MatchString(id) || !filepath.IsAbs(root) {
		return recordStore{}, errRecording
	}
	return recordStore{filepath.Join(root, id)}, nil
}

func (s recordStore) metadata() (recordingStatus, error) {
	var m recordingStatus
	b, err := readLimitedFile(filepath.Join(s.dir, "info"), 128<<10)
	if err != nil {
		return m, errRecording
	}
	if json.Unmarshal(b, &m) != nil || m.ID != filepath.Base(s.dir) {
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
	if err = os.WriteFile(temp, raw, 0600); err != nil {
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
	r := &recorder{queue: make(chan recordEvent, recordQueueRows+maxReadSlots), done: make(chan struct{})}
	m := recordingStatus{ID: e.session, Target: c.Target, Apps: c.Apps, Backend: c.Backend,
		Started: time.Now().UnixMilli(), Limit: int64(o.BudgetMiB) << 20, BodyKiB: o.BodyKiB}
	if c.Mode == "debug" && packetBackend(c.Backend) {
		r.payloads = packets.NewPayloadQueue()
		m.Payloads = &packets.PayloadStatus{}
	}
	if o.Packets && c.packetScope() {
		r.tap = packets.NewTap()
		m.Packets = &packets.Status{}
	}
	r.status.Store(&m)
	if e.recordings == nil {
		e.recordings = map[string]*recorder{}
	}
	if s, err := openStore(o.Dir, m.ID); err == nil {
		e.bindHistoryLocked(s)
	}
	e.recordings[m.ID] = r
	e.lastRecorder = r
	go func() {
		r.run(o)
		last := r.state()
		e.mu.Lock()
		// A Repeater request can be the only activity in a capture. Its
		// final response may arrive after the live writer has closed.
		empty := (last.Packets == nil || *last.Packets == (packets.Status{})) &&
			last.Count == 0 && last.Bytes == 0 && last.Missed == 0 &&
			last.BodyMisses == 0 && last.Issue == "" && r.moments.Load() == nil &&
			e.replays[m.ID] == 0 && e.history.pending[m.ID] == nil
		if empty {
			delete(e.history.stores, m.ID)
			e.mu.Unlock()
			// No user-visible session would point to this directory.
			if s, err := openStore(o.Dir, m.ID); err == nil {
				_ = os.RemoveAll(s.dir)
			}
			e.mu.Lock()
		}
		delete(e.recordings, m.ID)
		// The most recent status remains available after Stop. It need
		// not retain the live index, queued references or annotations.
		r.feed.mu.Lock()
		r.feed.log, r.feed.pending, r.edited = nil, nil, nil
		r.feed.mu.Unlock()
		e.historyChangedLocked()
		close(r.done)
		e.mu.Unlock()
	}()
}

func (r *recorder) send(ev recordEvent) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed || r.status.Load().Issue != "" {
		return false
	}
	if r.pending.Load()+ev.cost > recordQueueBytes || len(r.queue) == cap(r.queue) {
		r.refused++
		return false
	}
	if ev.row != nil {
		r.feed.mu.Lock()
		defer r.feed.mu.Unlock()
	}
	r.enqueue(ev)
	return true
}

// All senders hold r.mu and reserve space before calling enqueue. The
// receiver can only free space. Row senders also hold r.feed.mu so an
// immediately completed write cannot race the pending reference.
func (r *recorder) enqueue(ev recordEvent) {
	r.peakBytes = max(r.peakBytes, r.pending.Add(ev.cost))
	if ev.row != nil {
		if r.feed.pending == nil {
			r.feed.pending = make(map[string]*Exchange)
		}
		r.feed.pending[ev.row.ID] = ev.row
	}
	r.queue <- ev
}

// Give readers their own extra slots. Even if the client cancels a request
// before it drains, checkpoints cannot displace any of the original 2048
// data slots. A full or failed recording can still publish a checkpoint.
func (r *recorder) checkpoint(done chan<- recordingCheckpoint) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed || r.checkpoints.Load() >= maxReadSlots {
		return false
	}
	r.checkpoints.Add(1)
	select {
	case r.queue <- recordEvent{checkpoint: done}:
		return true
	default:
		r.checkpoints.Add(-1)
		return false
	}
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
	e.reads.mu.Lock()
	e.reads.dropLiveLocked(func(v *liveSnapshot) bool { return v.writer == r })
	e.reads.mu.Unlock()
	r.tap.Flush(true)
	r.payloads.Flush(true)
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
	if r == nil {
		e.queueChangeLocked(x)
		return
	}
	if x.Ticket != "" || x.isReplay() && r.stopped.Load() {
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
	List                                                listFields `json:",omitzero"`
	ID, App, Host, IP, Method, Protocol, Path, State    string
	At, Offset, Size                                    int64
	Code, Issues                                        int
	Severity                                            string
	Partial, Large, Marked                              bool
	Replay, Modified, Blocked, Hit, Unchecked, LongPath bool `json:",omitempty"`
}

func (x *Exchange) hasLargeBody() bool {
	return x.Request != nil && x.Request.Size > bodyLimit || x.Response != nil && x.Response.Size > bodyLimit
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
	i := diskIndex{ID: x.ID, App: x.App, Host: x.Host, IP: x.IP, Method: x.Method, Protocol: x.Protocol, Path: path, State: x.State,
		At: x.At, Offset: offset, Size: x.Size, Code: code, Issues: len(x.Findings), Partial: x.Partial, Marked: x.Highlight != "" || x.Comment != "",
		Replay: x.isReplay(), Modified: x.RequestAction == edit || x.ResponseAction == edit, Blocked: x.State == "已阻断",
		LongPath: len(path) != len(x.Path), Hit: len(x.Hits) > 0, Unchecked: x.Scan != "" && x.Scan != "done"}
	if i.Issues > 0 {
		i.Severity = x.Findings[0].Severity
	}
	i.Large = x.hasLargeBody()
	i.List = listFieldsOf(&x)
	return i
}

// Progress, annotations and later check results replace the counters,
// but must keep the original order even after the exchange left memory.
type diskChecks struct {
	serial                                                            int64
	flagged, high, incomplete, replay, modified, blocked, hit, marked bool
}

func (i diskIndex) checks() diskChecks {
	return diskChecks{i.List.Serial, i.Issues > 0, i.Severity == "high", i.Unchecked, i.Replay, i.Modified, i.Blocked, i.Hit, i.Marked}
}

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
	if c.replay {
		m.Replays += delta
	}
	if c.modified {
		m.Modified += delta
	}
	if c.blocked {
		m.Blocked += delta
	}
	if c.hit {
		m.Hits += delta
	}
	if c.marked {
		m.Annotations += delta
	}
}

type recordWriter struct {
	recordStore
	f     *os.File
	pos   int64
	seen  map[string]diskChecks
	meta  recordingStatus
	space *diskClaim // paired imports only

	// A 64 MiB body has 1,023 suffix blocks. Reuse one file and scratch
	// buffer on the writer goroutine, even with many concurrent streams.
	tailName string
	tailFile *os.File
	tailBuf  []byte
}

func (w *recordWriter) appendRow(x Exchange) error {
	if !recordID.MatchString(x.ID) {
		return errRecording
	}
	if w.meta.Frames >= maxFrames {
		return errRecordFull
	}
	payload, err := json.Marshal(x)
	if err != nil || len(payload) > maxFrame {
		return errRecording
	}
	index := makeDiskIndex(x, w.pos)
	old, exists := w.seen[x.ID]
	if exists {
		index.List.Serial = old.serial
	}
	summary, err := json.Marshal(index)
	if err != nil || len(summary) > 64<<10 {
		return errRecording
	}
	var header [frameHeader]byte
	copy(header[:], x.ID)
	binary.BigEndian.PutUint32(header[24:], uint32(len(summary)))
	binary.BigEndian.PutUint32(header[28:], uint32(len(payload)))
	binary.BigEndian.PutUint32(header[32:], crc32.ChecksumIEEE(summary))
	binary.BigEndian.PutUint32(header[36:], crc32.ChecksumIEEE(payload))
	total := frameHeader + len(summary) + len(payload)
	if w.meta.Bytes+int64(total) > w.meta.Limit {
		return errRecordFull
	}
	if err := w.space.take(total); err != nil {
		return err
	}
	b := make([]byte, 0, total)
	b = append(b, header[:]...)
	b = append(b, summary...)
	b = append(b, payload...)
	if _, err = w.f.Write(b); err != nil {
		return err
	}
	w.pos += int64(total)
	w.meta.Bytes += int64(total)
	w.meta.Frames++
	if exists {
		w.meta.countChecks(old, -1)
	} else {
		if w.meta.Count == 0 || !x.isReplay() && w.meta.Count == w.meta.Replays {
			w.meta.Source, w.meta.App = x.Source, x.App
		} else if !x.isReplay() && x.App != w.meta.App {
			w.meta.App = ""
		}
		w.meta.Count++
	}
	next := index.checks()
	w.seen[x.ID] = next
	w.meta.countChecks(next, 1)
	return nil
}

func (w *recordWriter) closeTail() {
	if w.tailFile != nil {
		w.tailFile.Close()
		w.tailFile = nil
	}
}

func (w *recordWriter) appendChunk(ev recordEvent) error {
	if len(ev.chunk) == 0 || len(ev.chunk) > tailChunk {
		return errRecording
	}
	size := len(ev.chunk)
	// Always reserve room for the exchange referencing this suffix.
	if w.meta.Bytes+int64(size+chunkHeader)+maxFrame > w.meta.Limit {
		return errRecordFull
	}
	if err := w.space.take(size + chunkHeader); err != nil {
		return err
	}
	if w.tailFile == nil || w.tailName != ev.tail {
		if !validSideName(ev.tail) {
			return errRecording
		}
		w.closeTail()
		f, err := os.OpenFile(filepath.Join(w.dir, ev.tail), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
		if err != nil {
			return err
		}
		w.tailFile, w.tailName = f, ev.tail
	}
	if w.tailBuf == nil {
		w.tailBuf = make([]byte, chunkHeader+tailChunk)
	}
	b := w.tailBuf[:chunkHeader+size]
	binary.BigEndian.PutUint32(b, uint32(size))
	binary.BigEndian.PutUint32(b[4:], crc32.ChecksumIEEE(ev.chunk))
	copy(b[chunkHeader:], ev.chunk)
	if _, err := w.tailFile.Write(b); err != nil {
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
	defer r.tap.Dispose()
	defer r.payloads.Dispose()
	m := r.state()
	m.Closing = false // transient state, never store it on disk
	s, err := openStore(o.Dir, m.ID)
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
	identity, err := f.Stat()
	if err != nil {
		r.failed(m)
		return
	}
	w := recordWriter{recordStore: s, f: f, seen: make(map[string]diskChecks), meta: m}
	var raw *packets.Writer
	ready := r.tap.Ready()
	if r.tap != nil {
		raw = packets.NewWriter(s.dir)
		defer raw.Close()
	}
	appendBatch := func(b *packets.Batch) {
		w.meta.Bytes += raw.Append(b, w.meta.Limit-w.meta.Bytes-maxFrame)
		r.tap.Release(b)
	}
	var content *packets.PayloadWriter
	payloadReady := r.payloads.Ready()
	if r.payloads != nil {
		content = packets.NewPayloadWriter(s.dir)
		defer content.Close()
	}
	appendPayload := func(b *packets.Batch) {
		w.meta.Bytes += content.Append(b, w.meta.Limit-w.meta.Bytes-maxFrame)
		r.payloads.Release(b)
	}
	var marks *[]moment
	flush := func(done bool) {
		w.closeTail()
		if raw != nil {
			r.tap.Flush(done)
			// Drain this checkpoint's prefix only. New traffic cannot
			// indefinitely delay publishing the index or regular records.
			for range len(ready) {
				appendBatch(<-ready)
			}
			status := raw.Checkpoint(r.tap.Lost())
			w.meta.Packets = &status
		}
		if content != nil {
			r.payloads.Flush(done)
			for range len(payloadReady) {
				appendPayload(<-payloadReady)
			}
			status := content.Checkpoint(r.payloads.Lost())
			w.meta.Payloads = &status
		}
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
			w.meta.Issue = "无法保存抓包记录，请检查存储空间"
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
	var chunks []liveChunk
	for {
		select {
		case b := <-ready:
			appendBatch(b)
			dirty = true
		case b := <-payloadReady:
			appendPayload(b)
			dirty = true
		case <-tick.C:
			if dirty || r.moments.Load() != marks || r.tap.Pending() || r.payloads.Pending() {
				flush(false)
				dirty = false
			}
		case ev, ok := <-r.queue:
			if !ok {
				flush(true)
				return
			}
			if ev.checkpoint != nil {
				r.checkpoints.Add(-1)
				m := w.meta
				m.Missed, m.BodyMisses = int(r.missed.Load()), int(r.bodyMisses.Load())
				// Reuse the immutable prefix published to the Android list.
				// The marker is processed by its sole writer in FIFO order.
				r.feed.mu.Lock()
				frames := r.feed.log
				r.feed.mu.Unlock()
				ev.checkpoint <- recordingCheckpoint{meta: m, file: identity, size: w.pos, frames: frames, chunks: chunks}
				continue
			}
			start := w.pos
			if w.meta.Issue == "" {
				if ev.row != nil {
					err = w.appendRow(*ev.row)
				} else if blocked[ev.tail] {
					r.pending.Add(-ev.cost)
					continue
				} else {
					err = w.appendChunk(ev)
					if err == nil {
						chunks = append(chunks, liveChunk{ev.tail, int64(chunkHeader + len(ev.chunk))})
					}
				}
				if err != nil {
					if ev.row == nil && errors.Is(err, errRecordFull) {
						blocked[ev.tail] = true
						r.bodyMisses.Add(1)
					} else {
						if errors.Is(err, errRecordFull) {
							w.meta.Issue = errRecordFull.Error()
						} else {
							w.meta.Issue = "存储写入失败，后续记录仅在实时列表中显示"
						}
						r.missed.Add(1)
						flush(false)
					}
				}
			} else {
				r.missed.Add(1)
			}
			if ev.row != nil {
				r.feed.finish(ev.row, start, start != w.pos)
			}
			r.pending.Add(-ev.cost)
			dirty = true
		}
	}
}

func (r *recorder) failed(m recordingStatus) {
	r.tap.Flush(true)
	r.payloads.Flush(true)
	m.Issue = "无法创建抓包文件，当前记录仅在实时列表中显示"
	status := m
	r.status.Store(&status)
	for ev := range r.queue {
		if ev.checkpoint != nil {
			r.checkpoints.Add(-1)
			ev.checkpoint <- recordingCheckpoint{meta: r.state()}
			continue
		}
		if ev.row != nil {
			r.feed.finish(ev.row, 0, false)
		}
		r.pending.Add(-ev.cost)
		r.missed.Add(1)
	}
	m.Ended = time.Now().UnixMilli()
	r.status.Store(&m)
}

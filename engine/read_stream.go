package main

import (
	"io"
	"sync"
)

// A transfer can outlive the UI preview (notably SSE), or still be uploading
// when the upstream replies. Keep a reference to the same bounded, append-only
// prefixes that the recorder already owns. Never retain a socket, reader or
// HTTP transaction. A completed queue block is never reused by bodyTail.
type streamPrefix struct {
	body, pending []byte
	received      int64
}

type recordingStream struct {
	mu     sync.Mutex
	latest streamPrefix
}

func (p *preview) publish() {
	if p.stream == nil {
		return
	}
	v := streamPrefix{body: p.data[:len(p.data):len(p.data)], received: p.n}
	if p.tail != nil {
		t := p.tail.buf
		v.pending = t[:len(t):len(t)]
	}
	p.stream.mu.Lock()
	p.stream.latest = v
	p.stream.mu.Unlock()
}

// Registration and removal share the lock that publishes working-set rows.
// The hot path in publish never takes the capture lock or performs file I/O.
func (e *Engine) trackStream(session, id, side string, p *preview) func() {
	e.mu.Lock()
	defer e.mu.Unlock()
	r := e.recordings[session]
	if r == nil || r.stopped.Load() {
		return func() {}
	}
	if r.streams == nil {
		r.streams = make(map[string]*recordingStream)
	}
	key := id + "." + side
	p.stream = new(recordingStream)
	r.streams[key] = p.stream
	return func() {
		e.mu.Lock()
		delete(r.streams, key)
		e.mu.Unlock()
	}
}

// Sample before enqueueing the FIFO checkpoint. Bytes might leave an
// unfinished block between the two, so the file view is clipped to received
// and any overlap is accounted for exactly once in writePending.
func (r *recorder) snapshotStreams() (map[string]streamPrefix, bool) {
	if len(r.streams) == 0 {
		return nil, false
	}
	v := make(map[string]streamPrefix, min(len(r.streams), 2*rowLimit))
	left := byteLimit
	for key, stream := range r.streams {
		stream.mu.Lock()
		p := stream.latest
		stream.mu.Unlock()
		if p.received == 0 {
			continue
		}
		left -= len(p.body) + len(p.pending)
		if left < 0 || len(v) >= 2*rowLimit {
			return v, true
		}
		v[key] = p
	}
	return v, false
}

func (v *liveSnapshot) applyStreams(x *Exchange) {
	if v == nil || len(v.streams) == 0 || (x.State != "传输中" && x.State != "等待上游") {
		return
	}
	apply := func(side string, m **Message) {
		if *m == nil {
			return
		}
		p, ok := v.streams[x.ID+"."+side]
		if !ok {
			return
		}
		msg := **m
		msg.Body = p.body
		msg.Size = max(msg.Size, p.received)
		msg.Partial = msg.Partial || int64(len(msg.Body)) < msg.Size || side == "res"
		*m = &msg
		if side == "res" {
			x.Size = p.received
		}
	}
	apply("req", &x.Request)
	apply("res", &x.Response)
	x.Partial = x.Partial || x.incomplete()
}

func (p streamPrefix) writePending(w io.Writer, n, offset, limit int) (int, error) {
	if len(p.pending) == 0 {
		return n, nil
	}
	end := int(p.received)
	start := end - len(p.pending)
	// A rejected disk block leaves a gap. Do not concatenate the next
	// bytes onto a shorter prefix or pretend that anything is complete.
	if n < start || n >= end || end > maxStoredBody {
		return n, nil
	}
	a, b := max(n, offset), min(end, offset+limit)
	if w != nil && a < b {
		if _, err := w.Write(p.pending[a-start : b-start]); err != nil {
			return 0, err
		}
	}
	return end, nil
}

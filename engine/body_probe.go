package main

import (
	"bytes"
	"io"
	"sync/atomic"
	"time"
)

// Active scripts can also handle short, chunked HTTP/1 bodies. When a
// breakpoint takes priority, keep its existing HTTP/2 and HTTP/3 behavior.
func shouldProbeBody(major int, breakpoint *Rule, script *Script) bool {
	if breakpoint != nil {
		return major >= 2
	}
	return script != nil
}

// If a stream stays open, forward the available prefix immediately, including
// any read already in flight, then switch to the source. Never wait for EOF
// on a duplex stream.
type bodyProbe struct {
	src    io.Reader
	data   []byte
	ready  atomic.Int32
	stop   atomic.Bool
	done   chan struct{}
	err    error
	offset int
}

func probeBody(src io.Reader) (io.Reader, int64) {
	p := &bodyProbe{src: src, data: make([]byte, bodyLimit+1), done: make(chan struct{})}
	go func() {
		defer close(p.done)
		for n := 0; n < len(p.data) && !p.stop.Load(); {
			nr, err := src.Read(p.data[n:])
			n += nr
			p.ready.Store(int32(n))
			if err != nil || nr == 0 {
				p.err = err
				return
			}
		}
	}()
	select {
	case <-p.done:
		if n := p.ready.Load(); p.err == io.EOF && n <= bodyLimit {
			return bytes.NewReader(p.data[:n]), int64(n)
		}
	case <-time.After(100 * time.Millisecond):
		p.stop.Store(true)
	}
	return p, -1
}

func (p *bodyProbe) Read(b []byte) (int, error) {
	if p.offset == int(p.ready.Load()) {
		<-p.done
		if p.offset == int(p.ready.Load()) {
			if p.err != nil {
				return 0, p.err
			}
			return p.src.Read(b)
		}
	}
	n := copy(b, p.data[p.offset:p.ready.Load()])
	p.offset += n
	return n, nil
}

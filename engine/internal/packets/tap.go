// Package packets records the application side of a per-app VPN. It has no
// access to sockets, keys or rules and never changes the forwarded bytes.
package packets

import (
	"encoding/binary"
	"sync"
	"sync/atomic"
	"time"
)

const (
	// About 2 MiB of packet buffers, independent of the size of a session.
	slabs  = 32
	header = 32
	maxIP  = 65535
)

var le = binary.LittleEndian

type Batch struct {
	data        [header + maxIP]byte
	used, count int
}

type Tap struct {
	mu              sync.Mutex
	free, ready     chan *Batch
	current         *Batch
	stopped, paused bool
	generation      uint64
	lost            atomic.Int64
}

// One preallocated ring shared by the two TUN directions. The network path
// never waits for the disk or the engine lock, even while fsync is stalled.
func NewTap() *Tap {
	t := &Tap{free: make(chan *Batch, slabs), ready: make(chan *Batch, slabs)}
	for range slabs {
		t.free <- new(Batch)
	}
	return t
}

func (t *Tap) Record(ip []byte, up bool) {
	// Ignore unrelated IP protocols (e.g. ICMP) even under backpressure.
	// IPv6 extension chains are uncommon, so only parse them here as needed.
	if len(ip) >= 20 {
		switch ip[0] >> 4 {
		case 4:
			if ip[9] != tcp && ip[9] != udp {
				return
			}
		case 6:
			if ip[6] != tcp && ip[6] != udp {
				if _, ok := parse(ip, up); !ok {
					return
				}
			}
		default:
			return
		}
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.stopped || t.paused {
		return
	}
	if len(ip) == 0 || len(ip) > maxIP {
		t.lose()
		return
	}
	if t.current != nil && len(t.current.data)-t.current.used < len(ip)+header {
		t.seal()
	}
	if t.current == nil {
		select {
		case t.current = <-t.free:
		default:
			t.lose()
			return
		}
	}
	b := t.current
	p := b.data[b.used:][:header+len(ip)]
	// Only the disk worker parses packets and builds the final header.
	le.PutUint64(p[8:], uint64(time.Now().UnixMicro()))
	le.PutUint64(p[16:], t.generation)
	le.PutUint16(p[28:], uint16(len(ip)))
	p[30], p[31] = 0, 0
	if up {
		p[30] = 1
	}
	copy(p[header:], ip)
	b.count++
	b.used += len(p)
	if b.count == 128 {
		t.seal()
	}
}

func (t *Tap) lose() {
	t.lost.Add(1)
	t.generation++
}

func (t *Tap) Pause(paused bool) {
	if t == nil {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	if paused && !t.paused {
		t.generation++
	}
	t.paused = paused
}

func (t *Tap) seal() {
	if t.current != nil {
		// Every queued item owns one of slabs slots, so this cannot block.
		t.ready <- t.current
		t.current = nil
	}
}

func (t *Tap) Flush(stop bool) {
	if t == nil {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	t.stopped = t.stopped || stop
	t.seal()
}

func (t *Tap) Ready() <-chan *Batch {
	if t == nil {
		return nil
	}
	return t.ready
}

// Do not checkpoint an idle or paused tunnel every second.
func (t *Tap) Pending() bool {
	if t == nil {
		return false
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.current != nil || len(t.ready) > 0
}

// The engine retains the last recorder for its diagnostics. Let go of the
// slabs as soon as its sole consumer exits, including on file creation errors.
func (t *Tap) Dispose() {
	if t == nil {
		return
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	t.stopped = true
	t.current = nil
	t.ready = nil
	t.free = nil
}

func (t *Tap) Release(b *Batch) {
	b.used, b.count = 0, 0
	t.free <- b
}

func (t *Tap) Lost() int64 { return t.lost.Load() }

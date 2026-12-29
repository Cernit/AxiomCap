// Package packets records application-side transport data and optionally
// the IP packets on a VPN or Root TUN. It never changes forwarded bytes.
package packets

import (
	"encoding/binary"
	"sync"
	"sync/atomic"
	"time"
)

const (
	slabs        = 32  // initial pool for each queue, also the raw IP limit
	payloadSlabs = 256 // up to ~16 MiB for bursts while the writer syncs
	header       = 32
	maxIP        = 65535
)

var le = binary.LittleEndian

type Batch struct {
	// Leave room for wire overhead in addition to our own header. A
	// 16 KiB TLS fragment can arrive as a 16,406-byte socket write.
	data        [4 * (16<<10 + 256 + header)]byte
	used, count int
}

type Tap struct {
	mu              sync.Mutex
	free, ready     chan *Batch
	current         *Batch
	unallocated     int // remaining burst capacity, protected by mu
	stopped, paused bool
	generation      uint64
	lost            atomic.Int64
}

// Each format has a separate ring shared by its two directions. The network
// path never waits for the disk or the engine lock, even during fsync.
func NewTap() *Tap {
	return newTap(slabs)
}

// NewPayloadQueue starts with the same pool as raw IP. Reuse extra batches
// across bursts in this session and release them all on Dispose.
func NewPayloadQueue() *Tap {
	return newTap(payloadSlabs)
}

func newTap(limit int) *Tap {
	t := &Tap{
		free:        make(chan *Batch, limit),
		ready:       make(chan *Batch, limit),
		unallocated: limit - slabs,
	}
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
	t.add(ip, up, nil)
}

// One per socket. Only an actual omitted read or write breaks that direction
// of this connection. A busy socket must not invalidate every idle stream.
type PayloadTap struct {
	queue    *Tap
	id       ConnectionID
	datagram bool
	gap      [2]bool // protected by queue.mu
}

func (t *Tap) Payload(id ConnectionID, datagram bool) PayloadTap {
	return PayloadTap{queue: t, id: id, datagram: datagram}
}

// Preserve a datagram (including an empty one) as one item. A TCP read or
// write may span multiple buffers. Return whether any part was queued.
func (p *PayloadTap) Record(up bool, data []byte) bool {
	recorded := false
	if !p.datagram {
		for len(data) > maxIP {
			if p.queue.add(data[:maxIP], up, p) {
				recorded = true
			}
			data = data[maxIP:]
		}
		if len(data) == 0 {
			return recorded
		}
	}
	return p.queue.add(data, up, p) || recorded
}

func (t *Tap) add(data []byte, up bool, payload *PayloadTap) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	var side byte
	if up {
		side = 1
	}
	var gap bool
	if payload != nil {
		gap = payload.gap[side]
		payload.gap[side] = true // cleared only after the copy succeeds
	}
	if t.stopped || t.paused {
		return false
	}
	if len(data) == 0 && (payload == nil || !payload.datagram) || len(data) > maxIP {
		t.lose()
		return false
	}
	if t.current != nil && len(t.current.data)-t.current.used < len(data)+header {
		t.seal()
	}
	if t.current == nil {
		select {
		case t.current = <-t.free:
		default:
			if t.unallocated == 0 {
				t.lose()
				return false
			}
			t.unallocated--
			t.current = new(Batch)
		}
	}
	b := t.current
	p := b.data[b.used:][:header+len(data)]
	// Only the disk worker parses packets and builds the final header.
	now := uint64(time.Now().UnixMicro())
	p[30], p[31] = side, 0
	if payload == nil {
		le.PutUint64(p[8:], now)
		le.PutUint64(p[16:], t.generation)
	} else {
		copy(p[4:16], payload.id[:])
		le.PutUint64(p[16:], now)
		if payload.datagram {
			p[30] |= 2
		}
		if gap {
			p[31] = 1
		}
		payload.gap[side] = false
	}
	le.PutUint16(p[28:], uint16(len(data)))
	copy(p[header:], data)
	b.count++
	b.used += len(p)
	if b.count == 128 {
		t.seal()
	}
	return true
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
		// Each allocated batch owns a slot, so this cannot block.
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

package packets

import (
	"encoding/binary"
	"hash/crc32"
	"os"
	"path/filepath"
)

const (
	DataName    = "packets"
	IndexName   = "packets.idx"
	magic       = "AXPKT02\n"
	indexHeader = 8 + 8 + 8 + 4 + 4 // version, committed size, packets, flows, CRC
	maxFlows    = 4096
	stride      = 256
)

// A connection has a fixed-size checkpoint. Pointers are one-based, so zero
// unambiguously ends a chain. The sparse index follows the flow table.
type diskFlow struct {
	Key                    key
	Label                  [12]byte
	Tail, First, Last      int64
	UpBytes, DownBytes     int64
	Up, Down               uint32
	Sizes                  [6]uint32
	Gaps                   [6]uint32
	Second, Previous, Peak uint32
}

var flowSize = binary.Size(diskFlow{})

type activeFlow struct {
	rtp [2]rtpSample
	diskFlow
	// One position per 256 packets, bounded by the 4 GiB session limit.
	anchors         []uint32
	generation      uint64
	syn             uint32
	started, closed bool
}

func (f *diskFlow) count() uint32 { return f.Up + f.Down }

func (f *diskFlow) add(t, pos int64, up, gap bool, size int) {
	if f.Tail == 0 {
		f.First = t
	}
	if f.Tail != 0 && !gap {
		f.Gaps[bin(t-f.Last, [5]int64{1000, 5000, 10000, 20000, 50000})]++
	}
	if t/1e6 != f.Last/1e6 {
		f.Previous = 0
		if t/1e6 == f.Last/1e6+1 {
			f.Previous = f.Second
		}
		f.Second = 0
	}
	f.Second++
	f.Peak = max(f.Peak, f.Second)
	if up {
		f.Up++
		f.UpBytes += int64(size)
	} else {
		f.Down++
		f.DownBytes += int64(size)
	}
	f.Sizes[bin(int64(size), [5]int64{128, 256, 512, 1024, 1280})]++
	f.Tail, f.Last = pos, t
}

func bin(v int64, thresholds [5]int64) int {
	for i, limit := range thresholds {
		if v < limit {
			return i
		}
	}
	return len(thresholds)
}

// Status counts committed observations and local omissions separately. Neither
// an inter-packet gap nor a transport sequence jump is reported as network loss.
type Status struct {
	Count                               int64
	Flows                               int
	QueueDrops, StorageDrops, FlowDrops int64
	Invalid                             int64
	Issue                               string
}

type Writer struct {
	dir         string
	file        *os.File
	ids         map[key]int
	flows       []activeFlow
	size, count int64
	status      Status
	full, dirty bool
	index       []byte
	anchors     int
}

func NewWriter(dir string) *Writer {
	return &Writer{dir: dir, ids: make(map[key]int)}
}

func (w *Writer) Close() {
	if w.file != nil {
		_ = w.file.Close()
	}
}

func (w *Writer) fail() {
	w.status.Issue = "原始包写入失败，已保留上次完整写入的数据"
	w.status.StorageDrops += w.count - w.status.Count
	w.count = w.status.Count
	w.full = true
	w.dirty = false
}

// Append compacts the batch in place. The caller owns the session budget and
// reserves space for the final HTTP summaries before passing in available.
func (w *Writer) Append(b *Batch, available int64) int64 {
	if w.full {
		w.status.StorageDrops += int64(b.count)
		return 0
	}
	dst := b.data[:0]
	var cost int64
	for src := b.data[:b.used]; len(src) > 0; {
		n := int(le.Uint16(src[28:]))
		row := src[:header+n]
		src = src[len(row):]
		ip, up := row[header:], row[30] == 1
		d, ok := parse(ip, up)
		if !ok {
			w.status.Invalid++
			continue
		}
		id := w.ids[d.key]
		syn := up && d.flags&0x12 == 2
		if id != 0 && syn {
			f := &w.flows[id-1]
			if !f.started || f.syn != d.seq || f.closed {
				delete(w.ids, d.key)
				id = 0
			}
		}
		need := int64(len(row))
		if id == 0 {
			if len(w.flows) >= maxFlows {
				w.status.FlowDrops++
				continue
			}
			if len(w.flows) == 0 {
				need += indexHeader
			}
			need += int64(flowSize)
		} else if (w.flows[id-1].count()+1)%stride == 0 {
			need += 4
		}
		if w.full || cost+need > available {
			w.status.Issue = "原始包已达存储上限，已为请求记录预留空间"
			w.full = true
			w.status.StorageDrops++
			continue
		}
		if id == 0 {
			w.flows = append(w.flows, activeFlow{diskFlow: diskFlow{Key: d.key}, syn: d.seq, started: syn})
			id = len(w.flows)
			w.ids[d.key] = id
		}
		f := &w.flows[id-1]
		if d.flags&5 != 0 {
			f.closed = true
		}
		t := int64(le.Uint64(row[8:]))
		gen := le.Uint64(row[16:])
		gap := f.Tail != 0 && (f.generation != gen || t < f.Last)
		f.generation = gen
		if gap {
			row[31] = 1
		}
		if f.Label[0] == 0 && d.Proto == udp && d.Fragment == 0 {
			f.observe(ip[d.offset:d.end], up)
		}
		le.PutUint32(row[4:], uint32(id))
		le.PutUint64(row[16:], uint64(f.Tail))
		le.PutUint32(row[24:], f.count()+1)
		le.PutUint32(row, crc32.ChecksumIEEE(row[4:]))
		f.add(t, w.size+int64(len(dst))+1, up, gap, n)
		if f.count()%stride == 0 {
			f.anchors = append(f.anchors, uint32(f.Tail))
			w.anchors++
		}
		dst = append(dst, row...)
		cost += need
		w.count++
	}
	if len(dst) == 0 {
		return 0
	}
	if w.file == nil {
		file, err := os.OpenFile(filepath.Join(w.dir, DataName), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			w.fail()
			return 0
		}
		w.file = file
	}
	n, err := w.file.Write(dst)
	if err != nil {
		w.fail()
		return int64(n)
	}
	w.size += int64(n)
	w.dirty = true
	return cost
}

// Publish the index only after the corresponding data are durable. Readers of
// a live capture see either the old prefix or the new one, never a torn tail.
func (w *Writer) Checkpoint(queueDrops int64) Status {
	w.status.QueueDrops = queueDrops
	if w.dirty {
		if !w.checkpoint() {
			w.fail()
		} else {
			w.status.Count, w.status.Flows = w.count, len(w.flows)
			w.dirty = false
		}
	}
	return w.status
}

func (w *Writer) checkpoint() bool {
	if w.file.Sync() != nil {
		return false
	}
	off := indexHeader + flowSize*len(w.flows)
	n := off + 4*w.anchors
	if cap(w.index) < n {
		w.index = make([]byte, n, n+4096)
	}
	b := w.index[:n]
	copy(b, magic)
	le.PutUint64(b[8:], uint64(w.size))
	le.PutUint64(b[16:], uint64(w.count))
	le.PutUint32(b[24:], uint32(len(w.flows)))
	for i := range w.flows {
		if _, err := binary.Encode(b[indexHeader+i*flowSize:], le, &w.flows[i].diskFlow); err != nil {
			return false
		}
		for _, pos := range w.flows[i].anchors {
			le.PutUint32(b[off:], pos)
			off += 4
		}
	}
	return publishIndex(w.dir, IndexName, b)
}

func publishIndex(dir, name string, b []byte) bool {
	le.PutUint32(b[28:], indexCRC(b))
	tmp := filepath.Join(dir, "."+name)
	if os.WriteFile(tmp, b, 0600) != nil || os.Rename(tmp, filepath.Join(dir, name)) != nil {
		_ = os.Remove(tmp)
		return false
	}
	return true
}

func indexCRC(b []byte) uint32 {
	return crc32.Update(crc32.ChecksumIEEE(b[:28]), crc32.IEEETable, b[indexHeader:])
}

package packets

import (
	"hash/crc32"
	"os"
	"path/filepath"
)

// A transport recording has its own queue and files. A connection ID comes
// from the socket, not the remote address. This keeps concurrent sockets,
// reused ports and multiplexed requests associated with the right bytes.
type ConnectionID [12]byte

const (
	PayloadDataName  = "payloads"
	PayloadIndexName = "payloads.idx"
	payloadMagic     = "AXPAY01\n"
	payloadStride    = 128
	maxConnections   = 150000 // at most one new recorded connection per ordinary history frame
	flagUDP          = 1
	flagUpGap        = 2
	flagDownGap      = 4
)

// All positions are one-based. The 4 GiB session budget includes the index,
// so even the last record position and both byte totals fit in uint32.
type payloadAnchor struct {
	Tail, UpBytes, DownBytes uint32
}

type payloadEntry struct {
	ID ConnectionID
	payloadAnchor
	Up, Down, Flags uint32
}

func (e payloadEntry) count() int { return int(e.Up) + int(e.Down) }

const (
	anchorSize = 3 * 4
	entrySize  = len(ConnectionID{}) + anchorSize + 3*4
)

// The index is rewritten once per checkpoint. Encode the fixed fields
// directly to keep the disk worker available for incoming batches.
func (a payloadAnchor) encode(b []byte) {
	le.PutUint32(b, a.Tail)
	le.PutUint32(b[4:], a.UpBytes)
	le.PutUint32(b[8:], a.DownBytes)
}

func decodeAnchor(b []byte) payloadAnchor {
	return payloadAnchor{le.Uint32(b), le.Uint32(b[4:]), le.Uint32(b[8:])}
}

func (e payloadEntry) encode(b []byte) {
	copy(b, e.ID[:])
	e.payloadAnchor.encode(b[12:])
	le.PutUint32(b[24:], e.Up)
	le.PutUint32(b[28:], e.Down)
	le.PutUint32(b[32:], e.Flags)
}

func decodeEntry(b []byte) payloadEntry {
	return payloadEntry{ConnectionID(b), decodeAnchor(b[12:]), le.Uint32(b[24:]), le.Uint32(b[28:]), le.Uint32(b[32:])}
}

type activePayload struct {
	payloadEntry
	anchors []payloadAnchor
}

type PayloadStatus struct {
	Count, QueueDrops, StorageDrops int64
	Issue                           string
}

type PayloadWriter struct {
	dir         string
	file        *os.File
	flows       map[ConnectionID]*activePayload
	size, count int64
	status      PayloadStatus
	anchors     int
	index       []byte
	dirty, full bool
}

func NewPayloadWriter(dir string) *PayloadWriter {
	return &PayloadWriter{dir: dir, flows: make(map[ConnectionID]*activePayload)}
}

func (w *PayloadWriter) Close() {
	if w.file != nil {
		_ = w.file.Close()
	}
}

func (w *PayloadWriter) fail() {
	w.status.Issue = "连接内容写入失败，已保留上次完整写入的数据"
	w.status.StorageDrops += w.count - w.status.Count
	w.count = w.status.Count
	w.full, w.dirty = true, false
}

// A record consists of CRC, connection ID, time, previous position, length,
// direction/transport, gap and the exact payload. Sparse cumulative offsets
// support both a chronological timeline and random access in each direction.
func (w *PayloadWriter) Append(b *Batch, available int64) int64 {
	if w.full {
		w.status.StorageDrops += int64(b.count)
		return 0
	}
	var cost int64
	used := 0
	for i := 0; i < b.count; i++ {
		p := b.data[used:b.used]
		n := header + int(le.Uint16(p[28:]))
		p = p[:n]
		id := ConnectionID(p[4:16])
		up, udp := p[30]&1 != 0, p[30]&2 != 0
		f := w.flows[id]
		need := int64(n)
		if f == nil {
			need += int64(entrySize)
			if len(w.flows) == 0 {
				need += indexHeader
			}
		} else if (f.count()+1)%payloadStride == 0 {
			need += int64(anchorSize)
		}
		if cost+need > available || f == nil && len(w.flows) >= maxConnections {
			w.full = true
			w.status.StorageDrops += int64(b.count - i)
			w.status.Issue = "连接内容已达存储上限，已为请求记录预留空间"
			if f == nil && len(w.flows) >= maxConnections {
				w.status.Issue = "连接内容已达连接数上限"
			}
			break
		}
		if f == nil {
			f = &activePayload{payloadEntry: payloadEntry{ID: id}}
			if udp {
				f.Flags = flagUDP
			}
			w.flows[id] = f
		}
		if p[31] != 0 {
			if up {
				f.Flags |= flagUpGap
			} else {
				f.Flags |= flagDownGap
			}
		}
		le.PutUint32(p[24:], f.Tail)
		le.PutUint32(p, crc32.ChecksumIEEE(p[4:]))
		f.Tail = uint32(w.size + int64(used) + 1)
		if up {
			f.Up++
			f.UpBytes += uint32(n - header)
		} else {
			f.Down++
			f.DownBytes += uint32(n - header)
		}
		if f.count()%payloadStride == 0 {
			f.anchors = append(f.anchors, f.payloadAnchor)
			w.anchors++
		}
		w.count++
		used += n
		cost += need
	}
	if used == 0 {
		return 0
	}
	if w.file == nil {
		file, err := os.OpenFile(filepath.Join(w.dir, PayloadDataName), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			w.fail()
			return 0
		}
		w.file = file
	}
	n, err := w.file.Write(b.data[:used])
	if err != nil {
		w.fail()
		return int64(n)
	}
	w.size += int64(n)
	w.dirty = true
	return cost
}

func (w *PayloadWriter) Checkpoint(lost int64) PayloadStatus {
	w.status.QueueDrops = lost
	if w.dirty {
		if !w.checkpoint() {
			w.fail()
		} else {
			w.status.Count = w.count
			w.dirty = false
		}
	}
	return w.status
}

func (w *PayloadWriter) checkpoint() bool {
	if w.file.Sync() != nil {
		return false
	}
	n := indexHeader + entrySize*len(w.flows) + anchorSize*w.anchors
	if cap(w.index) < n {
		w.index = make([]byte, n, n+4096)
	}
	b := w.index[:n]
	copy(b, payloadMagic)
	le.PutUint64(b[8:], uint64(w.size))
	le.PutUint64(b[16:], uint64(w.count))
	le.PutUint32(b[24:], uint32(len(w.flows)))
	off := indexHeader
	for _, f := range w.flows {
		f.payloadEntry.encode(b[off:])
		off += entrySize
		for _, a := range f.anchors {
			a.encode(b[off:])
			off += anchorSize
		}
	}
	return publishIndex(w.dir, PayloadIndexName, b)
}

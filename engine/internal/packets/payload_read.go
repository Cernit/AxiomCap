package packets

import (
	"bufio"
	"bytes"
	"errors"
	"hash/crc32"
	"io"
	"os"
	"path/filepath"
	"sort"
)

var (
	ErrNoPayload = errors.New("这条连接尚无已保存的内容")
	errPayload   = errors.New("连接内容或索引损坏，无法读取这一段")
)

type PayloadReader struct {
	file    *os.File
	size    int64
	entry   payloadEntry
	anchors []payloadAnchor
	buf     [header + maxIP]byte
}

// The index is published by rename. Open only the requested connection and
// pin its last fully committed prefix even while the writer appends new data.
func OpenPayload(dir string, id ConnectionID) (*PayloadReader, error) {
	f, err := os.Open(filepath.Join(dir, PayloadIndexName))
	if os.IsNotExist(err) {
		return nil, ErrNoPayload
	}
	if err != nil {
		return nil, errPayload
	}
	defer f.Close()
	info, err := f.Stat()
	limit := int64(indexHeader + entrySize*maxConnections + anchorSize*((4<<30)/header/payloadStride))
	if err != nil || info.Size() < int64(indexHeader+entrySize) || info.Size() > limit {
		return nil, errPayload
	}
	r := &PayloadReader{}
	b := r.buf[:indexHeader]
	if _, err = io.ReadFull(f, b); err != nil || string(b[:8]) != payloadMagic {
		return nil, errPayload
	}
	r.size = int64(le.Uint64(b[8:]))
	count, n := int64(le.Uint64(b[16:])), int(le.Uint32(b[24:]))
	if r.size < header || r.size > 4<<30 || count < 1 || count > r.size/header || n < 1 || n > maxConnections {
		return nil, errPayload
	}
	// Check the entire immutable index, retaining only the selected socket's
	// anchors. Other connections can occupy many MiB in a long session.
	remaining := int(info.Size()) - indexHeader
	want := le.Uint32(b[28:])
	checksum := crc32.NewIEEE()
	checksum.Write(b[:28])
	src := bufio.NewReaderSize(io.TeeReader(f, checksum), min(64<<10, remaining))
	var total int64
	for range n {
		if _, err := io.ReadFull(src, r.buf[:entrySize]); err != nil {
			return nil, errPayload
		}
		entry := decodeEntry(r.buf[:entrySize])
		num := entry.count()
		total += int64(num)
		end := anchorSize * (num / payloadStride)
		remaining -= entrySize + end
		if num < 1 || total > count || remaining < 0 {
			return nil, errPayload
		}
		if entry.ID != id {
			if _, err := src.Discard(end); err != nil {
				return nil, errPayload
			}
			continue
		}
		if len(r.anchors) > 0 || entry.Flags&^uint32(7) != 0 || int64(entry.UpBytes)+int64(entry.DownBytes)+int64(num)*header > r.size {
			return nil, errPayload
		}
		r.entry = entry
		r.anchors = make([]payloadAnchor, num/payloadStride, (num+payloadStride-1)/payloadStride)
		for i := range r.anchors {
			if _, err := io.ReadFull(src, r.buf[:anchorSize]); err != nil {
				return nil, errPayload
			}
			r.anchors[i] = decodeAnchor(r.buf[:anchorSize])
		}
		if num%payloadStride != 0 {
			r.anchors = append(r.anchors, entry.payloadAnchor)
		} else if r.anchors[len(r.anchors)-1] != entry.payloadAnchor {
			return nil, errPayload
		}
		var prev payloadAnchor
		for _, a := range r.anchors {
			if a.Tail <= prev.Tail || int64(a.Tail) > r.size-header+1 || a.UpBytes < prev.UpBytes || a.DownBytes < prev.DownBytes {
				return nil, errPayload
			}
			prev = a
		}
	}
	if remaining != 0 || total != count || checksum.Sum32() != want {
		return nil, errPayload
	}
	if len(r.anchors) == 0 {
		return nil, ErrNoPayload
	}
	r.file, err = os.Open(filepath.Join(dir, PayloadDataName))
	if err != nil {
		return nil, errPayload
	}
	info, err = r.file.Stat()
	if err != nil || info.Size() < r.size {
		r.Close()
		return nil, errPayload
	}
	return r, nil
}

func (r *PayloadReader) Close() { _ = r.file.Close() }

type PayloadItem struct {
	Number, Length int
	At, Offset     int64
	Up, Gap        bool
	Data           []byte
}

type PayloadPage struct {
	Datagram, UpGap, DownGap bool
	Count, Up, Down          int
	UpBytes, DownBytes       int64
	Items                    []PayloadItem
}

type payloadCursor struct {
	payloadAnchor
	number int
}

func (r *PayloadReader) cursor(block int) payloadCursor {
	return payloadCursor{r.anchors[block], min((block+1)*payloadStride, r.entry.count())}
}

// The returned data borrow r.buf until the next read. Recheck connection ID,
// backwards progress, bounds and checksum even for a timeline preview.
func (r *PayloadReader) previous(c *payloadCursor) (PayloadItem, error) {
	var item PayloadItem
	pos := int64(c.Tail) - 1
	if c.number < 1 || pos < 0 || pos > r.size-header {
		return item, errPayload
	}
	b := r.buf[:header]
	if _, err := r.file.ReadAt(b, pos); err != nil {
		return item, errPayload
	}
	n := int(le.Uint16(b[28:]))
	prev := le.Uint32(b[24:])
	if ConnectionID(b[4:16]) != r.entry.ID || prev >= c.Tail || (prev == 0) != (c.number == 1) ||
		pos+int64(header+n) > r.size || b[30] > 3 || b[31] > 1 || (b[30]&2 != 0) != (r.entry.Flags&flagUDP != 0) ||
		n == 0 && b[30]&2 == 0 {
		return item, errPayload
	}
	b = r.buf[:header+n]
	if _, err := r.file.ReadAt(b[header:], pos+header); err != nil || crc32.ChecksumIEEE(b[4:]) != le.Uint32(b) {
		return item, errPayload
	}
	item = PayloadItem{Number: c.number, At: int64(le.Uint64(b[16:])), Up: b[30]&1 != 0, Gap: b[31] != 0, Length: n, Data: b[header:]}
	remaining := &c.DownBytes
	if item.Up {
		remaining = &c.UpBytes
	}
	if item.At <= 0 || *remaining < uint32(n) {
		return PayloadItem{}, errPayload
	}
	*remaining -= uint32(n)
	item.Offset = int64(*remaining)
	c.Tail = prev
	c.number--
	if c.number == 0 && (c.UpBytes != 0 || c.DownBytes != 0) || c.number > 0 && c.number%payloadStride == 0 && r.anchors[c.number/payloadStride-1] != c.payloadAnchor {
		return PayloadItem{}, errPayload
	}
	return item, nil
}

// Pages are chronological. Zero selects the newest page. Only a selected
// item returns the entire block/datagram across JNI.
func (r *PayloadReader) Page(first int, detail bool) (PayloadPage, error) {
	e := r.entry
	p := PayloadPage{Datagram: e.Flags&flagUDP != 0, UpGap: e.Flags&flagUpGap != 0, DownGap: e.Flags&flagDownGap != 0,
		Count: e.count(), Up: int(e.Up), Down: int(e.Down), UpBytes: int64(e.UpBytes), DownBytes: int64(e.DownBytes)}
	if first < 0 || first > p.Count || detail && first == 0 {
		return PayloadPage{}, errPayload
	}
	if first == 0 {
		first = max(1, p.Count-pageSize+1)
	}
	last := min(first+pageSize-1, p.Count)
	if detail {
		last = first
	}
	p.Items = make([]PayloadItem, last-first+1)
	c := r.cursor((last - 1) / payloadStride)
	for c.number >= first {
		item, err := r.previous(&c)
		if err != nil {
			return PayloadPage{}, err
		}
		if item.Number > last {
			continue
		}
		if !detail {
			item.Data = item.Data[:min(len(item.Data), 24)]
		}
		item.Data = bytes.Clone(item.Data)
		p.Items[item.Number-first] = item
	}
	return p, nil
}

func (a payloadAnchor) volume(up bool) int64 {
	if up {
		return int64(a.UpBytes)
	}
	return int64(a.DownBytes)
}

const streamPage = 64 << 10

type StreamSlice struct {
	Offset, Size             int64
	Gap, Interrupted, HasGap bool
	Data                     []byte
}

func (r *PayloadReader) hasGap(up bool) bool {
	return up && r.entry.Flags&flagUpGap != 0 || !up && r.entry.Flags&flagDownGap != 0
}

func (r *PayloadReader) Stream(up bool, start int64) (StreamSlice, error) {
	return r.slice(up, start, streamPage)
}

// Seek by cumulative byte count, skipping even a long run of opposite-side
// traffic. Never present bytes across a pause or a local loss as contiguous.
func (r *PayloadReader) slice(up bool, start int64, limit int) (StreamSlice, error) {
	total := r.entry.volume(up)
	if r.entry.Flags&flagUDP != 0 || start < 0 || start > total {
		return StreamSlice{}, errPayload
	}
	end := min(start+int64(limit), total)
	s := StreamSlice{Offset: start, Size: total, HasGap: r.hasGap(up), Data: make([]byte, end-start)}
	for end > start {
		block := sort.Search(len(r.anchors), func(i int) bool { return r.anchors[i].volume(up) >= end })
		if block == len(r.anchors) {
			return StreamSlice{}, errPayload
		}
		c := r.cursor(block)
		for c.number > block*payloadStride && end > start {
			item, err := r.previous(&c)
			if err != nil {
				return StreamSlice{}, err
			}
			if item.Up != up || item.Offset >= end {
				continue
			}
			from := max(item.Offset, start)
			if item.Offset+int64(item.Length) < end {
				return StreamSlice{}, errPayload
			}
			copy(s.Data[from-start:end-start], item.Data[from-item.Offset:end-item.Offset])
			if item.Gap && item.Offset >= start {
				if item.Offset == start {
					s.Gap = true
				} else {
					s.Data = s.Data[:item.Offset-start]
					s.Interrupted = true
				}
			}
			end = from
		}
		if end > start && (block == 0 || r.anchors[block-1].volume(up) != end) {
			return StreamSlice{}, errPayload
		}
	}
	return s, nil
}

// Never silently concatenate discontinuous data into a single binary file.
func (r *PayloadReader) ExportStream(w io.Writer, up bool) (int64, error) {
	if r.entry.Flags&flagUDP != 0 {
		return 0, errPayload
	}
	if r.hasGap(up) {
		return 0, errors.New("该方向有记录中断，请分段保存字节")
	}
	var offset int64
	for offset < r.entry.volume(up) {
		s, err := r.slice(up, offset, 1<<20)
		if err != nil {
			return offset, err
		}
		if s.Gap || s.Interrupted || len(s.Data) == 0 {
			return offset, errPayload
		}
		n, err := w.Write(s.Data)
		offset += int64(n)
		if err != nil {
			return offset, err
		}
		if n != len(s.Data) {
			return offset, io.ErrShortWrite
		}
	}
	return offset, nil
}

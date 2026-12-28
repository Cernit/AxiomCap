package packets

import (
	"bytes"
	"cmp"
	"encoding/binary"
	"errors"
	"hash/crc32"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
)

const pageSize = 64

var invalid = errors.New("原始包索引或数据损坏，无法读取这一段")

type Reader struct {
	file        *os.File
	size, count int64
	flows       []diskFlow
	anchors     [][]byte
	buf         [header + maxIP]byte
}

func Open(dir string) (*Reader, error) {
	idx, err := os.Open(filepath.Join(dir, IndexName))
	if err != nil {
		return nil, invalid
	}
	defer idx.Close()
	// Even the smallest packet occupies at least a record and IP header.
	limit := int64(indexHeader + maxFlows*flowSize + 4*((4<<30)/(header+20)/stride))
	b, err := io.ReadAll(io.LimitReader(idx, limit+1))
	if err != nil || len(b) < indexHeader+flowSize || int64(len(b)) > limit ||
		string(b[:8]) != magic || le.Uint32(b[28:]) != indexCRC(b) {
		return nil, invalid
	}
	n := int(le.Uint32(b[24:]))
	if n <= 0 || n > maxFlows || len(b) < indexHeader+n*flowSize {
		return nil, invalid
	}
	r := &Reader{size: int64(le.Uint64(b[8:])), count: int64(le.Uint64(b[16:]))}
	if r.size <= 0 || r.size > 4<<30 || r.count <= 0 || r.count > r.size/(header+20) {
		return nil, invalid
	}
	r.flows = make([]diskFlow, n)
	r.anchors = make([][]byte, n)
	off := indexHeader + n*flowSize
	var total int64
	for i := range r.flows {
		f := &r.flows[i]
		if _, err := binary.Decode(b[indexHeader+i*flowSize:], le, f); err != nil || f.Tail < 1 || f.Tail > r.size-header ||
			f.Key.Version != 4 && f.Key.Version != 6 || f.Key.Proto != tcp && f.Key.Proto != udp ||
			f.First <= 0 || f.Last <= 0 || f.count() == 0 {
			return nil, invalid
		}
		total += int64(f.Up) + int64(f.Down)
		end := off + 4*int(f.count()/stride)
		if end > len(b) {
			return nil, invalid
		}
		r.anchors[i] = b[off:end]
		off = end
	}
	if total != r.count || off != len(b) {
		return nil, invalid
	}
	r.file, err = os.Open(filepath.Join(dir, DataName))
	if err != nil {
		return nil, invalid
	}
	info, err := r.file.Stat()
	if err != nil || info.Size() < r.size {
		r.Close()
		return nil, invalid
	}
	return r, nil
}

func (r *Reader) Close() { _ = r.file.Close() }

type Flow struct {
	ID                              int
	Local, Remote, Transport, Hint  string
	Fragment                        bool
	First, Last, UpBytes, DownBytes int64
	Up, Down, Peak, Count           uint32
	Previous, Second                uint32
	Sizes, Gaps                     [6]uint32
}

func (f *diskFlow) hint() string { return string(bytes.TrimRight(f.Label[:], "\x00")) }

func (f *diskFlow) summary(id int) Flow {
	local, remote := f.Key.endpoints()
	transport := "TCP"
	if f.Key.Proto == udp {
		transport = "UDP"
	}
	return Flow{ID: id, Local: local, Remote: remote, Transport: transport, Hint: f.hint(), Fragment: f.Key.Fragment != 0,
		First: f.First, Last: f.Last, Up: f.Up, Down: f.Down, UpBytes: f.UpBytes, DownBytes: f.DownBytes,
		Peak: f.Peak, Previous: f.Previous, Second: f.Second, Count: f.count(), Sizes: f.Sizes, Gaps: f.Gaps}
}

type Overview struct {
	Items                       []Flow
	Count, Matched              int
	Packets, UpBytes, DownBytes int64
}

func (r *Reader) List(offset int, term string) (Overview, error) {
	o := Overview{Count: len(r.flows), Packets: r.count}
	if offset < 0 || offset > maxFlows || len(term) > 256 {
		return o, invalid
	}
	term = strings.ToLower(strings.TrimSpace(term))
	for i := range r.flows {
		f := r.flows[i].summary(i + 1)
		o.UpBytes += f.UpBytes
		o.DownBytes += f.DownBytes
		if term == "" || strings.Contains(strings.ToLower(f.Transport+" "+f.Local+" "+f.Remote+" "+f.Hint), term) {
			o.Items = append(o.Items, f)
		}
	}
	slices.SortStableFunc(o.Items, func(a, b Flow) int { return cmp.Compare(b.Count, a.Count) })
	o.Matched = len(o.Items)
	o.Items = o.Items[min(offset, o.Matched):min(offset+pageSize, o.Matched)]
	return o, nil
}

type item struct {
	id               int
	pos, prev, stamp int64
	number           uint32
	up, gap          bool
	data             []byte
	d                datagram
}

func (r *Reader) read(pos int64) (item, error) {
	return r.readFrom(io.NewSectionReader(r.file, pos-1, header+maxIP), pos)
}

func (r *Reader) readFrom(src io.Reader, pos int64) (item, error) {
	var a item
	if pos < 1 || pos > r.size-header {
		return a, invalid
	}
	b := r.buf[:]
	if _, err := io.ReadFull(src, b[:header]); err != nil {
		return a, invalid
	}
	n := int(le.Uint16(b[28:]))
	b = b[:header+n]
	if pos-1+int64(len(b)) > r.size {
		return a, invalid
	}
	if _, err := io.ReadFull(src, b[header:]); err != nil || crc32.ChecksumIEEE(b[4:]) != le.Uint32(b) {
		return a, invalid
	}
	a = item{id: int(le.Uint32(b[4:])), pos: pos, stamp: int64(le.Uint64(b[8:])), prev: int64(le.Uint64(b[16:])), number: le.Uint32(b[24:]), up: b[30] != 0, gap: b[31] != 0, data: b[header:]}
	if a.id < 1 || a.id > len(r.flows) || a.stamp <= 0 || a.prev < 0 || a.prev >= pos || a.number == 0 ||
		a.number > r.flows[a.id-1].count() || (a.prev == 0) != (a.number == 1) || b[30] > 1 || b[31] > 1 {
		return a, invalid
	}
	var ok bool
	a.d, ok = parse(a.data, a.up)
	if !ok || a.d.key != r.flows[a.id-1].Key {
		return a, invalid
	}
	return a, nil
}

type Packet struct {
	Position, At, Interval   int64
	Number, Seq              uint32
	Up, Gap                  bool
	Length, Start, End       int
	Flags, Hint, Description string
	Raw                      []byte `json:",omitempty"`
}

func (a item) view(f *diskFlow, detail bool) Packet {
	p := Packet{Position: a.pos, At: a.stamp, Interval: -1, Number: a.number, Up: a.up, Gap: a.gap,
		Length: len(a.data), Start: a.d.offset, End: a.d.end, Seq: a.d.seq}
	if detail {
		p.Raw = slices.Clone(a.data)
	}
	if a.d.Fragment != 0 {
		p.Flags = "IP 分片"
	} else if a.d.Proto == tcp {
		var flags []string
		for i, name := range [...]string{"FIN", "SYN", "RST", "PSH", "ACK", "URG", "ECE", "CWR"} {
			if a.d.flags&(1<<i) != 0 {
				flags = append(flags, name)
			}
		}
		p.Flags = strings.Join(flags, " ")
	} else if detail {
		p.Hint, p.Description = describe(a.data[a.d.offset:a.d.end], f.hint())
	} else {
		p.Hint = identify(a.data[a.d.offset:a.d.end])
	}
	return p
}

type Timeline struct {
	Flow  Flow
	Items []Packet
	Next  int64
	Rates []Rate `json:",omitempty"`
}

func (r *Reader) Page(id int, cursor int64, detail bool) (Timeline, error) {
	var t Timeline
	if id < 1 || id > len(r.flows) || cursor < 0 || detail && cursor == 0 {
		return t, invalid
	}
	f := &r.flows[id-1]
	t.Flow = f.summary(id)
	expected := uint32(0)
	if cursor == 0 {
		cursor, expected = f.Tail, f.count()
	}
	for cursor != 0 {
		a, err := r.read(cursor)
		if err != nil || a.id != id || expected != 0 && expected != a.number {
			return Timeline{}, invalid
		}
		if n := len(t.Items); n > 0 {
			newer := &t.Items[n-1]
			if !newer.Gap {
				newer.Interval = newer.At - a.stamp
			}
			if detail || n == pageSize {
				break
			}
		}
		t.Items = append(t.Items, a.view(f, detail))
		cursor, t.Next, expected = a.prev, a.prev, a.number-1
	}
	return t, nil
}

// Seek by flow-local packet number. At most one sparse block needs walking,
// regardless of session size. Zero follows the live tail.
func (r *Reader) PageNumber(id, number int, rates bool) (Timeline, error) {
	if id < 1 || id > len(r.flows) || number < 0 || number > int(r.flows[id-1].count()) {
		return Timeline{}, invalid
	}
	f := &r.flows[id-1]
	cursor := int64(0)
	if number > 0 {
		cursor = f.Tail
		n := int(f.count())
		if k := (number + stride - 1) / stride; k*stride <= n {
			n = k * stride
			cursor = r.anchor(id, n)
		}
		for n > number {
			a, err := r.read(cursor)
			if err != nil || a.id != id || int(a.number) != n {
				return Timeline{}, invalid
			}
			cursor = a.prev
			n--
		}
	}
	p, err := r.Page(id, cursor, false)
	if err != nil || len(p.Items) == 0 || number > 0 && int(p.Items[0].Number) != number {
		return Timeline{}, invalid
	}
	if rates {
		p.Rates, err = r.rates(id, p.Items[0])
	}
	return p, err
}

func (r *Reader) anchor(id, n int) int64 {
	return int64(le.Uint32(r.anchors[id-1][(n/stride-1)*4:]))
}

type Rate struct {
	Second      int64
	Count, Last int
}

// Exact per-second packet counts ending at the selected packet. Read only
// while the distribution panel is open. Entire blocks within one second
// can be counted without rereading their payloads.
func (r *Reader) rates(id int, top Packet) ([]Rate, error) {
	const seconds = 12
	var rows [seconds]Rate
	start := top.At / 1e6
	for i := range rows {
		rows[i].Second = start - int64(i)
	}
	n, pos, last := int(top.Number), top.Position, 0
	for n > 0 {
		a, err := r.read(pos)
		if err != nil || a.id != id || int(a.number) != n {
			return nil, invalid
		}
		i := start - a.stamp/1e6
		if i >= seconds || i < int64(last) {
			break
		}
		last = int(i)
		if rows[i].Last == 0 {
			rows[i].Last = n
		}
		if n%stride == 0 && n > stride {
			prev := r.anchor(id, n-stride)
			b, err := r.read(prev)
			if err != nil || b.id != id || int(b.number) != n-stride {
				return nil, invalid
			}
			if b.stamp/1e6 == a.stamp/1e6 {
				rows[i].Count += stride
				n, pos = n-stride, prev
				continue
			}
		}
		rows[i].Count++
		n, pos = n-1, a.prev
	}
	return rows[:last+1], nil
}

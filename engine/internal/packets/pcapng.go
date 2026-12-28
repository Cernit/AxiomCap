package packets

import (
	"bufio"
	"io"
)

// Stream one immutable prefix. LINKTYPE_RAW (101) describes the actual IP
// bytes at the TUN boundary. EPB flags use the application's point of view.
func (r *Reader) Export(out io.Writer, id int) (int64, error) {
	if id < 0 || id > len(r.flows) {
		return 0, invalid
	}
	// A short-lived connection near the end of a large recording should
	// not require scanning the entire session.
	first, last := int64(1), r.size
	if id != 0 {
		page, err := r.PageNumber(id, 1, false)
		if err != nil {
			return 0, err
		}
		first, last = page.Items[0].Position, r.flows[id-1].Tail
	}
	w := bufio.NewWriterSize(out, 128<<10)
	var h [48]byte
	le.PutUint32(h[:], 0x0a0d0d0a)
	le.PutUint32(h[4:], 28)
	le.PutUint32(h[8:], 0x1a2b3c4d)
	le.PutUint16(h[12:], 1)
	le.PutUint64(h[16:], ^uint64(0))
	le.PutUint32(h[24:], 28)
	le.PutUint32(h[28:], 1)
	le.PutUint32(h[32:], 20)
	le.PutUint16(h[36:], 101)
	le.PutUint32(h[40:], maxIP)
	le.PutUint32(h[44:], 20)
	if _, err := w.Write(h[:]); err != nil {
		return 0, err
	}
	var prefix [28]byte
	le.PutUint32(prefix[:], 6)
	var suffix [19]byte
	le.PutUint16(suffix[3:], 2) // epb_flags
	le.PutUint16(suffix[5:], 4)
	total := int64(len(h))
	var count int64
	src := bufio.NewReaderSize(io.NewSectionReader(r.file, first-1, r.size-first+1), 128<<10)
	for pos := first; pos <= last; {
		a, err := r.readFrom(src, pos)
		if err != nil {
			return 0, err
		}
		n := len(a.data)
		pos += int64(header + n)
		if id != 0 && a.id != id {
			continue
		}
		padding := (-n) & 3
		length := uint32(44 + n + padding)
		le.PutUint32(prefix[4:], length)
		le.PutUint32(prefix[12:], uint32(a.stamp>>32))
		le.PutUint32(prefix[16:], uint32(a.stamp))
		le.PutUint32(prefix[20:], uint32(n))
		le.PutUint32(prefix[24:], uint32(n))
		suffix[7] = 1
		if a.up {
			suffix[7] = 2
		}
		le.PutUint32(suffix[15:], length)
		if _, err = w.Write(prefix[:]); err != nil {
			return 0, err
		}
		if _, err = w.Write(a.data); err != nil {
			return 0, err
		}
		if _, err = w.Write(suffix[3-padding:]); err != nil {
			return 0, err
		}
		total += int64(length)
		count++
	}
	want := r.count
	if id != 0 {
		want = int64(r.flows[id-1].count())
	}
	if count != want {
		return 0, invalid
	}
	return total, w.Flush()
}

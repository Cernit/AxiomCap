package rootrelay

import (
	"bufio"
	"encoding/binary"
	"io"
	"net"
	"sync"
)

// Check a datagram larger than the default stream buffer in both directions.
const UDPCheckSize = 4096

// Datagrams carries one UDP tuple over an authenticated Unix stream. The
// helper fixes both IPs and the client port. A response can originate from
// another port on the same server. Keep empty datagrams distinct from EOF.
type Datagrams struct {
	net.Conn
	reader *bufio.Reader
	write  sync.Mutex
	port   uint16
}

func NewDatagrams(c net.Conn, port uint16) *Datagrams {
	return &Datagrams{Conn: c, reader: bufio.NewReader(c), port: port}
}

func (d *Datagrams) ReadFrame(b []byte) (int, uint16, error) {
	// A QUIC probe can interrupt a read with a deadline and subsequently
	// resume passthrough. Consume nothing until the entire frame is here.
	h, err := d.reader.Peek(4)
	if err != nil {
		return 0, 0, err
	}
	size, port := int(binary.BigEndian.Uint16(h)), binary.BigEndian.Uint16(h[2:])
	// Most flows fit in the default buffer. Grow once only if needed,
	// retaining any part of this datagram already read from the stream.
	if size+4 > d.reader.Size() {
		d.reader = bufio.NewReaderSize(d.reader, 65535+4)
	}
	frame, err := d.reader.Peek(4 + size)
	if err != nil {
		return 0, 0, err
	}
	n := copy(b, frame[4:])
	_, _ = d.reader.Discard(len(frame))
	if n != size {
		return 0, 0, io.ErrShortBuffer
	}
	return n, port, nil
}

func (d *Datagrams) Read(b []byte) (int, error) {
	n, port, err := d.ReadFrame(b)
	if err == nil && port != d.port {
		return 0, net.ErrClosed
	}
	return n, err
}

func (d *Datagrams) Write(b []byte) (int, error) { return d.WriteFrom(b, d.port) }

func (d *Datagrams) WriteFrom(b []byte, port uint16) (int, error) {
	if len(b) > 65535 {
		return 0, io.ErrShortBuffer
	}
	var h [4]byte
	binary.BigEndian.PutUint16(h[:], uint16(len(b)))
	binary.BigEndian.PutUint16(h[2:], port)
	d.write.Lock()
	defer d.write.Unlock()
	v := net.Buffers{h[:], b}
	if len(b) == 0 {
		v = v[:1]
	}
	n, err := v.WriteTo(d.Conn)
	if err != nil || int(n) != len(b)+4 {
		// Never append a second frame after a partial stream write.
		_ = d.Close()
		if err == nil {
			err = io.ErrShortWrite
		}
		return 0, err
	}
	return len(b), nil
}

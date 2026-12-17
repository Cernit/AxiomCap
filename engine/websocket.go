package main

import (
	"bufio"
	"bytes"
	"compress/flate"
	"encoding/binary"
	"io"
	"net/http"
	"strings"
)

func (e *Engine) tunnelUpgrade(w http.ResponseWriter, resp *http.Response, x Exchange, active bool) {
	up, ok := resp.Body.(io.ReadWriteCloser)
	if !ok {
		return
	}
	conn, rw, err := http.NewResponseController(w).Hijack()
	if err != nil {
		return
	}
	defer conn.Close()
	_, _ = rw.WriteString("HTTP/1.1 101 Switching Protocols\r\n")
	_ = resp.Header.Write(rw)
	_, _ = rw.WriteString("\r\n")
	if err := rw.Flush(); err != nil {
		return
	}
	relay := func(dst io.Writer, src io.Reader, outgoing bool) {
		if !active || x.Application != "WebSocket" {
			_, _ = io.Copy(dst, src)
			return
		}
		ext := strings.ToLower(strings.Join(resp.Header.Values("Sec-Websocket-Extensions"), ","))
		role := "server"
		if outgoing {
			role = "client"
		}
		decoder := wsDecoder{outgoing: outgoing, deflate: strings.Contains(ext, "permessage-deflate"),
			noContext: strings.Contains(ext, role+"_no_context_takeover")}
		// Forward unmodified bytes as soon as they arrive, even inside a large
		// or unrecognized frame. Parsing only observes a local copy.
		reader := bufio.NewReader(io.TeeReader(src, dst))
		for {
			m, err := decoder.next(reader)
			if err != nil {
				if err == errUnknownFrame {
					_, _ = io.Copy(io.Discard, reader)
				}
				return
			}
			e.addMessage(x.ID, m)
		}
	}
	done := make(chan struct{})
	go func() { defer close(done); relay(up, rw.Reader, true); _ = up.Close() }()
	relay(conn, up, false)
	_ = conn.Close()
	_ = up.Close()
	<-done
	if active {
		e.endMessages(x.ID)
	}
}

type wsDecoder struct {
	outgoing, deflate, noContext bool
	dict                         []byte
	fragment                     *StreamMessage
}

// WebSocket fragmentation is per direction. A control frame may interrupt a
// data message and never participates in its mask or compression context.
func (d *wsDecoder) next(r io.Reader) (StreamMessage, error) {
	for {
		var h [2]byte
		if _, err := io.ReadFull(r, h[:]); err != nil {
			return StreamMessage{}, err
		}
		final, compressed, opcode := h[0]&128 != 0, h[0]&64 != 0, h[0]&15
		masked := h[1]&128 != 0
		if masked != d.outgoing || h[0]&0x30 != 0 || compressed && (!d.deflate || opcode != 1 && opcode != 2) {
			return StreamMessage{}, errUnknownFrame
		}
		size := int64(h[1] & 127)
		switch size {
		case 126:
			var b [2]byte
			if _, err := io.ReadFull(r, b[:]); err != nil {
				return StreamMessage{}, err
			}
			size = int64(binary.BigEndian.Uint16(b[:]))
			if size < 126 {
				return StreamMessage{}, errUnknownFrame
			}
		case 127:
			var b [8]byte
			if _, err := io.ReadFull(r, b[:]); err != nil {
				return StreamMessage{}, err
			}
			size = int64(binary.BigEndian.Uint64(b[:]))
			if size < 65536 {
				return StreamMessage{}, errUnknownFrame
			}
		}
		m := &StreamMessage{Outgoing: d.outgoing}
		switch opcode {
		case 1, 2:
			if d.fragment != nil {
				return StreamMessage{}, errUnknownFrame
			}
			m.Kind = "文本"
			if opcode == 2 {
				m.Kind = "二进制"
			}
			if compressed {
				m.Encoding = "permessage-deflate"
			}
			d.fragment = m
		case 0:
			if d.fragment == nil {
				return StreamMessage{}, errUnknownFrame
			}
			m = d.fragment
		case 8, 9, 10:
			if !final || size > 125 {
				return StreamMessage{}, errUnknownFrame
			}
			m.Kind = []string{"Close", "Ping", "Pong"}[opcode-8]
		default:
			return StreamMessage{}, errUnknownFrame
		}
		var mask [4]byte
		if masked {
			if _, err := io.ReadFull(r, mask[:]); err != nil {
				return StreamMessage{}, err
			}
		}
		start := len(m.Body)
		keep := min(size, int64(bodyLimit-start))
		m.Body = append(m.Body, make([]byte, keep)...)
		if _, err := io.ReadFull(r, m.Body[start:]); err != nil {
			return StreamMessage{}, err
		}
		if masked {
			for i := range m.Body[start:] {
				m.Body[start+i] ^= mask[i%4]
			}
		}
		if size > keep {
			m.Partial = true
			if _, err := io.CopyN(io.Discard, r, size-keep); err != nil {
				return StreamMessage{}, err
			}
		}
		m.Size += size
		if final {
			if opcode <= 2 {
				d.fragment = nil
			}
			if m.Encoding != "" {
				d.inflate(m)
			}
			return *m, nil
		}
	}
}

// RFC 7692 removes the sync-flush suffix. Add it and a final empty block
// locally. Stop decoding after an incomplete context-dependent message.
func (d *wsDecoder) inflate(m *StreamMessage) {
	if !m.Partial {
		src := io.MultiReader(bytes.NewReader(m.Body), bytes.NewReader([]byte{0, 0, 255, 255, 1, 0, 0, 255, 255}))
		z := flate.NewReaderDict(src, d.dict)
		b, err := io.ReadAll(io.LimitReader(z, bodyLimit+1))
		z.Close()
		if err == nil && len(b) <= bodyLimit {
			m.Body, m.Encoding, m.Size = b, "", int64(len(b))
			if !d.noContext {
				d.dict = append(d.dict, b...)
				d.dict = d.dict[max(0, len(d.dict)-(32<<10)):]
			}
			return
		}
	}
	if !d.noContext {
		d.deflate = false
	}
}

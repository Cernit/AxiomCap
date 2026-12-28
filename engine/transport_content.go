package main

import (
	"context"
	"encoding/hex"
	"net"
	"sync"

	"dev.axiomcap/engine/internal/packets"
)

// Observe the app-facing socket once, before buffered protocol detection,
// TLS, QUIC and application parsing. Replaying a probe's saved prefix through
// a parser never records it twice. Upstream sockets and replays do not enter
// here. Retaining this session's tap prevents a late read joining a new one.
func (e *Engine) transportContent(ctx context.Context, f *flow, conn net.Conn, udp bool) net.Conn {
	e.mu.Lock()
	defer e.mu.Unlock()
	c := e.cfg
	r := e.recordings[e.session]
	if e.current != ctx || ctx.Err() != nil || c.Mode != "debug" || r == nil || r.payloads == nil {
		return conn
	}
	// The OS already restricts a single application by UID. Reject a
	// conflicting owner and require positive attribution for explicit lists.
	if (c.Apps != nil || f.App != "") && !c.Apps.allows(c.Target, f.App) {
		return conn
	}
	if f.Connection == "" {
		f.Connection = uid()
	}
	var id packets.ConnectionID
	if len(f.Connection) != hex.EncodedLen(len(id)) {
		return conn
	}
	if _, err := hex.Decode(id[:], []byte(f.Connection)); err != nil {
		return conn
	}
	return &contentConn{Conn: conn, datagram: udp, tap: r.payloads.Payload(id, udp), probeSize: -1}
}

type contentConn struct {
	net.Conn
	datagram bool
	tap      packets.PayloadTap
	// Preserve order if a protocol has multiple callers in one direction.
	// A blocked read must never prevent a concurrent write or close.
	read, write sync.Mutex
	// The protocol probe may finish after the user has resumed recording.
	// Install onResume before starting the two concurrent relay loops.
	probeSize int
	onResume  func(int)
}

func (c *contentConn) Read(b []byte) (int, error) {
	c.read.Lock()
	defer c.read.Unlock()
	n, err := c.Conn.Read(b)
	if n > 0 || c.datagram && err == nil {
		if c.tap.Record(true, b[:n]) {
			c.probeSize = n
			if c.onResume != nil {
				c.onResume(n)
			}
		}
	}
	return n, err
}

func (c *contentConn) Write(b []byte) (int, error) {
	return c.WriteFrom(b, 0)
}

func (c *contentConn) WriteFrom(b []byte, port uint16) (n int, err error) {
	c.write.Lock()
	defer c.write.Unlock()
	if port == 0 {
		n, err = c.Conn.Write(b)
	} else if w, ok := c.Conn.(udpPortWriter); ok {
		n, err = w.WriteFrom(b, port)
	} else {
		return 0, net.ErrClosed
	}
	if n > 0 || c.datagram && err == nil {
		if c.tap.Record(false, b[:n]) && c.onResume != nil {
			c.onResume(n)
		}
	}
	return n, err
}

// A socket opened during a pause may only receive replies after resume.
// Publish a detail row on the first captured read or write, without
// backfilling host names, protocol hints or sizes learned during the pause.
func (e *Engine) resumeContent(conn net.Conn, f flow, session string) bool {
	c, ok := conn.(*contentConn)
	if !ok {
		return false
	}
	base := flow{Connection: f.Connection, App: f.App, IP: f.IP, Port: f.Port,
		Source: f.Source, Protocol: "TCP", Transport: "TCP"}
	if c.datagram {
		base.Protocol, base.Transport = "UDP", "UDP"
	}
	var first sync.Once
	c.onResume = func(n int) {
		first.Do(func() {
			x := e.record(base, session)
			x.State = "恢复录制"
			x.Note = "仅记录恢复抓包后的连接内容"
			if c.datagram {
				x.State, x.Size = "数据报", int64(n)
			}
			e.put(x)
		})
	}
	if c.probeSize >= 0 {
		c.onResume(c.probeSize)
	}
	return true
}

package main

import (
	"context"
	"net"
	"time"
)

func (e *Engine) udp(ctx context.Context, f flow, conn net.Conn, ca *axiomCapCA) {
	conn = e.transportContent(ctx, &f, conn, true)
	defer conn.Close()
	cancel := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer cancel()
	f.Protocol, f.Transport = "UDP", "UDP"
	buf := make([]byte, 65535)
	var upstream net.Conn
	var tracker dnsTracker
	var previousRule *Rule
	var reportedProtocol string
	var inScope bool
	first := true
	for {
		_ = conn.SetReadDeadline(time.Now().Add(60 * time.Second))
		n, err := conn.Read(buf)
		if err != nil {
			return
		}
		c, s, active := e.config()
		if ctx != active || ctx.Err() != nil {
			return
		}
		if first {
			// Owner and application scope stay fixed for the lifetime of the flow.
			inScope = c.Apps == nil || c.Apps.allows("", f.App)
		}
		packets := [][]byte{buf[:n]}
		if inScope && first && c.inspect() {
			if version := initialVersion(buf[:n]); version != 0 {
				f, packets = e.inspectQUIC(ctx, f, conn, buf[:n], version, ca)
				if len(packets) == 0 {
					return
				}
				c, s, active = e.config()
				if ctx != active || ctx.Err() != nil {
					return
				}
			}
		}
		dns := inScope && f.Protocol != "QUIC" && (f.Port == 53 || f.Port == 5353 || f.Port == 5355)
		if dns {
			f.Protocol = map[int]string{53: "DNS", 5353: "mDNS", 5355: "LLMNR"}[f.Port]
			if tracker.query(e, c, s, f, packets[0]) {
				continue
			}
		} else if inScope {
			if f.Protocol != "QUIC" && c.Mode == "debug" {
				if proto := datagramProtocol(packets[0], f.Port); proto != "" {
					f.Protocol = proto
				}
			}
			r := c.match(f, nil, 0, "block", "allow")
			if first && c.capturePaused && r == nil && e.resumeContent(conn, f, s) {
				reportedProtocol = f.Protocol
			}
			// A flow opened while paused can still carry new datagrams after resume.
			if !c.capturePaused && (f.Protocol != reportedProtocol || r != previousRule) && (r != nil || c.Mode == "debug") {
				x := e.record(f, s)
				x.State = "数据报"
				x.Note = f.addr() + " · 未解析正文"
				if f.Protocol == "QUIC" {
					x.Note = "QUIC 加密透传 · " + f.addr()
					if r != nil && r.Action == "block" {
						x.TLSReason = ""
					}
				}
				x.Size = int64(len(packets[0]))
				x.hit(r)
				e.put(x)
				reportedProtocol = f.Protocol
			}
			first, previousRule = false, r
			if r != nil && r.Action == "block" {
				continue
			}
		}
		first = false
		if upstream == nil {
			d := net.Dialer{Timeout: 10 * time.Second}
			upstream, err = d.DialContext(ctx, "udp", f.addr())
			if err != nil {
				return
			}
			defer upstream.Close()
			go func(remote net.Conn) {
				b := make([]byte, 65535)
				for {
					count, err := remote.Read(b)
					if err != nil {
						return
					}
					_ = conn.SetReadDeadline(time.Now().Add(60 * time.Second))
					if dns {
						tracker.response(e, b[:count])
					}
					if _, err = conn.Write(b[:count]); err != nil {
						return
					}
				}
			}(upstream)
		}
		for _, packet := range packets {
			if _, err = upstream.Write(packet); err != nil {
				return
			}
		}
	}
}

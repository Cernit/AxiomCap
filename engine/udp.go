package main

import (
	"context"
	"net"
	"time"
)

func dnsPort(port int) bool { return port == 53 || port == 5353 || port == 5355 }

func (e *Engine) udp(ctx context.Context, f flow, conn net.Conn, ca *axiomCapCA) {
	conn = e.transportContent(ctx, &f, conn, true)
	defer conn.Close()
	cancel := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer cancel()
	f.Protocol, f.Transport = "UDP", "UDP"
	buf := make([]byte, 65535)
	var upstream *udpBinding
	idle := 2 * time.Minute
	if dnsPort(f.Port) {
		idle = time.Minute
	}
	var tracker dnsTracker
	var previousRule *Rule
	var reportedProtocol string
	var inScope bool
	first := true
	for {
		_ = conn.SetReadDeadline(time.Now().Add(idle))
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
		if inScope && first {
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
		dns := inScope && f.Protocol != "QUIC" && dnsPort(f.Port)
		if dns {
			f.Protocol = map[int]string{53: "DNS", 5353: "mDNS", 5355: "LLMNR"}[f.Port]
			if tracker.query(e, c, s, f, packets[0]) {
				continue
			}
		} else if inScope {
			if f.Protocol != "QUIC" {
				if proto := datagramProtocol(packets[0], f.Port); proto != "" {
					f.Protocol = proto
				}
			}
			r := c.match(f, nil, 0, "block", "allow")
			if first && c.capturePaused && r == nil && e.resumeContent(conn, f, s) {
				reportedProtocol = f.Protocol
			}
			// A flow opened while paused can still carry new datagrams after resume.
			if !c.capturePaused && (f.Protocol != reportedProtocol || r != previousRule) {
				x := e.record(f, s)
				x.State = "数据报"
				x.Note = f.addr() + " · 未解析正文"
				if f.Protocol == "QUIC" {
					if f.TLSReason == "auto_bypass" {
						x.Note = "应用曾拒绝抓包证书，已自动加密透传 · " + f.addr()
					} else {
						x.Note = "QUIC 加密透传 · " + f.addr()
					}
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
			var response func([]byte)
			if dns {
				response = func(b []byte) { tracker.response(e, b) }
			}
			upstream, err = e.udpMappings.bind(ctx, f, conn, response, idle)
			if err != nil {
				return
			}
			defer upstream.close()
		}
		for _, packet := range packets {
			if err = upstream.send(packet); err != nil && !udpPacketError(err) {
				return
			}
		}
	}
}

package main

import (
	"context"
	"io"
	"net"
	"sync/atomic"
	"time"

	"dev.axiomcap/engine/internal/rootrelay"
)

// Count connections, not packets or HTTP requests. The first successful
// read/write distinguishes a completed handshake from a usable stream.
type rootTCPStats struct {
	accepted, read, written atomic.Int64
}

func (s *rootTCPStats) snapshot() map[string]int64 {
	return map[string]int64{"Accepted": s.accepted.Load(), "Read": s.read.Load(), "Written": s.written.Load()}
}

func (t *trafficCounters) tcpStats(v4 bool) *rootTCPStats {
	if v4 {
		return &t.tcp4
	}
	return &t.tcp6
}

func (e *Engine) serveRootTCP(ctx context.Context, c net.Conn, client *net.TCPAddr, ip net.IP, port int, traffic *trafficCounters, owner ownerLookup, ca *axiomCapCA) {
	stats := traffic.tcpStats(ip.To4() != nil)
	stats.accepted.Add(1)
	var app string
	if owner != nil && client != nil {
		app = owner(6, client.IP.String(), client.Port, ip.String(), port)
	}
	f := flow{Connection: uid(), IP: ip.String(), Port: port, App: app, Source: "Root 透明代理"}
	e.tcp(ctx, f, &countingConn{Conn: c, traffic: traffic, stats: stats}, ca)
}

// The caller authenticates the peer before starting a goroutine. The
// startup echo must never become a capture, owner lookup or upstream dial.
func (e *Engine) handleRelay(ctx context.Context, c net.Conn, traffic *trafficCounters, owner ownerLookup, ca *axiomCapCA) {
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(3 * time.Second))
	ends, err := rootrelay.Read(c)
	if err != nil {
		return
	}
	if ends == (rootrelay.Endpoints{}) {
		_, _ = io.CopyN(c, c, 16)
		return
	}
	if ctx.Err() != nil {
		return
	}
	_ = c.SetDeadline(time.Time{})
	e.serveRootTCP(ctx, c, net.TCPAddrFromAddrPort(ends.Client), ends.Target.Addr().AsSlice(), int(ends.Target.Port()), traffic, owner, ca)
}

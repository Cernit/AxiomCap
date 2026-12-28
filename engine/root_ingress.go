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
	if v4 := ip.To4(); v4 != nil {
		ip = v4
	}
	stats := traffic.tcpStats(ip.To4() != nil)
	stats.accepted.Add(1)
	var app string
	if owner != nil && client != nil {
		app = owner(6, client.IP.String(), client.Port, ip.String(), port)
	}
	f := flow{
		Connection: uid(),
		IP:         ip.String(),
		Port:       port,
		App:        app,
		Source:     "Root 透明代理",
		localProxy: e.isLocalProxy(ip, port),
	}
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
	if ends.UDP {
		wire := rootrelay.NewDatagrams(c, ends.Target.Port())
		if !ends.Client.IsValid() {
			var challenge [rootrelay.UDPCheckSize]byte
			if n, err := wire.Read(challenge[:]); err == nil && n == len(challenge) {
				_, _ = wire.Write(challenge[:])
			}
			return
		}
		if ctx.Err() != nil {
			return
		}
		_ = c.SetDeadline(time.Time{})
		var app string
		if owner != nil {
			app = owner(17, ends.Client.Addr().String(), int(ends.Client.Port()), ends.Target.Addr().String(), int(ends.Target.Port()))
		}
		f := flow{Connection: uid(), IP: ends.Target.Addr().String(), Port: int(ends.Target.Port()), App: app, Source: "Root 透明代理"}
		conn := &relayUDPConn{Datagrams: wire, ends: ends}
		e.udp(ctx, f, traffic.countUDP(conn, ends.Target.Addr().Is4(), true), ca)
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

// Never expose the Unix socket addresses or count relay framing as UDP data.
type relayUDPConn struct {
	*rootrelay.Datagrams
	ends rootrelay.Endpoints
}

func (d *relayUDPConn) LocalAddr() net.Addr  { return net.UDPAddrFromAddrPort(d.ends.Target) }
func (d *relayUDPConn) RemoteAddr() net.Addr { return net.UDPAddrFromAddrPort(d.ends.Client) }

type rootUDPStats struct{ read, written atomic.Int64 }

func (s *rootUDPStats) snapshot() map[string]int64 {
	return map[string]int64{"Read": s.read.Load(), "Written": s.written.Load()}
}

type udpEndpoint interface {
	net.Conn
	udpPortWriter
}

type countedUDP struct {
	udpEndpoint
	stats   *rootUDPStats
	traffic *trafficCounters
}

func (t *trafficCounters) countUDP(c udpEndpoint, v4, native bool) *countedUDP {
	d := &countedUDP{udpEndpoint: c, stats: &t.udp6}
	if v4 {
		d.stats = &t.udp4
	}
	if native {
		d.traffic = t
	} // TUN already accounts for IP packets.
	return d
}

func (d *countedUDP) Read(b []byte) (int, error) {
	n, err := d.udpEndpoint.Read(b)
	if err == nil {
		d.stats.read.Add(1)
	}
	if d.traffic != nil {
		d.traffic.up.Add(int64(n))
	}
	return n, err
}
func (d *countedUDP) Write(b []byte) (int, error) { return d.WriteFrom(b, 0) }
func (d *countedUDP) WriteFrom(b []byte, port uint16) (n int, err error) {
	if port == 0 {
		n, err = d.udpEndpoint.Write(b)
	} else {
		n, err = d.udpEndpoint.WriteFrom(b, port)
	}
	if err == nil {
		d.stats.written.Add(1)
	}
	if d.traffic != nil {
		d.traffic.down.Add(int64(n))
	}
	return n, err
}

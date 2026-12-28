package main

import (
	"bytes"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/rootrelay"
)

type udpFault struct {
	*udpPeer
	writes atomic.Int32
	failed chan struct{}
}

func (p *udpFault) Write(b []byte) (int, error) {
	switch p.writes.Add(1) {
	case 1:
		close(p.failed)
		return 0, syscall.ENOBUFS
	case 3:
		return 0, net.ErrClosed
	}
	return p.udpPeer.Write(b)
}

func TestUDPDownstreamRecovery(t *testing.T) {
	e := newEngine()
	ctx := e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	front, app, server := listenUDP(t), listenUDP(t), listenUDP(t)
	_ = app.SetDeadline(time.Now().Add(3 * time.Second))
	_ = server.SetDeadline(time.Now().Add(3 * time.Second))
	fault := &udpFault{udpPeer: &udpPeer{UDPConn: front}, failed: make(chan struct{})}
	done := make(chan struct{})
	go func() {
		defer close(done)
		e.udp(ctx, flow{IP: "127.0.0.1", Port: server.LocalAddr().(*net.UDPAddr).Port}, fault, nil)
	}()
	buf := make([]byte, 12)
	exchange := func() {
		t.Helper()
		if _, err := app.WriteTo([]byte("ping"), front.LocalAddr()); err != nil {
			t.Fatal(err)
		}
		_, peer, err := server.ReadFrom(buf)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := server.WriteTo([]byte("reply"), peer); err != nil {
			t.Fatal(err)
		}
	}
	exchange()
	select {
	case <-fault.failed:
	case <-time.After(2 * time.Second):
		t.Fatal("failed to inject write error")
	}
	exchange()
	if n, err := app.Read(buf); err != nil || string(buf[:n]) != "reply" {
		t.Fatal(n, err)
	}
	exchange()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("terminal error left a one-way relay")
	}
}

func TestUDPMappingReuseAndChangedPort(t *testing.T) {
	for _, host := range []string{"127.0.0.1", "::1"} {
		t.Run(host, func(t *testing.T) {
			e := newEngine()
			ctx := e.switchMode(Config{Mode: "debug", Backend: "tproxy", Recording: diskTestOptions(t)})
			var workers sync.WaitGroup
			defer func() {
				stopDisk(t, e)
				workers.Wait()
				e.udpMappings.mu.RLock()
				defer e.udpMappings.mu.RUnlock()
				if n := len(e.udpMappings.sockets); n != 0 {
					t.Errorf("%d UDP sockets still registered", n)
				}
			}()
			limit := time.Now().Add(4 * time.Second)
			listen := func() *net.UDPConn {
				s, err := net.ListenUDP("udp", &net.UDPAddr{IP: net.ParseIP(host)})
				if err != nil {
					t.Fatal(err)
				}
				t.Cleanup(func() { s.Close() })
				_ = s.SetDeadline(limit)
				return s
			}
			client := listen().LocalAddr().(*net.UDPAddr).AddrPort()
			first, second := listen(), listen()
			open := func(server *net.UDPConn, app string) *rootrelay.Datagrams {
				a, b := net.Pipe()
				t.Cleanup(func() { a.Close() })
				_ = a.SetDeadline(limit)
				ends := rootrelay.Endpoints{UDP: true, Client: client, Target: server.LocalAddr().(*net.UDPAddr).AddrPort()}
				f := flow{App: app, IP: host, Port: int(ends.Target.Port()), Connection: uid()}
				front := &relayUDPConn{Datagrams: rootrelay.NewDatagrams(b, ends.Target.Port()), ends: ends}
				workers.Go(func() { e.udp(ctx, f, front, nil) })
				return rootrelay.NewDatagrams(a, ends.Target.Port())
			}
			send := func(front *rootrelay.Datagrams, server *net.UDPConn) netip.AddrPort {
				t.Helper()
				if _, err := front.Write([]byte("req")); err != nil {
					t.Fatal(err)
				}
				var b [8]byte
				n, addr, err := server.ReadFromUDPAddrPort(b[:])
				if err != nil || string(b[:n]) != "req" {
					t.Fatal(n, err)
				}
				return addr
			}
			reply := func(front *rootrelay.Datagrams, server *net.UDPConn, addr netip.AddrPort, body []byte) {
				t.Helper()
				if _, err := server.WriteToUDPAddrPort(body, addr); err != nil {
					t.Fatal(err)
				}
				b := make([]byte, 65535)
				n, port, err := front.ReadFrame(b)
				if err != nil || int(port) != server.LocalAddr().(*net.UDPAddr).Port || !bytes.Equal(b[:n], body) {
					t.Fatal(n, port, err)
				}
			}
			a := open(first, "dev.test")
			upstream := send(a, first)
			reply(a, second, upstream, []byte("changed"))
			b := open(second, "dev.test")
			if got := send(b, second); got != upstream {
				t.Fatalf("source mapping changed %v -> %v", upstream, got)
			}
			reply(b, second, upstream, nil)
			reply(a, first, upstream, bytes.Repeat([]byte{3}, 4096))
			if got := send(open(first, "dev.other"), first); got == upstream {
				t.Fatal("different owners shared mapping")
			}
			if got := send(open(second, ""), second); got == upstream {
				t.Fatal("ambiguous owner shared mapping")
			}
		})
	}
}

func TestUDPReplyScope(t *testing.T) {
	key := udpSource{ctx: t.Context(), app: "dev.test", client: netip.MustParseAddrPort("10.1.0.2:32100")}
	a := netip.MustParseAddrPort("192.0.2.2:12345")
	b := netip.MustParseAddrPort("192.0.2.2:22222")
	c := netip.MustParseAddrPort("192.0.2.2:33333")
	m := udpMapping{source: key, pool: new(udpMappings), peers: map[netip.AddrPort]*udpBinding{a: {target: a}}}
	if m.match(b) != m.peers[a] || m.match(netip.MustParseAddrPort("192.0.2.3:12345")) != nil {
		t.Fatal("incorrect source filter")
	}
	m.source.private = m.peers[a]
	if m.match(b) != nil || m.match(a) == nil {
		t.Fatal("private mapping accepted alternate port")
	}
	m.source.private = nil
	m.peers[b] = &udpBinding{target: b}
	if m.match(c) != nil || m.match(b) != m.peers[b] {
		t.Fatal("ambiguous reply mapped to wrong peer")
	}
}

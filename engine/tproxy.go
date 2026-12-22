package main

import (
	"context"
	"errors"
	"net"
	"time"
)

type countingConn struct {
	net.Conn
	traffic *trafficCounters
}

func (c *countingConn) Read(b []byte) (int, error) {
	n, err := c.Conn.Read(b)
	if n > 0 && c.traffic != nil {
		c.traffic.up.Add(int64(n))
	}
	return n, err
}

func (c *countingConn) Write(b []byte) (int, error) {
	n, err := c.Conn.Write(b)
	if n > 0 && c.traffic != nil {
		c.traffic.down.Add(int64(n))
	}
	return n, err
}

// Neither loopback listener is mandatory. A zero port tells the Root shell
// to try the TUN path for that family even if REDIRECT is available.
func listenTProxy() (net.Listener, net.Listener) {
	ln4, _ := net.Listen("tcp4", "127.0.0.1:0")
	ln6, _ := net.Listen("tcp6", "[::1]:0")
	return ln4, ln6
}

func listenerPort(ln net.Listener) int {
	if ln == nil {
		return 0
	}
	return ln.Addr().(*net.TCPAddr).Port
}

func (e *Engine) connectTProxy(ctx context.Context, ln4, ln6 net.Listener, owner ownerLookup, ca *axiomCapCA) (int, int) {
	traffic := e.counters()
	port4, port6 := listenerPort(ln4), listenerPort(ln6)
	stop := func() {
		e.mu.Lock()
		defer e.mu.Unlock()
		if e.current == ctx && ctx.Err() == nil {
			e.cancel()
		}
	}
	acceptLoop := func(ln net.Listener, listenPort int) {
		defer stop()
		for {
			conn, err := ln.Accept()
			if err != nil {
				if ctx.Err() != nil || errors.Is(err, net.ErrClosed) {
					return
				}
				var ne net.Error
				if errors.As(err, &ne) && ne.Timeout() {
					time.Sleep(10 * time.Millisecond)
					continue
				}
				return
			}
			go e.handleTProxyConn(ctx, conn, listenPort, traffic, owner, ca)
		}
	}
	if ln4 != nil {
		e.ownIngress(ctx, ln4)
		go acceptLoop(ln4, port4)
	}
	if ln6 != nil {
		e.ownIngress(ctx, ln6)
		go acceptLoop(ln6, port6)
	}
	return port4, port6
}

func (e *Engine) handleTProxyConn(ctx context.Context, conn net.Conn, listenPort int, traffic *trafficCounters, owner ownerLookup, ca *axiomCapCA) {
	tc, ok := conn.(*net.TCPConn)
	if !ok {
		_ = conn.Close()
		return
	}
	resolve := e.originalDst
	if resolve == nil {
		resolve = socketOriginalDst
	}
	dstIP, dstPort, err := resolve(tc)
	if err != nil || dstIP == nil || dstPort <= 0 || dstIP.IsUnspecified() {
		_ = conn.Close()
		return
	}
	if local, ok := conn.LocalAddr().(*net.TCPAddr); ok && dstPort == listenPort && dstIP.Equal(local.IP) {
		_ = conn.Close()
		return
	}
	var app string
	if owner != nil {
		if remote, ok := conn.RemoteAddr().(*net.TCPAddr); ok {
			app = owner(6, remote.IP.String(), remote.Port, dstIP.String(), dstPort)
		}
	}
	f := flow{
		Connection: uid(),
		IP:         dstIP.String(),
		Port:       dstPort,
		App:        app,
		Source:     "Root 透明代理",
	}
	e.tcp(ctx, f, &countingConn{Conn: conn, traffic: traffic}, ca)
}

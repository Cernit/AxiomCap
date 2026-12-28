package main

import (
	"context"
	"errors"
	"net"
	"sync/atomic"
	"time"
)

type countingConn struct {
	net.Conn
	traffic       *trafficCounters
	stats         *rootTCPStats
	read, written atomic.Bool
}

func (c *countingConn) Read(b []byte) (int, error) {
	n, err := c.Conn.Read(b)
	if n > 0 && c.traffic != nil {
		c.traffic.up.Add(int64(n))
	}
	if n > 0 && c.stats != nil && c.read.CompareAndSwap(false, true) {
		c.stats.read.Add(1)
	}
	return n, err
}

func (c *countingConn) Write(b []byte) (int, error) {
	n, err := c.Conn.Write(b)
	if n > 0 && c.traffic != nil {
		c.traffic.down.Add(int64(n))
	}
	if n > 0 && c.stats != nil && c.written.CompareAndSwap(false, true) {
		c.stats.written.Add(1)
	}
	return n, err
}

// Neither loopback listener is mandatory. A zero port tells the Root shell
// to skip REDIRECT for this family.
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
	acceptLoop := func(ln net.Listener) {
		defer e.stopIngress(ctx)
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
			go e.handleTProxyConn(ctx, conn, port4, port6, traffic, owner, ca)
		}
	}
	if ln4 != nil {
		e.ownIngress(ctx, ln4)
		go acceptLoop(ln4)
	}
	if ln6 != nil {
		e.ownIngress(ctx, ln6)
		go acceptLoop(ln6)
	}
	return port4, port6
}

func (e *Engine) handleTProxyConn(ctx context.Context, conn net.Conn, port4, port6 int, traffic *trafficCounters, owner ownerLookup, ca *axiomCapCA) {
	tc, ok := conn.(*net.TCPConn)
	if !ok {
		_ = conn.Close()
		return
	}
	resolve := e.originalDst
	customResolve := resolve != nil
	if resolve == nil {
		resolve = socketOriginalDst
	}
	dstIP, dstPort, err := resolve(tc)
	if err != nil || dstIP == nil || dstPort <= 0 || dstIP.IsUnspecified() {
		_ = conn.Close()
		return
	}
	if v4 := dstIP.To4(); v4 != nil {
		dstIP = v4
	}
	if dstIP.IsLoopback() && (dstPort == port4 || dstPort == port6) {
		_ = conn.Close()
		return
	}
	if local, ok := conn.LocalAddr().(*net.TCPAddr); ok && dstPort == local.Port && dstIP.Equal(local.IP) {
		_ = conn.Close()
		return
	}
	localProxy := e.isLocalProxy(dstIP, dstPort)
	if !customResolve && dstIP.IsLoopback() && !localProxy {
		_ = conn.Close()
		return
	}
	remote, _ := conn.RemoteAddr().(*net.TCPAddr)
	e.serveRootTCP(ctx, conn, remote, dstIP, dstPort, traffic, owner, ca)
}

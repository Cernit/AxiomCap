package main

import (
	"context"
	"errors"
	"fmt"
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

func (e *Engine) listenTProxy() (net.Listener, net.Listener, error) {
	ln4, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return nil, nil, fmt.Errorf("启动 IPv4 透明代理监听失败 · %w", err)
	}
	ln6, err := net.Listen("tcp6", "[::1]:0")
	if err != nil {
		ln6 = nil
	}
	return ln4, ln6, nil
}

func (e *Engine) connectTProxy(ctx context.Context, ln4, ln6 net.Listener, owner ownerLookup, ca *debugCA) (int, int) {
	traffic := e.counters()
	port4 := ln4.Addr().(*net.TCPAddr).Port
	port6 := 0
	if ln6 != nil {
		port6 = ln6.Addr().(*net.TCPAddr).Port
	}
	stop := func() {
		e.mu.Lock()
		defer e.mu.Unlock()
		if e.current == ctx && ctx.Err() == nil {
			e.cancel()
		}
	}
	acceptLoop := func(ln net.Listener, listenPort int, critical bool) {
		if critical {
			defer stop()
		}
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
	go acceptLoop(ln4, port4, true)
	if ln6 != nil {
		go acceptLoop(ln6, port6, false)
	}
	context.AfterFunc(ctx, func() {
		_ = ln4.Close()
		if ln6 != nil {
			_ = ln6.Close()
		}
	})
	return port4, port6
}

func (e *Engine) handleTProxyConn(ctx context.Context, conn net.Conn, listenPort int, traffic *trafficCounters, owner ownerLookup, ca *debugCA) {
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

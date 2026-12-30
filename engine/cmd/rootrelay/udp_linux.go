package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"sync"
	"syscall"
	"time"

	"dev.axiomcap/engine/internal/rootrelay"
	"golang.org/x/sys/unix"
)

// Only the loopback listener receives traffic. A transparent reply socket
// binds the original destination, never the app-supplied client address.
func udpSocket(conf net.ListenConfig, network, address string, listener bool) (*net.UDPConn, error) {
	control := conf.Control
	conf.Control = func(n, a string, raw syscall.RawConn) error {
		if err := control(n, a, raw); err != nil {
			return err
		}
		if !listener {
			return setOption(unix.SOL_SOCKET, unix.SO_REUSEADDR, 1)(n, a, raw)
		}
		if n == "udp4" {
			return setOption(unix.SOL_IP, unix.IP_RECVORIGDSTADDR, 1)(n, a, raw)
		}
		return setOption(unix.SOL_IPV6, unix.IPV6_RECVORIGDSTADDR, 1)(n, a, raw)
	}
	pc, err := conf.ListenPacket(context.Background(), network, address)
	if err != nil {
		return nil, err
	}
	return pc.(*net.UDPConn), nil
}

func readUDP(c *net.UDPConn, b []byte) (rootrelay.Endpoints, int, error) {
	var control [128]byte
	n, oob, flags, client, err := c.ReadMsgUDPAddrPort(b, control[:])
	p := rootrelay.Endpoints{Client: client, UDP: true}
	if err != nil || flags&(unix.MSG_TRUNC|unix.MSG_CTRUNC) != 0 {
		return p, 0, err
	}
	messages, err := unix.ParseSocketControlMessage(control[:oob])
	if err != nil {
		return p, 0, nil
	}
	for i := range messages {
		sa, err := unix.ParseOrigDstAddr(&messages[i])
		if err != nil {
			continue
		}
		switch a := sa.(type) {
		case *unix.SockaddrInet4:
			p.Target = netip.AddrPortFrom(netip.AddrFrom4(a.Addr), uint16(a.Port))
		case *unix.SockaddrInet6:
			p.Target = netip.AddrPortFrom(netip.AddrFrom16(a.Addr), uint16(a.Port))
		}
	}
	return p, n, nil
}

// Check the marked path with an unrelated loopback target. The app must
// echo a framed challenge privately and the client must see the target
// port, not the TPROXY listener's port. No application traffic is routed.
func (r relay) checkUDP(ln *net.UDPConn, conf net.ListenConfig, network, host string, mark int) error {
	target, err := udpSocket(conf, network, net.JoinHostPort(host, "0"), false)
	if err != nil {
		return err
	}
	defer target.Close()
	limit := time.Now().Add(2 * time.Second)
	dialer := net.Dialer{Deadline: limit, Control: setOption(unix.SOL_SOCKET, unix.SO_MARK, mark)}
	client, err := dialer.Dial(network, target.LocalAddr().String())
	if err != nil {
		return err
	}
	defer client.Close()
	_ = client.SetDeadline(limit)
	_ = ln.SetReadDeadline(limit)
	defer ln.SetReadDeadline(time.Time{})
	var challenge [rootrelay.UDPCheckSize]byte
	_, _ = rand.Read(challenge[:])
	if _, err = client.Write(challenge[:]); err != nil {
		return err
	}
	var b [rootrelay.UDPCheckSize + 1]byte
	ends, n, err := readUDP(ln, b[:])
	if err != nil {
		return err
	}
	if ends.Client != client.LocalAddr().(*net.UDPAddr).AddrPort() || ends.Target != target.LocalAddr().(*net.UDPAddr).AddrPort() || !bytes.Equal(b[:n], challenge[:]) {
		return errors.New("UDP original destination mismatch")
	}
	app, err := r.open(rootrelay.Endpoints{UDP: true})
	if err != nil {
		return err
	}
	defer app.Close()
	_ = app.SetDeadline(limit)
	wire := rootrelay.NewDatagrams(app, 0)
	if _, err = wire.Write(b[:n]); err != nil {
		return err
	}
	if n, err = wire.Read(b[:]); err != nil {
		return err
	}
	if _, err = target.WriteToUDPAddrPort(b[:n], ends.Client); err != nil {
		return err
	}
	if n, err = client.Read(b[:]); err != nil {
		return err
	}
	if !bytes.Equal(b[:n], challenge[:]) {
		return errors.New("UDP relay check failed")
	}
	return nil
}

func openUDPListener(conf net.ListenConfig, network, host string) (*net.UDPConn, error) {
	ln, err := udpSocket(conf, network, net.JoinHostPort(host, "0"), true)
	if err != nil {
		return nil, err
	}
	// Binding loopback alone can't verify that foreign reply addresses
	// are permitted. Bind a documentation address without sending to it.
	foreign := "192.0.2.7:0"
	if network == "udp6" {
		foreign = "[2001:db8::7]:0"
	}
	probe, err := udpSocket(conf, network, foreign, false)
	if err != nil {
		_ = ln.Close()
		return nil, err
	}
	_ = probe.Close()
	return ln, nil
}

func (r relay) serveUDP(conf net.ListenConfig, network, host string, mark int) error {
	ln, err := openUDPListener(conf, network, host)
	if err != nil {
		return err
	}
	defer ln.Close()
	fmt.Println(ln.LocalAddr().(*net.UDPAddr).Port)
	if mark == 0 {
		return nil
	}
	if err = waitForHook(); err != nil {
		return err
	}
	if err = r.checkUDP(ln, conf, network, host, mark); err != nil {
		return err
	}
	ready()
	return r.serveUDPLoop(ln, conf, network)
}

func (r relay) serveUDPLoop(ln *net.UDPConn, conf net.ListenConfig, network string) error {
	// Bound queued data across all peers. Never let one backlogged flow
	// block the shared socket or create an unbounded number of goroutines.
	var mu sync.Mutex
	flows := make(map[rootrelay.Endpoints]chan []byte)
	queued := make(chan struct{}, 1024)
	b := make([]byte, 65535)
	for {
		ends, n, err := readUDP(ln, b)
		if errors.Is(err, unix.ENOBUFS) || errors.Is(err, unix.EINTR) {
			continue
		}
		if err != nil {
			return err
		}
		if !ends.Valid() {
			continue
		}
		mu.Lock()
		q := flows[ends]
		if q == nil && len(flows) < 512 {
			q = make(chan []byte, 32)
			flows[ends] = q
			go func() {
				r.forwardUDP(conf, network, ends, q, queued)
				mu.Lock()
				delete(flows, ends)
				close(q)
				mu.Unlock()
				for range q {
					<-queued
				}
			}()
		}
		if q != nil && len(q) < cap(q) && len(queued) < cap(queued) {
			queued <- struct{}{}
			q <- bytes.Clone(b[:n])
		}
		mu.Unlock()
	}
}

func (r relay) forwardUDP(conf net.ListenConfig, network string, ends rootrelay.Endpoints, q <-chan []byte, queued chan struct{}) {
	app, err := r.open(ends)
	if err != nil {
		return
	}
	defer app.Close()
	_ = app.SetDeadline(time.Time{})
	wire := rootrelay.NewDatagrams(app, ends.Target.Port())
	done := make(chan struct{})
	defer close(done)
	go func() {
		for {
			select {
			case b, ok := <-q:
				if !ok {
					return
				}
				<-queued
				_ = wire.SetWriteDeadline(time.Now().Add(3 * time.Second))
				if _, err := wire.Write(b); err != nil {
					return
				}
			case <-done:
				return
			}
		}
	}()
	var reply *net.UDPConn
	defer func() {
		if reply != nil {
			reply.Close()
		}
	}()
	var port uint16
	b := make([]byte, 65535)
	for {
		n, from, err := wire.ReadFrame(b)
		if err != nil || from == 0 {
			return
		}
		if port != from {
			source := netip.AddrPortFrom(ends.Target.Addr(), from)
			next, err := udpSocket(conf, network, source.String(), false)
			if err != nil {
				return
			}
			if reply != nil {
				reply.Close()
			}
			reply, port = next, from
		}
		if _, err = reply.WriteToUDPAddrPort(b[:n], ends.Client); err != nil && !errors.Is(err, unix.ENOBUFS) && !errors.Is(err, unix.EMSGSIZE) {
			return
		}
	}
}

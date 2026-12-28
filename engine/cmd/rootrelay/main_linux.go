// A single-family transparent listener for the duration of a Root session.
// SELinux may prohibit passing a Root descriptor to the app. Only the
// stream or datagrams and their endpoints cross the app-owned Unix socket.
package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"runtime"
	"strconv"
	"strings"
	"syscall"
	"time"

	"dev.axiomcap/engine/internal/rootrelay"
	"golang.org/x/sys/unix"
)

type relay struct {
	name string
	uid  uint32
}

func (r relay) open(endpoints rootrelay.Endpoints) (*net.UnixConn, error) {
	c, err := net.DialTimeout("unix", "@"+r.name, 2*time.Second)
	if err != nil {
		return nil, err
	}
	stream := c.(*net.UnixConn)
	_ = stream.SetDeadline(time.Now().Add(2 * time.Second))
	if !rootrelay.Peer(stream, r.uid) || endpoints.Write(stream) != nil {
		stream.Close()
		return nil, errors.New("cannot hand off stream")
	}
	return stream, nil
}

func (r relay) forward(c *net.TCPConn) {
	defer c.Close()
	ends := rootrelay.Endpoints{
		Client: c.RemoteAddr().(*net.TCPAddr).AddrPort(),
		Target: c.LocalAddr().(*net.TCPAddr).AddrPort(),
	}
	// No direct connections to the loopback listener, even from Root.
	if !ends.Valid() {
		return
	}
	u, err := r.open(ends)
	if err != nil {
		return
	}
	defer u.Close()
	_ = u.SetDeadline(time.Time{})
	go func() {
		_, _ = io.Copy(u, c)
		_ = u.CloseWrite()
	}()
	_, _ = io.Copy(c, u)
	_ = c.CloseWrite()
}

// The test destination is a second, reserved loopback port. Without the
// PREROUTING hook, a successful dial to that port cannot pass this test.
// The challenge makes a round trip through the app, never an upstream.
func (r relay) check(ln *net.TCPListener, network, host string, mark int) error {
	unused, err := net.Listen(network, net.JoinHostPort(host, "0"))
	if err != nil {
		return err
	}
	defer unused.Close()
	limit := time.Now().Add(2 * time.Second)
	d := net.Dialer{Deadline: limit, Control: setOption(unix.SOL_SOCKET, unix.SO_MARK, mark)}
	client, err := d.Dial(network, unused.Addr().String())
	if err != nil {
		return err
	}
	defer client.Close()
	_ = client.SetDeadline(limit)
	_ = ln.SetDeadline(limit)
	defer ln.SetDeadline(time.Time{})
	server, err := ln.AcceptTCP()
	if err != nil {
		return err
	}
	defer server.Close()
	_ = server.SetDeadline(limit)
	if server.LocalAddr().String() != unused.Addr().String() ||
		server.RemoteAddr().String() != client.LocalAddr().String() {
		return errors.New("original destination mismatch")
	}
	app, err := r.open(rootrelay.Endpoints{})
	if err != nil {
		return err
	}
	defer app.Close()
	_ = app.SetDeadline(limit)
	var challenge, reply [16]byte
	_, _ = rand.Read(challenge[:])
	if _, err = client.Write(challenge[:]); err != nil {
		return err
	}
	if _, err = io.CopyN(app, server, 16); err != nil {
		return err
	}
	if _, err = io.CopyN(server, app, 16); err != nil {
		return err
	}
	if _, err = io.ReadFull(client, reply[:]); err != nil {
		return err
	}
	if !bytes.Equal(challenge[:], reply[:]) {
		return errors.New("relay check failed")
	}
	return nil
}

func setOption(level, key, value int) func(string, string, syscall.RawConn) error {
	return func(_, _ string, raw syscall.RawConn) error {
		var sockErr error
		if err := raw.Control(func(fd uintptr) {
			sockErr = unix.SetsockoptInt(int(fd), level, key, value)
		}); err != nil {
			return err
		}
		return sockErr
	}
}

func run() error {
	if len(os.Args) != 6 || os.Geteuid() != 0 {
		return errors.New("invalid launch")
	}
	uid, err := strconv.ParseUint(os.Args[2], 10, 32)
	if err != nil || uid == 0 {
		return errors.New("invalid uid")
	}
	r := relay{name: os.Args[3], uid: uint32(uid)}
	if !strings.HasPrefix(r.name, rootrelay.Prefix) {
		return errors.New("invalid socket")
	}
	mark, err := strconv.ParseUint(os.Args[4], 0, 32)
	if err != nil {
		return err
	}
	network := os.Args[5] + os.Args[1]
	host, level, key := "127.0.0.1", unix.SOL_IP, unix.IP_TRANSPARENT
	switch network {
	case "tcp4", "udp4":
	case "tcp6", "udp6":
		host, level, key = "::1", unix.SOL_IPV6, unix.IPV6_TRANSPARENT
	default:
		return errors.New("invalid family")
	}
	conf := net.ListenConfig{Control: func(network, address string, raw syscall.RawConn) error {
		if err := setOption(level, key, 1)(network, address, raw); err != nil {
			return err
		}
		// With tcp_fwmark_accept enabled, a zero-mark listener can
		// inherit the client's routing mark and intercept its own SYN-ACK.
		// Protect only our local reply socket, as Android VPNs do.
		return setOption(unix.SOL_SOCKET, unix.SO_MARK, 0x20000)(network, address, raw)
	}}
	if os.Args[5] == "udp" {
		return r.serveUDP(conf, network, host, int(mark))
	}
	listener, err := conf.Listen(context.Background(), network, net.JoinHostPort(host, "0"))
	if err != nil {
		return err
	}
	defer listener.Close()
	ln := listener.(*net.TCPListener)
	fmt.Println(ln.Addr().(*net.TCPAddr).Port)
	if mark == 0 {
		return nil
	}
	if err = waitForHook(); err != nil {
		return err
	}
	if err = r.check(ln, network, host, int(mark)); err != nil {
		return err
	}
	ready()
	slots := make(chan struct{}, 512)
	for {
		c, err := ln.AcceptTCP()
		if err != nil {
			return err
		}
		select {
		case slots <- struct{}{}:
			go func() { defer func() { <-slots }(); r.forward(c) }()
		default:
			_ = c.Close()
		}
	}
}

func main() {
	// Also exit if the supervising shell is killed without running STOP.
	// Keep this thread alive for the lifetime of its parent-death signal.
	runtime.LockOSThread()
	parent := os.Getppid()
	if parent <= 1 || unix.Prctl(unix.PR_SET_PDEATHSIG, uintptr(unix.SIGTERM), 0, 0, 0) != nil || os.Getppid() != parent {
		os.Exit(1)
	}
	if err := run(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func waitForHook() error {
	// The shell creates this file in the private staging directory once
	// the marked loopback hook is installed. Never wait for it indefinitely.
	limit := time.Now().Add(4 * time.Second)
	for {
		if _, err := os.Stat("check"); err == nil {
			break
		}
		if time.Now().After(limit) {
			return errors.New("setup timed out")
		}
		time.Sleep(20 * time.Millisecond)
	}
	return nil
}

func ready() {
	fmt.Println("READY")
	_ = os.Stdout.Close()
	_ = os.Chdir("/")
}

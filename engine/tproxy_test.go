package main

import (
	"bufio"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"net"
	"net/http"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
)

func TestRootPortCheckLeavesCaptureRunning(t *testing.T) {
	e := newEngine()
	ctx := e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	_, session, _ := e.config()
	result, err := e.execute(command{Op: "rootPorts"}, nil)
	if err != nil {
		t.Fatal(err)
	}
	if _, id, active := e.config(); active != ctx || ctx.Err() != nil || id != session {
		t.Fatal("port probe replaced the active session")
	}
	ports := result.(map[string]int)
	for family, host := range map[string]string{"4": "127.0.0.1", "6": "::1"} {
		port := ports["Port"+family]
		if port == 0 {
			continue
		}
		addr := net.JoinHostPort(host, fmt.Sprint(port))
		ln, err := net.Listen("tcp"+family, addr)
		if err != nil {
			t.Fatalf("port probe retained %s: %v", addr, err)
		}
		ln.Close()
	}
}

func TestRootOptionalListeners(t *testing.T) {
	e := newEngine()
	ctx := e.switchMode(Config{Mode: "debug", Backend: "tproxy"})
	defer e.switchMode(Config{Mode: "off"})
	v4, v6 := e.connectTProxy(ctx, nil, nil, nil, nil)
	if v4 != 0 || v6 != 0 || ctx.Err() != nil {
		t.Fatal("TUN-only setup must not require a loopback listener")
	}
	ln6, err := net.Listen("tcp6", "[::1]:0")
	if err != nil {
		t.Skipf("IPv6 loopback unavailable: %v", err)
	}
	v4, v6 = e.connectTProxy(ctx, nil, ln6, nil, nil)
	if v4 != 0 || v6 != listenerPort(ln6) || ctx.Err() != nil {
		t.Fatal("IPv6-only listener must not require IPv4")
	}
}

func TestTProxyHTTPSAndOwnerAndTraffic(t *testing.T) {
	e := newEngine()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	e.signDigest = func(_, digest []byte) ([]byte, error) {
		return ecdsa.SignASN1(rand.Reader, key, digest)
	}
	pub, err := x509.MarshalPKIXPublicKey(key.Public())
	if err != nil {
		t.Fatal(err)
	}
	der, err := e.issueCA(pub)
	if err != nil {
		t.Fatal(err)
	}
	caCert, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	e.originalDst = func(*net.TCPConn) (net.IP, int, error) {
		return net.IPv4(198, 51, 100, 10), 443, nil
	}

	var seenProto, seenDstPort int
	var seenDstIP string
	owner := func(proto int, local string, lp int, remote string, rp int) string {
		seenProto, seenDstIP, seenDstPort = proto, remote, rp
		return "dev.netlab"
	}

	out, err := e.execute(command{
		Op:   "switch",
		Data: der,
		Config: Config{
			Mode:    "debug",
			Backend: "tproxy",
			Target:  "dev.netlab",
			HTTPS:   true,
			Rules:   []Rule{{ID: "b1", Name: "block-local", Action: "block", Enabled: true, Path: "/local"}},
		},
	}, owner)
	if err != nil {
		t.Fatal(err)
	}
	defer e.execute(command{Op: "switch", Config: Config{Mode: "off"}}, nil)

	reply := out.(map[string]any)
	port4 := reply["Port4"].(int)
	if port4 <= 0 || reply["Session"].(string) == "" || reply["UDP"] != false {
		t.Fatalf("unexpected switch reply: %+v", reply)
	}

	rawConn, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", port4), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer rawConn.Close()
	_ = rawConn.SetDeadline(time.Now().Add(3 * time.Second))

	roots := x509.NewCertPool()
	roots.AddCert(caCert)
	client := tls.Client(rawConn, &tls.Config{ServerName: "api.service.test", RootCAs: roots})
	if err := client.Handshake(); err != nil {
		t.Fatal(err)
	}
	if _, err := fmt.Fprint(client, "GET /local HTTP/1.1\r\nHost: api.service.test\r\nConnection: close\r\n\r\n"); err != nil {
		t.Fatal(err)
	}
	resp, err := http.ReadResponse(bufio.NewReader(client), nil)
	if err != nil {
		t.Fatal(err)
	}
	_, _ = io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != 403 {
		t.Fatalf("status = %d, want 403", resp.StatusCode)
	}

	x := waitFor(t, e, func(x Exchange) bool {
		return x.Path == "/local" && x.DeliveredCode == 403
	})
	if x.Source != "Root 透明代理 · HTTPS 抓包" || x.App != "dev.netlab" || x.Host != "api.service.test" || x.Protocol != "HTTPS/1.1" {
		t.Fatalf("unexpected exchange: %+v", x)
	}
	if seenProto != 6 || seenDstIP != "198.51.100.10" || seenDstPort != 443 {
		t.Fatalf("owner lookup got proto=%d dst=%s:%d", seenProto, seenDstIP, seenDstPort)
	}
	stats := e.counters()
	if stats.up.Load() == 0 || stats.down.Load() == 0 {
		t.Fatalf("expected non-zero traffic counters, got up=%d down=%d", stats.up.Load(), stats.down.Load())
	}
}

func TestTProxyPassthroughSelfLoopRejectionAndTeardown(t *testing.T) {
	echo, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer echo.Close()
	echoPort := echo.Addr().(*net.TCPAddr).Port
	go func() {
		for {
			c, err := echo.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				_, _ = io.Copy(c, c)
			}(c)
		}
	}()

	var targetPort atomic.Int32
	targetPort.Store(int32(echoPort))

	e := newEngine()
	e.originalDst = func(*net.TCPConn) (net.IP, int, error) {
		return net.IPv4(127, 0, 0, 1), int(targetPort.Load()), nil
	}

	out, err := e.execute(command{
		Op:     "switch",
		Config: Config{Mode: "debug", Backend: "tproxy"},
	}, func(int, string, int, string, int) string { return "dev.netlab" })
	if err != nil {
		t.Fatal(err)
	}
	port4 := out.(map[string]any)["Port4"].(int)

	// 1. Normal TCP passthrough works and records Source="Root 透明代理".
	c, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", port4), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	_ = c.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := c.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	_ = c.(*net.TCPConn).CloseWrite()
	got, err := io.ReadAll(c)
	c.Close()
	if err != nil || string(got) != "ping" {
		t.Fatalf("passthrough got %q err=%v", string(got), err)
	}
	x := waitFor(t, e, func(x Exchange) bool { return x.State == "连接结束" && x.Source == "Root 透明代理" })
	if x.Port != echoPort || x.App != "dev.netlab" {
		t.Fatalf("unexpected passthrough record: %+v", x)
	}

	// 2. Direct connection whose origDst points back to our own listener port is dropped.
	targetPort.Store(int32(port4))
	loopConn, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", port4), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	_ = loopConn.SetDeadline(time.Now().Add(time.Second))
	var b [1]byte
	if _, err := loopConn.Read(b[:]); err == nil {
		t.Fatal("expected self-loop connection to be closed")
	}
	loopConn.Close()

	// 3. Switching off closes the listener and marks engine unhealthy.
	if _, err := e.execute(command{Op: "switch", Config: Config{Mode: "off"}}, nil); err != nil {
		t.Fatal(err)
	}
	health, err := e.execute(command{Op: "health"}, nil)
	if err != nil || health.(map[string]any)["Healthy"].(bool) {
		t.Fatalf("expected unhealthy after off: %+v err=%v", health, err)
	}
	if conn, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", port4), 300*time.Millisecond); err == nil {
		conn.Close()
		t.Fatal("listener remained open after switch off")
	}
}

func TestAttachRootTunLifecycle(t *testing.T) {
	e := newEngine()
	out, err := e.execute(command{
		Op:     "switch",
		Config: Config{Mode: "debug", Backend: "tproxy"},
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer e.execute(command{Op: "switch", Config: Config{Mode: "off"}}, nil)
	session := out.(map[string]any)["Session"].(string)

	// Stale session must be rejected and close the handed-off descriptor.
	stalePair, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_STREAM, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer syscall.Close(stalePair[1])
	if _, err := e.execute(command{Op: "attachRootTun", Session: "wrong-session", FD: stalePair[0]}, nil); err == nil {
		t.Fatal("expected error for stale session")
	}
	var buf [1]byte
	if n, err := syscall.Read(stalePair[1], buf[:]); n != 0 || err != nil {
		t.Fatalf("expected peer EOF after rejected FD close, got n=%d err=%v", n, err)
	}

	// Active tproxy session accepts lazy TUN attachment and closes it on switch off.
	pair, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_STREAM, 0)
	if err != nil {
		t.Fatal(err)
	}
	defer syscall.Close(pair[1])
	if err := syscall.SetNonblock(pair[0], true); err != nil {
		t.Fatal(err)
	}
	if _, err := e.execute(command{Op: "attachRootTun", Session: session, FD: pair[0]}, nil); err != nil {
		t.Fatalf("attachRootTun failed: %v", err)
	}
	if _, err := e.execute(command{Op: "switch", Config: Config{Mode: "off"}}, nil); err != nil {
		t.Fatal(err)
	}
	if n, err := syscall.Read(pair[1], buf[:]); n != 0 || err != nil {
		t.Fatalf("expected peer EOF after session teardown, got n=%d err=%v", n, err)
	}
}

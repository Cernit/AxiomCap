package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"io"
	"net"
	"net/http"
	"strings"
	"syscall"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/query"
	"golang.org/x/net/http2"
)

func TestIsClientAbortedHandshake(t *testing.T) {
	for _, tc := range []struct {
		name string
		err  error
		want bool
	}{
		{"nil", nil, false},
		{"eof", io.EOF, true},
		{"unexpected eof", io.ErrUnexpectedEOF, true},
		{"econnreset", &net.OpError{Op: "read", Err: syscall.ECONNRESET}, true},
		{"epipe", &net.OpError{Op: "write", Err: syscall.EPIPE}, true},
		{"tls alert type", tls.AlertError(42), false},
		{"wrapped tls alert", &net.OpError{Op: "remote error", Err: tls.AlertError(46)}, false},
		{"remote error string", errors.New("remote error: tls: bad certificate"), false},
		{"timeout", context.DeadlineExceeded, false},
	} {
		if got := isClientAbortedHandshake(tc.err); got != tc.want {
			t.Errorf("%s: isClientAbortedHandshake(%v) = %v, want %v", tc.name, tc.err, got, tc.want)
		}
	}
}

func TestRecentH2TrackerBranches(t *testing.T) {
	var tr recentH2Tracker
	const sess, app, host = "s1", "com.example.cronet", "cdn.example.test"

	// 1. Sibling finishes H2 shortly after loser fails: loser wakes immediately and matches.
	started := time.Now()
	endWinner := tr.begin(sess, app, host)
	endLoser := tr.begin(sess, app, host)
	endLoser()

	go func() {
		time.Sleep(5 * time.Millisecond)
		tr.recordH2(sess, app, host, time.Now())
		endWinner()
	}()
	if !tr.isCanceledH2Race(sess, app, host, started) {
		t.Fatal("expected loser waiting on in-flight H2 sibling to match")
	}

	// 2. Fresh connection started well after the last H2 handshake does NOT match.
	lateStart := time.Now().Add(recentH2StartSkew + 50*time.Millisecond)
	if tr.isCanceledH2Race(sess, app, host, lateStart) {
		t.Fatal("expected connection started well after prior H2 not to match as H2 race")
	}

	// 3. Two siblings both fail without negotiating H2: waiter wakes early and returns false.
	const failHost = "down.example.test"
	failStart := time.Now()
	endA := tr.begin(sess, app, failHost)
	endB := tr.begin(sess, app, failHost)
	endB()
	go func() {
		time.Sleep(5 * time.Millisecond)
		endA()
	}()
	if tr.isCanceledH2Race(sess, app, failHost, failStart) {
		t.Fatal("expected failed sibling without H2 negotiation not to match")
	}
}

// buildMinimalClientHello captures a real Go crypto/tls ClientHello record offering
// the specified SNI and ALPN protocols so tests can abort the socket right after sending it.
func buildMinimalClientHello(t *testing.T, serverName string, nextProtos []string) []byte {
	t.Helper()
	a, b := net.Pipe()
	done := make(chan []byte, 1)
	go func() {
		defer b.Close()
		buf := make([]byte, 4096)
		n, _ := b.Read(buf)
		done <- append([]byte(nil), buf[:n]...)
	}()
	c := tls.Client(a, &tls.Config{
		ServerName:         serverName,
		NextProtos:         nextProtos,
		InsecureSkipVerify: true,
	})
	_ = c.SetDeadline(time.Now().Add(time.Second))
	_ = c.Handshake()
	_ = c.Close()
	raw := <-done
	if len(raw) < 40 {
		t.Fatalf("failed to capture ClientHello bytes (len=%d)", len(raw))
	}
	return raw
}

func TestTLSH2RaceCancelVsRealHandshakeFailure(t *testing.T) {
	e, ca := testAuthority(t, "com.example.cronet")
	cfg, _, ctx := e.config()
	cfg.Rules = []Rule{rule("block", "/local")}
	ctx = e.switchMode(cfg)
	defer e.switchMode(Config{Mode: "off"})

	roots := x509.NewCertPool()
	roots.AddCert(ca.root)
	_, otherCA := testAuthority(t, "other")
	wrongRoots := x509.NewCertPool()
	wrongRoots.AddCert(otherCA.root)

	startFlow := func(conn net.Conn, cid string) {
		f := flow{App: "com.example.cronet", IP: "127.0.0.1", Port: 443, Connection: cid, Source: "Root 透明代理"}
		go e.tcp(ctx, f, conn, ca)
	}

	// 1. Cold bare EOF to a host with NO prior H2 handshake must still be "握手失败".
	coldClient, coldServer := net.Pipe()
	coldCID := uid()
	startFlow(coldServer, coldCID)
	coldHello := buildMinimalClientHello(t, "cold.example.test", []string{"h2", "http/1.1"})
	if _, err := coldClient.Write(coldHello); err != nil {
		t.Fatal(err)
	}
	// Read ServerHello flight then close cleanly without TLS Alert -> EOF.
	_ = coldClient.SetReadDeadline(time.Now().Add(3 * time.Second))
	buf := make([]byte, 8192)
	_, _ = coldClient.Read(buf)
	_ = coldClient.Close()

	coldRow := waitFor(t, e, func(x Exchange) bool { return x.Connection == coldCID })
	if coldRow.State != "握手失败" || coldRow.TLSReason != "handshake" {
		t.Fatalf("cold bare EOF must stay 握手失败/handshake, got state=%q reason=%q note=%q",
			coldRow.State, coldRow.TLSReason, coldRow.Note)
	}

	// 2. Race two connections to the same host: winner negotiates h2, loser closes cleanly (EOF).
	raceHost := "cdn.example.test"
	winClient, winServer := net.Pipe()
	winCID := uid()
	startFlow(winServer, winCID)

	winTLS := tls.Client(winClient, &tls.Config{
		ServerName: raceHost,
		RootCAs:    roots,
		NextProtos: []string{"h2", "http/1.1"},
	})
	if err := winTLS.Handshake(); err != nil {
		t.Fatalf("winner H2 handshake failed: %v", err)
	}
	if got := winTLS.ConnectionState().NegotiatedProtocol; got != "h2" {
		t.Fatalf("winner ALPN = %q, want h2", got)
	}
	// Send one H2 request on winner so the connection stays cleanly exercised.
	h2Tr := &http2.Transport{}
	cc, err := h2Tr.NewClientConn(winTLS)
	if err != nil {
		t.Fatalf("NewClientConn: %v", err)
	}
	defer cc.Close()
	req, _ := http.NewRequestWithContext(t.Context(), "GET", "https://"+raceHost+"/local", nil)
	resp, err := cc.RoundTrip(req)
	if err != nil {
		t.Fatalf("winner RoundTrip: %v", err)
	}
	_ = resp.Body.Close()

	// Loser starts within the H2 race window, sends ClientHello offering h2, reads ServerHello, and closes (EOF).
	loseClient, loseServer := net.Pipe()
	loseCID := uid()
	startFlow(loseServer, loseCID)
	loseHello := buildMinimalClientHello(t, raceHost, []string{"h2", "http/1.1"})
	if _, err := loseClient.Write(loseHello); err != nil {
		t.Fatal(err)
	}
	_ = loseClient.SetReadDeadline(time.Now().Add(3 * time.Second))
	_, _ = loseClient.Read(buf)
	_ = loseClient.Close()

	loseRow := waitFor(t, e, func(x Exchange) bool { return x.Connection == loseCID })
	if loseRow.State != "握手已取消" || loseRow.TLSReason != "" {
		t.Fatalf("H2 racing cancel must be 握手已取消 with empty TLSReason, got state=%q reason=%q note=%q",
			loseRow.State, loseRow.TLSReason, loseRow.Note)
	}
	if !strings.Contains(loseRow.Note, "HTTP/2") {
		t.Fatalf("expected H2 cancel explanation in Note, got %q", loseRow.Note)
	}
	if (diskIndex{State: loseRow.State}).matches("errors", "") {
		t.Fatalf("canceled H2 race must not match errors filter")
	}
	if (&query.Row{State: loseRow.State, TLSReason: loseRow.TLSReason}).Outcome().IsFailure {
		t.Fatalf("canceled H2 race must not be classified as failure")
	}

	// 3. Real cert rejection (TLS Alert) to the SAME host right after H2 success must STILL be "握手失败".
	alertClient, alertServer := net.Pipe()
	alertCID := uid()
	startFlow(alertServer, alertCID)
	alertTLS := tls.Client(alertClient, &tls.Config{
		ServerName: raceHost,
		RootCAs:    wrongRoots,
		NextProtos: []string{"h2", "http/1.1"},
	})
	_ = alertTLS.SetDeadline(time.Now().Add(3 * time.Second))
	if err := alertTLS.Handshake(); err == nil {
		t.Fatal("expected alert client to reject untrusted cert")
	}
	_ = alertTLS.Close()

	alertRow := waitFor(t, e, func(x Exchange) bool { return x.Connection == alertCID })
	if alertRow.State != "握手失败" || alertRow.TLSReason != "handshake" {
		t.Fatalf("explicit TLS alert must remain 握手失败/handshake even after recent H2, got state=%q reason=%q note=%q",
			alertRow.State, alertRow.TLSReason, alertRow.Note)
	}
}

package main

import (
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"os"
	"strings"
	"testing"
	"time"
)

func TestRemoteLANPairingNearExpiry(t *testing.T) {
	// A wall deadline reconstructed without a monotonic reading must
	// remain the upper bound across repeated pairing attempts.
	expires := time.Now().Add(30 * time.Second).Round(0)
	s := remoteServer{expires: expires}
	for range 2 {
		s.openPairingLocked()
		if !s.pairUntil.Equal(expires) || !s.expires.Equal(expires) {
			t.Fatal(s.pairUntil, s.expires)
		}
	}
}

func TestRemoteLANExpiredBeforeTLS(t *testing.T) {
	// Simulate a late timer after sleep. Even without an HTTP request,
	// the first new connection must retire the window and tell the host.
	e := newEngine()
	closed := make(chan struct{})
	e.remote.closed = func() { close(closed) }
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	expired := remoteListener{ln, time.Now().Add(-time.Second)}
	e.remote.mu.Lock()
	s, err := e.serveRemoteLocked(t.TempDir(), expired, netip.MustParsePrefix("127.0.0.1/32"), true)
	if err == nil {
		s.standbyLocked(captureDevice{Standby: true, BackgroundStart: true})
	}
	e.remote.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	c, err := net.DialTimeout("tcp4", s.host, time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	select {
	case <-closed:
	case <-time.After(2 * time.Second):
		t.Fatal("listener left open waiting for TLS")
	}
	if e.remote.current != nil || e.control.standby || !e.control.requiresWorkspace() {
		t.Fatal("expired window kept standby privileges")
	}
}

func TestRemoteLANRequiresExplicitPrivateInterface(t *testing.T) {
	e := newEngine()
	root := t.TempDir()
	for _, link := range []string{"", "localhost", "0.0.0.0/0", "10.0.0.2/7", "127.0.0.1/8", "169.254.1.1/16",
		"2001:db8::1/64", "::ffff:192.168.1.1/120", "192.168.0.1/32", "203.0.113.1/24"} {
		if _, err := e.remoteCommand(command{Op: "remoteStartLAN", Path: root, LAN: link}); err == nil || e.remote.current != nil {
			t.Fatal("invalid LAN request started a listener", link)
		}
	}
	if _, err := e.remoteCommand(command{Op: "remoteStart", Path: root, LAN: "192.168.1.2/24"}); err == nil {
		t.Fatal("loopback start accepted LAN")
	}
	for _, link := range []string{"10.0.0.2/8", "172.16.0.2/12", "192.168.23.4/24"} {
		p, err := remoteLANPrefix(link)
		if err != nil || p.String() != link {
			t.Fatal("bad private link", link, err)
		}
	}
	d := startRemoteTest(t)
	if _, err := d.e.remoteCommand(command{Op: "remoteStartLAN", Path: d.root, LAN: "192.168.1.2/24"}); err != errReadBusy {
		t.Fatal("implicit transport switch", err)
	}
	if _, err := d.e.remoteCommand(command{Op: "remotePairing", ID: d.host(command{Op: "remoteStatus"}).Window}); err != errReadMissing {
		t.Fatal("pairing window on loopback", err)
	}
}

// Exercise the real TLS stack without exposing a test server on the developer's LAN.
func startTLSTest(t *testing.T, d *remoteTest) remoteStatus {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	d.e.remote.mu.Lock()
	s, err := d.e.serveRemoteLocked(d.root, ln, netip.MustParsePrefix("127.0.0.1/32"), true)
	d.e.remote.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { d.host(command{Op: "remoteStop", ID: s.window}) })
	state := d.host(command{Op: "remoteStatus"})
	d.base = "https://" + s.host
	// Collect the public leaf once and compare it with the host-only pin.
	c, err := tls.Dial("tcp4", s.host, &tls.Config{InsecureSkipVerify: true})
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	cs := c.ConnectionState()
	leaf := cs.PeerCertificates[0]
	sum := sha256.Sum256(leaf.Raw)
	if cs.Version != tls.VersionTLS13 || hex.EncodeToString(sum[:]) != state.Pin ||
		leaf.IsCA || leaf.VerifyHostname("127.0.0.1") != nil || leaf.NotAfter.After(s.expires) ||
		state.PairUntilMs <= time.Now().UnixMilli() || state.PairUntilMs > time.Now().Add(pairLifetime).UnixMilli() {
		t.Fatal("wrong identity or pairing window")
	}
	roots := x509.NewCertPool()
	roots.AddCert(leaf)
	d.http = http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{RootCAs: roots}}, Timeout: 3 * time.Second}
	return state
}

func TestRemoteLANIdentityPairingAndRevocation(t *testing.T) {
	d := &remoteTest{t: t, e: newEngine(), root: t.TempDir()}
	first := startTLSTest(t, d)
	id := importShop(t, d.e, d.root)
	host := strings.TrimPrefix(d.base, "https://")
	if c, err := tls.Dial("tcp4", host, &tls.Config{MaxVersion: tls.VersionTLS12, InsecureSkipVerify: true}); err == nil {
		c.Close()
		t.Fatal("accepted pre-1.3 handshake")
	}
	if r, err := d.http.Get("http://" + host + "/"); err == nil {
		r.Body.Close()
		if r.StatusCode < 400 {
			t.Fatal("accepted cleartext")
		}
	}
	req, _ := http.NewRequest("POST", d.base+"/v1/pair", strings.NewReader(`{"client":"web"}`))
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Origin", "http://"+host)
	r, err := d.http.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	r.Body.Close()
	if r.StatusCode != 403 {
		t.Fatal("accepted cleartext origin")
	}

	web := d.pair("web")
	status := d.host(command{Op: "remoteApprove", ID: web.id, IDs: []string{id}})
	if status.Peers[0].Address != "127.0.0.1" {
		t.Fatal("no peer address on phone")
	}
	// Neither a forwarded address nor a valid token lets another source
	// inherit a LAN approval.
	moved := httptest.NewRequest("POST", d.base+"/v1/capabilities", strings.NewReader("{}"))
	moved.RemoteAddr = "127.0.0.2:9999"
	moved.Header.Set("X-Forwarded-For", "127.0.0.1")
	moved.Header.Set("Authorization", "Bearer "+web.token)
	if _, err := d.e.remote.current.authorize(moved, "web"); err != errUnauthorized {
		t.Fatal("grant followed IP change", err)
	}
	d.e.remote.mu.Lock()
	d.e.remote.current.pairUntil = time.Now().Add(-time.Second)
	d.e.remote.mu.Unlock()
	if got := d.post(testPeer{}, "pair", `{"client":"mcp"}`, 403, nil); !strings.Contains(got, "pairing_closed") {
		t.Fatal("unexpected expiry", got)
	}
	d.post(web, "capabilities", "{}", 200, nil)
	if _, err := d.e.remoteCommand(command{Op: "remotePairing", ID: uid()}); err != errReadMissing {
		t.Fatal("stale window reopened pairing")
	}
	if next := d.host(command{Op: "remotePairing", ID: first.Window}); next.ExpiresMs != first.ExpiresMs || next.Pin != first.Pin {
		t.Fatal("new pairing window extended or replaced listener")
	}
	ai := d.pair("mcp")
	d.host(command{Op: "remoteApprove", ID: ai.id, IDs: []string{id}})
	query := fmt.Sprintf(`{"sessionId":%q,"source":"closedHistory","filter":{"upstreamCode":503}}`, id)
	if a, b := d.post(web, "records_list", query, 200, nil), d.post(ai, "records_list", query, 200, nil); a != b || !strings.Contains(a, `"durationMs":910`) {
		t.Fatal("cross-client mismatch")
	}
	d.post(testPeer{role: "mcp", token: web.token}, "capabilities", "{}", 401, nil)
	d.host(command{Op: "remoteRevoke", ID: ai.id})
	d.post(ai, "capabilities", "{}", 401, nil)
	d.post(web, "capabilities", "{}", 200, nil)
	oldClient := d.http
	d.host(command{Op: "remoteStop", ID: first.Window})
	second := startTLSTest(t, d)
	if first.Pin == second.Pin || second.Window == first.Window {
		t.Fatal("reused identity")
	}
	if r, err := oldClient.Get(d.base + "/"); err == nil {
		r.Body.Close()
		t.Fatal("previous trust anchor accepted new listener")
	}
	d.post(web, "capabilities", "{}", 401, nil)
}

func TestRemoteLANRejectOffLinkBeforeTLS(t *testing.T) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	filter := subnetListener{ln, netip.MustParsePrefix("10.0.0.1/24")}
	done := make(chan struct{})
	go func() {
		defer close(done)
		c, err := filter.Accept()
		if err == nil {
			c.Close()
			t.Error("accepted off-link connection")
		}
	}()
	c, err := net.DialTimeout("tcp4", ln.Addr().String(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := c.Read(make([]byte, 1)); err == nil || errors.Is(err, os.ErrDeadlineExceeded) {
		t.Fatal("off-link connection not closed", err)
	}
	ln.Close()
	<-done
}

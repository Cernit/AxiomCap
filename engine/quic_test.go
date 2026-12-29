package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"io"
	"net"
	"net/http"
	"strings"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/rootrelay"
	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
)

// A single-peer UDP socket emulates the connected gonet endpoint. Neither
// side gets to use the other's TLS session, certificate or stream state.
type udpPeer struct {
	*net.UDPConn
	peer *net.UDPAddr
}

func (p *udpPeer) Read(b []byte) (int, error) {
	n, a, err := p.UDPConn.ReadFromUDP(b)
	if err == nil && p.peer == nil {
		p.peer = a
	}
	return n, err
}
func (p *udpPeer) Write(b []byte) (int, error) { return p.UDPConn.WriteToUDP(b, p.peer) }
func (p *udpPeer) RemoteAddr() net.Addr        { return p.peer }

func listenUDP(t *testing.T) *net.UDPConn {
	t.Helper()
	c, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	return c
}

func (r *multiplexRig) setupQUIC(t *testing.T, ctx context.Context, origin http.Handler, cert *tls.Certificate, ca *axiomCapCA, version quic.Version, app string) {
	t.Helper()
	server := listenUDP(t)
	srv := &http3.Server{Handler: origin, TLSConfig: &tls.Config{Certificates: []tls.Certificate{*cert}}, QUICConfig: &quic.Config{Versions: []quic.Version{version}}}
	go func() { _ = srv.Serve(server) }()
	t.Cleanup(func() { srv.Close() })
	front := listenUDP(t)
	done := make(chan struct{})
	go func() {
		defer close(done)
		r.fronts.Add(1)
		f := flow{App: app, IP: "127.0.0.1", Port: server.LocalAddr().(*net.UDPAddr).Port, Connection: uid(), Source: "本地 VPN"}
		r.udp(ctx, f, &udpPeer{UDPConn: front}, ca)
	}()
	t.Cleanup(func() {
		r.switchMode(Config{Mode: "off"})
		select {
		case <-done:
		case <-time.After(2 * time.Second):
			t.Error("QUIC listener survived session shutdown")
		}
	})
	tr := r.h3Transport(front.LocalAddr().String(), version)
	t.Cleanup(func() { tr.Close() })
	r.client = &http.Client{Transport: tr, Timeout: 5 * time.Second}
}

func TestQUICSelection(t *testing.T) {
	for _, tc := range []struct {
		name, app       string
		withCA, capture bool
		version         quic.Version
	}{
		{"QUICv2", "probe", true, true, quic.Version2},
		{"no CA", "probe", false, false, quic.Version1},
		{"excluded", "probe", true, false, quic.Version2},
		{"unknown app", "", true, false, quic.Version2},
		{"other app", "other", true, false, quic.Version1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			e, ca := testAuthority(t, "probe")
			r := &multiplexRig{Engine: e, url: "https://api.test"}
			_, _, ctx := e.config()
			e.originRoots = x509.NewCertPool()
			e.originRoots.AddCert(ca.root)
			cert, err := ca.certificate(&tls.ClientHelloInfo{ServerName: "api.test"})
			if err != nil {
				t.Fatal(err)
			}
			if tc.name == "excluded" {
				e.updateRules(Config{TLS: httpsPolicy{Exclude: []string{"*.test"}}, Rules: []Rule{rule("block", "/local")}})
			}
			if !tc.withCA {
				ca = nil
			}
			origin := http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				if req.ProtoMajor != 3 {
					t.Errorf("not HTTP/3: %s", req.Proto)
				}
				io.WriteString(w, "upstream")
			})
			r.setupQUIC(t, ctx, origin, cert, ca, tc.version, tc.app)
			if got := <-r.fetch(t.Context(), "/test"); got != (result{200, "upstream"}) {
				t.Fatal(got)
			}
			x := waitFor(t, e, func(x Exchange) bool { return x.State == "已完成" || x.State == "数据报" })
			if x.Transport != "QUIC "+tc.version.String() || x.Host != "api.test" || x.ALPN != "h3" {
				t.Fatal(x)
			}
			if tc.name == "excluded" && x.TLSReason != "excluded" {
				t.Fatal(x.TLSReason)
			}
			if tc.capture {
				if x.Protocol != "HTTPS/3" || x.Request == nil || x.Response == nil || x.UpstreamProtocol != "HTTPS/3" || !x.CanReplay {
					t.Fatal(x)
				}
			} else if x.Method != "" || x.Protocol != "QUIC" || x.Request != nil || x.Response != nil || x.CanReplay {
				t.Fatal(x)
			}
			want := 200
			if tc.capture {
				want = 403
			}
			if got := <-r.fetch(t.Context(), "/local"); got.code != want {
				t.Fatal(got)
			}
		})
	}
}

func TestNonHTTPQUICRoundTrip(t *testing.T) {
	e, ca := testAuthority(t, "probe")
	_, _, ctx := e.config()
	defer e.switchMode(Config{Mode: "off"})
	_, srvCA := testAuthority(t, "server")
	cert, err := srvCA.certificate(&tls.ClientHelloInfo{ServerName: "resolver.test"})
	if err != nil {
		t.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AddCert(srvCA.root) // Deliberately only trust the original endpoint.
	server := listenUDP(t)
	ln, err := quic.Listen(server, &tls.Config{Certificates: []tls.Certificate{*cert}, NextProtos: []string{"doq"}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	front := listenUDP(t)
	f := flow{App: "probe", IP: "127.0.0.1", Port: server.LocalAddr().(*net.UDPAddr).Port, Connection: uid()}
	go e.udp(ctx, f, &udpPeer{UDPConn: front}, ca)
	timeout, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	client, err := dialQUIC(timeout, front.LocalAddr().String(), &tls.Config{ServerName: "resolver.test", RootCAs: roots, NextProtos: []string{"doq"}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer client.CloseWithError(0, "")
	got, err := ln.Accept(timeout)
	if err != nil {
		t.Fatal(err)
	}
	defer got.CloseWithError(0, "")
	x := waitFor(t, e, func(x Exchange) bool { return x.Protocol == "QUIC" })
	if x.Application != "DoQ" || x.Host != "resolver.test" || x.Request != nil {
		t.Fatal(x)
	}
}

func TestUDPUnknownAndIncompleteInitialPreserved(t *testing.T) {
	for _, initial := range []bool{false, true} {
		e, ca := testAuthority(t, "probe")
		_, _, ctx := e.config()
		defer e.switchMode(Config{Mode: "off"})
		dst, front := listenUDP(t), listenUDP(t)
		src, err := net.Dial("udp", front.LocalAddr().String())
		if err != nil {
			t.Fatal(err)
		}
		defer src.Close()
		f := flow{App: "probe", IP: "127.0.0.1", Port: dst.LocalAddr().(*net.UDPAddr).Port}
		go e.udp(ctx, f, &udpPeer{UDPConn: front}, ca)
		data := []byte("not a QUIC packet")
		if initial {
			data = make([]byte, 1200)
			data[0], data[4], data[5], data[16] = 0xc0, 1, 8, 40
			if initialVersion(data) == 0 {
				t.Fatal("test should exercise failed QUIC probe")
			}
		}
		all := [][]byte{data, []byte("second"), bytes.Repeat([]byte{'z'}, 2200)}
		for _, pkt := range all {
			if _, err := src.Write(pkt); err != nil {
				t.Fatal(err)
			}
		}
		dst.SetReadDeadline(time.Now().Add(2 * time.Second))
		for _, want := range all {
			b := make([]byte, 4096)
			n, _, err := dst.ReadFromUDP(b)
			if err != nil || !bytes.Equal(b[:n], want) {
				t.Fatal("lost or corrupted datagram", err, n, len(want))
			}
		}
		waitFor(t, e, func(x Exchange) bool { return x.Protocol == "UDP" && x.Host == "" })
	}
}

func TestRootHTTP3IPv6Upstream(t *testing.T) {
	server, err := net.ListenUDP("udp6", &net.UDPAddr{IP: net.IPv6loopback})
	if err != nil {
		t.Skipf("IPv6 loopback unavailable: %v", err)
	}
	defer server.Close()
	e, ca := testAuthority(t, "probe")
	cfg, _, _ := e.config()
	cfg.Backend = "tproxy"
	cfg.Rules = []Rule{rule("request", "/ipv6"), rule("response", "/ipv6")}
	ctx := e.switchMode(cfg)
	defer e.switchMode(Config{Mode: "off"})
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(ca.root)
	cert, err := ca.certificate(&tls.ClientHelloInfo{ServerName: "api.test"})
	if err != nil {
		t.Fatal(err)
	}
	origin := &http3.Server{
		TLSConfig: &tls.Config{Certificates: []tls.Certificate{*cert}},
		Handler: http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
			if req.Host != "api.test" || req.ProtoMajor != 3 || req.TLS.ServerName != "api.test" {
				t.Error("unexpected HTTP/3 upstream authority")
			}
			if req.URL.Query().Get("page") != "2" {
				t.Error("request edit did not reach upstream")
			}
			w.Header().Set("Content-Length", "9")
			io.WriteString(w, "from IPv6")
		}),
	}
	go func() { _ = origin.Serve(server) }()
	defer origin.Close()
	front := listenUDP(t)
	f := flow{IP: "::1", Port: server.LocalAddr().(*net.UDPAddr).Port, App: "probe", Connection: uid(), Source: "Root 透明代理"}
	go e.udp(ctx, f, &udpPeer{UDPConn: front}, ca)
	client := e.h3Transport(front.LocalAddr().String(), quic.Version2)
	defer client.Close()
	rig := &multiplexRig{Engine: e, url: "https://api.test", client: &http.Client{Transport: client, Timeout: 5 * time.Second}}
	done := rig.fetch(t.Context(), "/ipv6?page=1")
	request := pending(t, e)
	edited := *request.Request
	edited.URL = rig.url + "/ipv6?page=2"
	if err := e.resolve(request.Ticket, decision{edit, &edited}); err != nil {
		t.Fatal(err)
	}
	response := pending(t, e)
	if response.ID != request.ID || response.Response == nil || string(response.Response.Body) != "from IPv6" {
		t.Fatal("missing original response", response)
	}
	if err := e.resolve(response.Ticket, decision{edit, &Message{Code: 201, Body: []byte("edited")}}); err != nil {
		t.Fatal(err)
	}
	if got := <-done; got != (result{201, "edited"}) {
		t.Fatal(got)
	}
	x := waitFor(t, e, func(x Exchange) bool { return x.State == "已修改" })
	if x.Code != 200 || x.DeliveredCode != 201 || x.RequestAction != edit || x.ResponseAction != edit ||
		x.Protocol != "HTTPS/3" || x.UpstreamProtocol != x.Protocol || x.IP != "::1" ||
		x.Source != "Root 透明代理 · HTTPS 抓包" || x.Transport != "QUIC v2" {
		t.Fatal(x)
	}
}

func TestQUICSharedTupleOversize(t *testing.T) {
	a, b := net.Pipe()
	defer a.Close()
	defer b.Close()
	limit := time.Now().Add(2 * time.Second)
	_ = a.SetDeadline(limit)
	_ = b.SetDeadline(limit)
	tx := rootrelay.NewDatagrams(a, 443)
	p := &quicEndpoint{Conn: rootrelay.NewDatagrams(b, 443), scratch: make([]byte, 1200, 65535)}
	p.committed.Store(true)
	go func() {
		_, _ = tx.Write(make([]byte, 4096))
		_, _ = tx.Write([]byte("next"))
	}()
	buf := make([]byte, 1500)
	if n, _, err := p.ReadFrom(buf); err != nil || string(buf[:n]) != "next" {
		t.Fatal(n, err)
	}
}

// Two QUIC connections with separate connection IDs can share a single
// UDP socket and server. Closing one must not close the other.
func TestQUICSharedTuple(t *testing.T) {
	e, ca := testAuthority(t, "probe")
	_, _, ctx := e.config()
	defer e.switchMode(Config{Mode: "off"})
	roots := x509.NewCertPool()
	roots.AddCert(ca.root)
	front, app := listenUDP(t), listenUDP(t)
	f := flow{App: "probe", IP: "127.0.0.1", Port: 443, Connection: uid()}
	go e.udp(ctx, f, &udpPeer{UDPConn: front}, ca)
	transport := &quic.Transport{Conn: app}
	defer transport.Close()
	timeout, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	dial := func(version quic.Version, host string) (*quic.Conn, error) {
		return transport.Dial(timeout, front.LocalAddr(), &tls.Config{RootCAs: roots, ServerName: host, NextProtos: []string{"h3"}}, &quic.Config{Versions: []quic.Version{version}})
	}
	request := func(client *http3.ClientConn) {
		t.Helper()
		req, _ := http.NewRequestWithContext(timeout, "GET", "https://api.test/local", nil)
		resp, err := client.RoundTrip(req)
		if err != nil {
			t.Fatal(err)
		}
		defer resp.Body.Close()
		if resp.StatusCode != 403 || resp.ProtoMajor != 3 {
			t.Fatal(resp)
		}
	}
	h3 := new(http3.Transport)
	first, err := dial(quic.Version1, "api.test")
	if err != nil {
		t.Fatal(err)
	}
	defer first.CloseWithError(0, "")
	request(h3.NewClientConn(first))
	second, err := dial(quic.Version2, "api.test")
	if err != nil {
		t.Fatal(err)
	}
	defer second.CloseWithError(0, "")
	stillOpen := h3.NewClientConn(second)
	request(stillOpen)
	_ = first.CloseWithError(0, "")
	if other, err := dial(quic.Version1, "other.test"); err == nil {
		_ = other.CloseWithError(0, "")
		t.Fatal("a second authority inherited the original decision")
	}
	request(stillOpen)
	for _, version := range []string{"QUIC v1", "QUIC v2"} {
		waitFor(t, e, func(x Exchange) bool {
			return x.Connection == f.Connection && x.Transport == version && x.DeliveredCode == 403
		})
	}
}

func TestQUICNoSNIIPDecryption(t *testing.T) {
	e, ca := testAuthority(t, "probe")
	macKey := bytes.Repeat([]byte{0x66}, 32)
	ca.setShadowMac(macKey, 41)
	_, _, ctx := e.config()
	_, srvCA := testAuthority(t, "server")
	originCert, err := srvCA.certificateForFlow(t.Context(), "127.0.0.1:443", &tls.ClientHelloInfo{ServerName: ""}, false)
	if err != nil {
		t.Fatal(err)
	}
	origin := http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if req.ProtoMajor != 3 {
			t.Errorf("not HTTP/3: %s", req.Proto)
		}
		_, _ = io.WriteString(w, "h3-ip:"+req.Host)
	})
	r := &multiplexRig{Engine: e, url: "https://127.0.0.1"}
	r.setupQUIC(t, ctx, origin, originCert, ca, quic.Version1, "probe")
	// Client trusts AxiomCapCa and connects to 127.0.0.1 without SNI.
	tr := r.client.Transport.(*http3.Transport)
	roots := x509.NewCertPool()
	roots.AddCert(ca.root)
	tr.TLSClientConfig = &tls.Config{
		MinVersion: tls.VersionTLS13,
		RootCAs:    roots,
		VerifyConnection: func(cs tls.ConnectionState) error {
			assertValidIPShadowExt(t, cs.PeerCertificates[0], macKey, 41, "127.0.0.1", originCert.Leaf.Raw)
			return nil
		},
	}

	if got := <-r.fetch(t.Context(), "/h3ip"); got != (result{200, "h3-ip:127.0.0.1"}) {
		t.Fatalf("unexpected HTTP/3 IP result: %+v", got)
	}
	x := waitFor(t, e, func(x Exchange) bool {
		return x.Protocol == "HTTPS/3" && x.Path == "/h3ip" && x.State == "已完成"
	})
	if x.Host != "127.0.0.1" || x.IP != "127.0.0.1" || x.Code != 200 {
		t.Fatalf("unexpected HTTP/3 IP exchange: %+v", x.Summary)
	}
}

func TestQUICClientCertRejectFailsFastWithCloseReason(t *testing.T) {
	e, ca := testAuthority(t, "probe")
	_, _, ctx := e.config()
	defer e.switchMode(Config{Mode: "off"})

	// Deliberately trust a different CA so the QUIC client rejects AxiomCap's
	// leaf certificate during handshake and sends CONNECTION_CLOSE (CRYPTO_ERROR).
	_, otherCA := testAuthority(t, "other")
	wrongRoots := x509.NewCertPool()
	wrongRoots.AddCert(otherCA.root)

	front := listenUDP(t)
	f := flow{App: "probe", IP: "127.0.0.1", Port: 443, Connection: uid(), Source: "Root 透明代理"}
	done := make(chan struct{})
	go func() {
		defer close(done)
		e.udp(ctx, f, &udpPeer{UDPConn: front}, ca)
	}()

	start := time.Now()
	dialCtx, cancel := context.WithTimeout(t.Context(), 4*time.Second)
	defer cancel()
	conn, err := dialQUIC(dialCtx, front.LocalAddr().String(), &tls.Config{
		MinVersion: tls.VersionTLS13,
		ServerName: "reject.test",
		RootCAs:    wrongRoots,
		NextProtos: []string{http3.NextProtoH3},
	}, &quic.Config{
		Versions:             []quic.Version{quic.Version1},
		HandshakeIdleTimeout: 3 * time.Second,
	})
	if err == nil {
		_ = conn.CloseWithError(0, "")
		t.Fatal("expected client certificate rejection, got nil error")
	}

	// Must record handshake failure promptly instead of blocking for the 12s Accept timeout.
	x := waitFor(t, e, func(x Exchange) bool {
		return x.Connection == f.Connection && x.Protocol == "QUIC" && x.State == "握手失败"
	})
	if elapsed := time.Since(start); elapsed > 4*time.Second {
		t.Fatalf("QUIC handshake failure took too long (%v), expected fast close detection", elapsed)
	}
	if x.TLSReason != "handshake" || x.Host != "reject.test" {
		t.Fatalf("unexpected QUIC failure exchange: %+v", x.Summary)
	}
	if strings.Contains(x.Note, "context deadline exceeded") {
		t.Fatalf("expected peer close reason instead of timeout, got Note=%q", x.Note)
	}
	if !strings.Contains(x.Note, "CRYPTO_ERROR") {
		t.Fatalf("expected CRYPTO_ERROR in QUIC failure Note, got %q", x.Note)
	}
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("inspectQUIC goroutine did not exit after client close")
	}
}

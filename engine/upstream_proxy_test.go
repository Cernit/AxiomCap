package main

import (
	"bufio"
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/binary"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func testMintSelfSignedTLSServer(t *testing.T, dnsName string) (net.Listener, *x509.Certificate, func()) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now()
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(now.UnixNano()),
		Subject:      pkix.Name{CommonName: dnsName},
		DNSNames:     []string{dnsName},
		NotBefore:    now.Add(-time.Hour),
		NotAfter:     now.Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		IsCA:         true,
		BasicConstraintsValid: true,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}
	tlsCert := tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key, Leaf: cert}
	ln, err := tls.Listen("tcp4", "127.0.0.1:0", &tls.Config{
		Certificates: []tls.Certificate{tlsCert},
		NextProtos:   []string{"http/1.1"},
	})
	if err != nil {
		t.Fatal(err)
	}
	srv := &http.Server{
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("X-Origin-Host", r.Host)
			_, _ = fmt.Fprintf(w, "origin:%s", r.URL.RequestURI())
		}),
	}
	go srv.Serve(ln)
	return ln, cert, func() {
		_ = srv.Close()
		_ = ln.Close()
	}
}

func testIssueEngineCA(t *testing.T, e *Engine) ([]byte, *x509.Certificate) {
	t.Helper()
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
	return der, caCert
}

type mockLocalProxy struct {
	ln           net.Listener
	port         int
	connectCalls atomic.Int32
	httpCalls    atomic.Int32
	socksCalls   atomic.Int32
	mu           sync.Mutex
	seenConnects []string
	seenAuth     []string
	seenURLs     []string
}

func startMockLocalProxy(t *testing.T, connectRoutes map[string]string) *mockLocalProxy {
	t.Helper()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	p := &mockLocalProxy{
		ln:   ln,
		port: ln.Addr().(*net.TCPAddr).Port,
	}
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go p.handleConn(c, connectRoutes)
		}
	}()
	return p
}

func (p *mockLocalProxy) handleConn(c net.Conn, connectRoutes map[string]string) {
	defer c.Close()
	br := bufio.NewReader(c)
	b, err := br.Peek(1)
	if err != nil {
		return
	}
	if b[0] == 0x05 {
		// Minimal SOCKS5 greeting echo to verify mixed-port fallback passthrough.
		p.socksCalls.Add(1)
		var hdr [3]byte
		if _, err := io.ReadFull(br, hdr[:]); err != nil {
			return
		}
		_, _ = c.Write([]byte{0x05, 0x00})
		_, _ = io.Copy(c, br)
		return
	}
	for {
		req, err := http.ReadRequest(br)
		if err != nil {
			return
		}
		if req.Method == http.MethodConnect {
			_ = req.Body.Close()
			target := req.Host
			p.connectCalls.Add(1)
			p.mu.Lock()
			p.seenConnects = append(p.seenConnects, target)
			p.seenAuth = append(p.seenAuth, req.Header.Get("Proxy-Authorization"))
			p.mu.Unlock()
			backend := connectRoutes[target]
			if backend == "" {
				_, _ = io.WriteString(c, "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n")
				return
			}
			up, err := net.DialTimeout("tcp4", backend, 2*time.Second)
			if err != nil {
				_, _ = io.WriteString(c, "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n")
				return
			}
			defer up.Close()
			if _, err := io.WriteString(c, "HTTP/1.1 200 Connection Established\r\n\r\n"); err != nil {
				return
			}
			done := make(chan struct{})
			go func() {
				defer close(done)
				_, _ = io.Copy(up, br)
				closeWrite(up)
			}()
			_, _ = io.Copy(c, up)
			closeWrite(c)
			<-done
			return
		}
		// Plaintext proxy-form HTTP request.
		p.httpCalls.Add(1)
		body, _ := io.ReadAll(req.Body)
		_ = req.Body.Close()
		p.mu.Lock()
		p.seenURLs = append(p.seenURLs, req.RequestURI)
		p.seenAuth = append(p.seenAuth, req.Header.Get("Proxy-Authorization"))
		p.mu.Unlock()
		respBody := fmt.Sprintf("proxied:%s:%s:%s", req.Method, req.RequestURI, string(body))
		resp := fmt.Sprintf("HTTP/1.1 200 OK\r\nContent-Length: %d\r\nConnection: keep-alive\r\n\r\n%s", len(respBody), respBody)
		if _, err := io.WriteString(c, resp); err != nil {
			return
		}
		if req.Close {
			return
		}
	}
}

func TestTProxyLocalHTTPProxyConnectHTTPSAndUnpinShadowReplay(t *testing.T) {
	originLn, originCert, closeOrigin := testMintSelfSignedTLSServer(t, "pinned.example.test")
	defer closeOrigin()

	proxy := startMockLocalProxy(t, map[string]string{
		"pinned.example.test:443": originLn.Addr().String(),
	})
	defer proxy.ln.Close()

	e := newEngine()
	der, caCert := testIssueEngineCA(t, e)
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(originCert)
	e.originalDst = func(*net.TCPConn) (net.IP, int, error) {
		return net.IPv4(127, 0, 0, 1), proxy.port, nil
	}

	macKey := bytes.Repeat([]byte{0x5A}, 32)
	const macGen uint64 = 42

	out, err := e.execute(command{
		Op:   "switch",
		Data: der,
		Config: Config{
			Mode:         "debug",
			Backend:      "tproxy",
			Target:       "dev.netlab",
			HTTPS:        true,
			UnpinMacKey:  macKey,
			UnpinMacGen:  macGen,
			LocalProxies: []string{fmt.Sprintf("127.0.0.1:%d", proxy.port)},
		},
	}, func(int, string, int, string, int) string { return "dev.netlab" })
	if err != nil {
		t.Fatal(err)
	}
	defer e.execute(command{Op: "switch", Config: Config{Mode: "off"}}, nil)

	port4 := out.(map[string]any)["Port4"].(int)
	rawConn, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", port4), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer rawConn.Close()
	_ = rawConn.SetDeadline(time.Now().Add(5 * time.Second))

	authVal := "Basic dGVzdDp0ZXN0"
	if _, err := fmt.Fprintf(rawConn, "CONNECT pinned.example.test:443 HTTP/1.1\r\nHost: pinned.example.test:443\r\nProxy-Authorization: %s\r\n\r\n", authVal); err != nil {
		t.Fatal(err)
	}
	br := bufio.NewReader(rawConn)
	connectResp, err := http.ReadResponse(br, &http.Request{Method: http.MethodConnect})
	if err != nil {
		t.Fatal(err)
	}
	_ = connectResp.Body.Close()
	if connectResp.StatusCode != 200 {
		t.Fatalf("CONNECT status = %d, want 200", connectResp.StatusCode)
	}

	roots := x509.NewCertPool()
	roots.AddCert(caCert)
	tlsConn := tls.Client(&prefixConn{Conn: rawConn, r: br}, &tls.Config{
		ServerName: "pinned.example.test",
		RootCAs:    roots,
	})
	if err := tlsConn.Handshake(); err != nil {
		t.Fatal(err)
	}

	// Verify AxiomShadowExt embeds the real upstream certificate fetched through the local HTTP proxy!
	leaf := tlsConn.ConnectionState().PeerCertificates[0]
	var shadowVal []byte
	for _, ext := range leaf.Extensions {
		if ext.Id.Equal(oidAxiomShadowExt) {
			shadowVal = ext.Value
			break
		}
	}
	if len(shadowVal) < axiomShadowHeaderSize+2 {
		t.Fatalf("missing or short AxiomShadowExt: len=%d", len(shadowVal))
	}
	if string(shadowVal[0:4]) != axiomShadowExtMagic || shadowVal[4] != axiomShadowExtVersion {
		t.Fatalf("unexpected shadow header: %x", shadowVal[:8])
	}
	flags := shadowVal[5]
	if flags&axiomShadowFlagHasChain == 0 {
		t.Fatalf("expected upstream cert chain embedded via proxy probe, flags=%#x", flags)
	}
	gotGen := binary.LittleEndian.Uint64(shadowVal[8:16])
	if gotGen != macGen {
		t.Fatalf("shadow macGen = %d, want %d", gotGen, macGen)
	}
	tail := shadowVal[axiomShadowHeaderSize:]
	expectedTag := computeAxiomShadowHMAC(macKey, leaf.RawSubjectPublicKeyInfo, "pinned.example.test", leaf.NotBefore.Unix(), leaf.NotAfter.Unix(), macGen, flags, tail)
	if !bytes.Equal(shadowVal[16:48], expectedTag[:]) {
		t.Fatal("shadow HMAC verification failed")
	}
	chainCount := tail[0]
	if chainCount != 1 {
		t.Fatalf("embedded upstream chain count = %d, want 1", chainCount)
	}
	certLen := int(binary.LittleEndian.Uint16(tail[2:4]))
	embeddedDER := tail[4 : 4+certLen]
	if !bytes.Equal(embeddedDER, originCert.Raw) {
		t.Fatal("embedded upstream DER does not match real origin certificate")
	}

	// Send HTTPS request through the MITM tunnel -> mock local proxy -> origin server.
	if _, err := fmt.Fprint(tlsConn, "GET /secret?x=1 HTTP/1.1\r\nHost: pinned.example.test\r\nConnection: close\r\n\r\n"); err != nil {
		t.Fatal(err)
	}
	resp, err := http.ReadResponse(bufio.NewReader(tlsConn), nil)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != 200 || string(body) != "origin:/secret?x=1" {
		t.Fatalf("unexpected response: %d %q", resp.StatusCode, string(body))
	}

	x := waitFor(t, e, func(x Exchange) bool {
		return x.Path == "/secret?x=1" && x.Code == 200 && x.State == "已完成"
	})
	if x.Host != "pinned.example.test" || x.Port != 443 || x.App != "dev.netlab" || x.Source != "Root 透明代理 · HTTPS 抓包" {
		t.Fatalf("unexpected exchange: %+v", x)
	}
	// Unified preconnect should reuse a single proxy CONNECT for both shadow cert capture and HTTPS forwarding.
	if got := proxy.connectCalls.Load(); got != 1 {
		t.Fatalf("proxy CONNECT count = %d, want 1 (unified preconnect)", got)
	}
	proxy.mu.Lock()
	defer proxy.mu.Unlock()
	for i, auth := range proxy.seenAuth {
		if auth != authVal {
			t.Fatalf("CONNECT #%d Proxy-Authorization = %q, want %q", i, auth, authVal)
		}
	}
}

func TestTProxyLocalHTTPProxyPlaintextHTTPAndMultiHostKeepAlive(t *testing.T) {
	proxy := startMockLocalProxy(t, nil)
	defer proxy.ln.Close()

	e := newEngine()
	e.originalDst = func(*net.TCPConn) (net.IP, int, error) {
		return net.IPv4(127, 0, 0, 1), proxy.port, nil
	}
	out, err := e.execute(command{
		Op: "switch",
		Config: Config{
			Mode:         "debug",
			Backend:      "tproxy",
			LocalProxies: []string{fmt.Sprintf("127.0.0.1:%d", proxy.port)},
		},
	}, func(int, string, int, string, int) string { return "dev.netlab" })
	if err != nil {
		t.Fatal(err)
	}
	defer e.execute(command{Op: "switch", Config: Config{Mode: "off"}}, nil)

	port4 := out.(map[string]any)["Port4"].(int)
	c, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", port4), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(4 * time.Second))
	br := bufio.NewReader(c)

	// Two different hosts over the same persistent connection to the local HTTP proxy.
	if _, err := fmt.Fprint(c,
		"GET http://a.example.test/one?k=1 HTTP/1.1\r\nHost: a.example.test\r\nProxy-Authorization: Basic YWJj\r\nProxy-Connection: keep-alive\r\n\r\n"); err != nil {
		t.Fatal(err)
	}
	r1, err := http.ReadResponse(br, nil)
	if err != nil {
		t.Fatal(err)
	}
	b1, _ := io.ReadAll(r1.Body)
	r1.Body.Close()
	if r1.StatusCode != 200 || string(b1) != "proxied:GET:http://a.example.test/one?k=1:" {
		t.Fatalf("r1 = %d %q", r1.StatusCode, string(b1))
	}

	if _, err := fmt.Fprint(c,
		"POST http://b.example.test:8080/two HTTP/1.1\r\nHost: b.example.test:8080\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello"); err != nil {
		t.Fatal(err)
	}
	r2, err := http.ReadResponse(br, nil)
	if err != nil {
		t.Fatal(err)
	}
	b2, _ := io.ReadAll(r2.Body)
	r2.Body.Close()
	if r2.StatusCode != 200 || string(b2) != "proxied:POST:http://b.example.test:8080/two:hello" {
		t.Fatalf("r2 = %d %q", r2.StatusCode, string(b2))
	}

	x1 := waitFor(t, e, func(x Exchange) bool { return x.Host == "a.example.test" && x.State == "已完成" })
	if x1.Port != 80 || x1.Path != "/one?k=1" || !x1.CanReplay || x1.Request.URL != "http://a.example.test/one?k=1" {
		t.Fatalf("unexpected x1: %+v req=%+v", x1.Summary, x1.Request)
	}
	x2 := waitFor(t, e, func(x Exchange) bool { return x.Host == "b.example.test" && x.State == "已完成" })
	if x2.Port != 8080 || x2.Path != "/two" || x2.Method != "POST" || x2.Request.URL != "http://b.example.test:8080/two" {
		t.Fatalf("unexpected x2: %+v req=%+v", x2.Summary, x2.Request)
	}
	proxy.mu.Lock()
	defer proxy.mu.Unlock()
	if len(proxy.seenAuth) < 1 || proxy.seenAuth[0] != "Basic YWJj" {
		t.Fatalf("expected Proxy-Authorization forwarded on first HTTP proxy request, got %+v", proxy.seenAuth)
	}
}

func TestTProxyLocalHTTPProxyConnectTLSPassthroughAndNoSNI(t *testing.T) {
	originLn, originCert, closeOrigin := testMintSelfSignedTLSServer(t, "pass.example.test")
	defer closeOrigin()

	proxy := startMockLocalProxy(t, map[string]string{
		"pass.example.test:443": originLn.Addr().String(),
		"nosni.example.test:443": originLn.Addr().String(),
	})
	defer proxy.ln.Close()

	e := newEngine()
	der, _ := testIssueEngineCA(t, e)
	e.originalDst = func(*net.TCPConn) (net.IP, int, error) {
		return net.IPv4(127, 0, 0, 1), proxy.port, nil
	}
	out, err := e.execute(command{
		Op:   "switch",
		Data: der,
		Config: Config{
			Mode:         "debug",
			Backend:      "tproxy",
			HTTPS:        true,
			TLS:          httpsPolicy{Exclude: []string{"pass.example.test"}},
			LocalProxies: []string{fmt.Sprintf("127.0.0.1:%d", proxy.port)},
		},
	}, func(int, string, int, string, int) string { return "dev.netlab" })
	if err != nil {
		t.Fatal(err)
	}
	defer e.execute(command{Op: "switch", Config: Config{Mode: "off"}}, nil)
	port4 := out.(map[string]any)["Port4"].(int)

	for _, tc := range []struct {
		target string
		sni    string
		reason string
	}{
		{"pass.example.test:443", "pass.example.test", "excluded"},
		{"nosni.example.test:443", "", "sni"},
	} {
		raw, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", port4), 2*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		_ = raw.SetDeadline(time.Now().Add(4 * time.Second))
		if _, err := fmt.Fprintf(raw, "CONNECT %s HTTP/1.1\r\nHost: %s\r\n\r\n", tc.target, tc.target); err != nil {
			t.Fatal(err)
		}
		br := bufio.NewReader(raw)
		resp, err := http.ReadResponse(br, &http.Request{Method: http.MethodConnect})
		if err != nil || resp.StatusCode != 200 {
			t.Fatalf("%s CONNECT failed: resp=%v err=%v", tc.target, resp, err)
		}
		_ = resp.Body.Close()

		roots := x509.NewCertPool()
		roots.AddCert(originCert)
		tlsCfg := &tls.Config{ServerName: tc.sni, RootCAs: roots}
		if tc.sni == "" {
			tlsCfg.InsecureSkipVerify = true
		}
		tcConn := tls.Client(&prefixConn{Conn: raw, r: br}, tlsCfg)
		if err := tcConn.Handshake(); err != nil {
			t.Fatalf("%s passthrough TLS handshake failed: %v", tc.target, err)
		}
		if !bytes.Equal(tcConn.ConnectionState().PeerCertificates[0].Raw, originCert.Raw) {
			t.Fatalf("%s expected untouched origin certificate", tc.target)
		}
		if _, err := fmt.Fprint(tcConn, "GET /ok HTTP/1.1\r\nHost: pass.example.test\r\nConnection: close\r\n\r\n"); err != nil {
			t.Fatal(err)
		}
		hr, err := http.ReadResponse(bufio.NewReader(tcConn), nil)
		if err != nil || hr.StatusCode != 200 {
			t.Fatalf("%s HTTP response failed: resp=%v err=%v", tc.target, hr, err)
		}
		_, _ = io.ReadAll(hr.Body)
		hr.Body.Close()
		tcConn.Close()

		wantHost := strings.Split(tc.target, ":")[0]
		x := waitFor(t, e, func(x Exchange) bool {
			return x.Host == wantHost && x.State == "连接结束"
		})
		if x.TLSReason != tc.reason {
			t.Fatalf("%s TLSReason = %q, want %q", tc.target, x.TLSReason, tc.reason)
		}
	}
}

func TestTProxyLocalProxyMixedPortNonHTTPFallback(t *testing.T) {
	proxy := startMockLocalProxy(t, nil)
	defer proxy.ln.Close()

	e := newEngine()
	e.originalDst = func(*net.TCPConn) (net.IP, int, error) {
		return net.IPv4(127, 0, 0, 1), proxy.port, nil
	}
	out, err := e.execute(command{
		Op: "switch",
		Config: Config{
			Mode:         "debug",
			Backend:      "tproxy",
			LocalProxies: []string{fmt.Sprintf("127.0.0.1:%d", proxy.port)},
		},
	}, func(int, string, int, string, int) string { return "dev.netlab" })
	if err != nil {
		t.Fatal(err)
	}
	defer e.execute(command{Op: "switch", Config: Config{Mode: "off"}}, nil)
	port4 := out.(map[string]any)["Port4"].(int)

	c, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", port4), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(3 * time.Second))
	// SOCKS5 client greeting sent to mixed-port must relay untouched.
	if _, err := c.Write([]byte{0x05, 0x01, 0x00, 'o', 'k'}); err != nil {
		t.Fatal(err)
	}
	_ = c.(*net.TCPConn).CloseWrite()
	got, err := io.ReadAll(c)
	if err != nil || !bytes.Equal(got, []byte{0x05, 0x00, 'o', 'k'}) {
		t.Fatalf("SOCKS5 fallback got %x err=%v", got, err)
	}
	if proxy.socksCalls.Load() != 1 {
		t.Fatalf("expected mock proxy SOCKS5 handler to receive 1 call, got %d", proxy.socksCalls.Load())
	}
}

func TestTProxyLocalProxyDynamicUpdateAndBlockRule(t *testing.T) {
	proxy := startMockLocalProxy(t, nil)
	defer proxy.ln.Close()

	e := newEngine()
	e.originalDst = func(*net.TCPConn) (net.IP, int, error) {
		return net.IPv4(127, 0, 0, 1), proxy.port, nil
	}
	out, err := e.execute(command{
		Op: "switch",
		Config: Config{
			Mode:    "debug",
			Backend: "tproxy",
			Rules:   []Rule{{ID: "g1", Name: "block-ads", Action: "block", Host: "ads.example.test", Enabled: true}},
		},
	}, func(int, string, int, string, int) string { return "dev.netlab" })
	if err != nil {
		t.Fatal(err)
	}
	defer e.execute(command{Op: "switch", Config: Config{Mode: "off"}}, nil)

	// Invalid non-loopback proxy must be rejected.
	if _, err := e.execute(command{
		Op:     "localProxies",
		Config: Config{LocalProxies: []string{"192.168.1.5:7890"}},
	}, nil); err == nil {
		t.Fatal("expected error for non-loopback localProxy")
	}

	// Register local proxy dynamically mid-session.
	if _, err := e.execute(command{
		Op:     "localProxies",
		Config: Config{LocalProxies: []string{fmt.Sprintf("127.0.0.1:%d", proxy.port)}},
	}, nil); err != nil {
		t.Fatal(err)
	}
	if !e.isLocalProxy(net.IPv4(127, 0, 0, 1), proxy.port) {
		t.Fatal("expected dynamically registered local proxy to be active")
	}

	port4 := out.(map[string]any)["Port4"].(int)
	raw, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", port4), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer raw.Close()
	_ = raw.SetDeadline(time.Now().Add(3 * time.Second))
	if _, err := fmt.Fprint(raw, "CONNECT ads.example.test:443 HTTP/1.1\r\nHost: ads.example.test:443\r\n\r\n"); err != nil {
		t.Fatal(err)
	}
	br := bufio.NewReader(raw)
	resp, err := http.ReadResponse(br, &http.Request{Method: http.MethodConnect})
	if err != nil || resp.StatusCode != 200 {
		t.Fatalf("CONNECT failed: resp=%v err=%v", resp, err)
	}
	_ = resp.Body.Close()

	if err := tls.Client(&prefixConn{Conn: raw, r: br}, &tls.Config{ServerName: "ads.example.test", InsecureSkipVerify: true}).Handshake(); err == nil {
		t.Fatal("expected block rule to terminate TLS handshake over local proxy CONNECT")
	}

	x := waitFor(t, e, func(x Exchange) bool {
		return x.Host == "ads.example.test" && x.RuleID == "g1"
	})
	if x.State != "已阻断" {
		t.Fatalf("blocked exchange state = %q, want 已阻断", x.State)
	}

	// Clear local proxies dynamically and confirm removal.
	if _, err := e.execute(command{Op: "localProxies", Config: Config{}}, nil); err != nil {
		t.Fatal(err)
	}
	if e.isLocalProxy(net.IPv4(127, 0, 0, 1), proxy.port) {
		t.Fatal("expected local proxy to be cleared")
	}
}

func TestTProxyLocalHTTPProxyConnectIPNoSNIDecrypts(t *testing.T) {
	originAddr, originCert, _, closeOrigin := startSelfSignedIPHTTPServer(
		t, "tcp4", "127.0.0.1:0", []net.IP{net.IPv4(127, 0, 0, 1)}, nil,
		http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			_, _ = io.WriteString(w, "connect-ip-ok:"+r.URL.Path)
		}),
	)
	defer closeOrigin()

	proxy := startMockLocalProxy(t, map[string]string{
		originAddr: originAddr,
	})
	defer proxy.ln.Close()

	e := newEngine()
	der, caCert := testIssueEngineCA(t, e)
	e.originalDst = func(*net.TCPConn) (net.IP, int, error) {
		return net.IPv4(127, 0, 0, 1), proxy.port, nil
	}
	macKey := bytes.Repeat([]byte{0x44}, 32)
	out, err := e.execute(command{
		Op:   "switch",
		Data: der,
		Config: Config{
			Mode:         "debug",
			Backend:      "tproxy",
			HTTPS:        true,
			UnpinMacKey:  macKey,
			UnpinMacGen:  31,
			LocalProxies: []string{fmt.Sprintf("127.0.0.1:%d", proxy.port)},
		},
	}, func(int, string, int, string, int) string { return "dev.netlab" })
	if err != nil {
		t.Fatal(err)
	}
	defer e.execute(command{Op: "switch", Config: Config{Mode: "off"}}, nil)

	port4 := out.(map[string]any)["Port4"].(int)
	raw, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", port4), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer raw.Close()
	_ = raw.SetDeadline(time.Now().Add(5 * time.Second))
	if _, err := fmt.Fprintf(raw, "CONNECT %s HTTP/1.1\r\nHost: %s\r\n\r\n", originAddr, originAddr); err != nil {
		t.Fatal(err)
	}
	br := bufio.NewReader(raw)
	resp, err := http.ReadResponse(br, &http.Request{Method: http.MethodConnect})
	if err != nil || resp.StatusCode != 200 {
		t.Fatalf("CONNECT failed: resp=%v err=%v", resp, err)
	}
	_ = resp.Body.Close()

	roots := x509.NewCertPool()
	roots.AddCert(caCert)
	tc := tls.Client(&prefixConn{Conn: raw, r: br}, &tls.Config{
		ServerName: "127.0.0.1",
		RootCAs:    roots,
		NextProtos: []string{"http/1.1"},
	})
	if err := tc.Handshake(); err != nil {
		t.Fatalf("CONNECT IP TLS handshake failed: %v", err)
	}
	assertValidIPShadowExt(t, tc.ConnectionState().PeerCertificates[0], macKey, 31, "127.0.0.1", originCert.Raw)

	if _, err := fmt.Fprintf(tc, "GET /ip-proxy HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n\r\n", originAddr); err != nil {
		t.Fatal(err)
	}
	hr, err := http.ReadResponse(bufio.NewReader(tc), nil)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(hr.Body)
	hr.Body.Close()
	if hr.StatusCode != 200 || string(body) != "connect-ip-ok:/ip-proxy" {
		t.Fatalf("resp=%d body=%q", hr.StatusCode, string(body))
	}
	x := waitFor(t, e, func(x Exchange) bool {
		return x.Protocol == "HTTPS/1.1" && x.Path == "/ip-proxy" && x.State == "已完成"
	})
	if x.Host != "127.0.0.1" || x.IP != "127.0.0.1" || x.Code != 200 {
		t.Fatalf("unexpected CONNECT IP exchange: %+v", x.Summary)
	}
}

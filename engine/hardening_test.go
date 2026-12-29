package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	utls "github.com/refraction-networking/utls"
	"golang.org/x/net/http2"
)

type acceptCountingListener struct {
	net.Listener
	accepts atomic.Int32
}

func (l *acceptCountingListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err == nil {
		l.accepts.Add(1)
	}
	return c, err
}

func newHardeningEngineWithCA(t *testing.T, cfg Config) (*Engine, *axiomCapCA, *x509.CertPool) {
	t.Helper()
	e := newEngine()
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	e.signDigest = func(_, digest []byte) ([]byte, error) {
		return ecdsa.SignASN1(rand.Reader, caKey, digest)
	}
	pub, err := x509.MarshalPKIXPublicKey(caKey.Public())
	if err != nil {
		t.Fatal(err)
	}
	caDER, err := e.issueCA(pub)
	if err != nil {
		t.Fatal(err)
	}
	ca, err := e.captureCA(cfg, caDER)
	if err != nil {
		t.Fatal(err)
	}
	ctx := e.switchMode(cfg)
	e.setCA(ctx, ca)
	t.Cleanup(func() { e.switchMode(Config{Mode: "off"}) })

	roots := x509.NewCertPool()
	roots.AddCert(ca.root)
	return e, ca, roots
}

func startHardeningMITMFront(t *testing.T, e *Engine, ca *axiomCapCA, originPort int, app string) string {
	t.Helper()
	front, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = front.Close() })
	_, _, ctx := e.config()
	go func() {
		for {
			c, err := front.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				f := flow{
					App:        app,
					IP:         "127.0.0.1",
					Port:       originPort,
					Connection: uid(),
					Source:     "本地 VPN",
				}
				e.tcp(ctx, f, conn, ca)
			}(c)
		}
	}()
	return front.Addr().String()
}

func extractShadowEmbeddedLeaf(t *testing.T, leaf *x509.Certificate) []byte {
	t.Helper()
	for _, ext := range leaf.Extensions {
		if ext.Id.Equal(oidAxiomShadowExt) {
			if len(ext.Value) < axiomShadowHeaderSize+4 {
				t.Fatalf("short AxiomShadowExt: %d", len(ext.Value))
			}
			tail := ext.Value[axiomShadowHeaderSize:]
			if tail[0] < 1 {
				t.Fatalf("expected embedded upstream cert, count=%d", tail[0])
			}
			clen := int(binary.LittleEndian.Uint16(tail[2:4]))
			return tail[4 : 4+clen]
		}
	}
	t.Fatal("missing AxiomShadowExt")
	return nil
}

// D3: Single-connection HTTP/1.1 keep-alive + downstream ALPN narrowing against H1-only upstream.
func TestHardeningSingleConnectionH1AndALPNNarrowing(t *testing.T) {
	upCerts, serverCert := makeTestUpstreamChain(t, "h1only.example.test")

	rawLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	countingLn := &acceptCountingListener{Listener: rawLn}
	originTLS := tls.NewListener(countingLn, &tls.Config{
		Certificates: []tls.Certificate{serverCert},
		NextProtos:   []string{"http/1.1"}, // Strictly HTTP/1.1 only
		MinVersion:   tls.VersionTLS12,
	})
	var reqCount atomic.Int32
	srv := &http.Server{
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			n := reqCount.Add(1)
			_, _ = fmt.Fprintf(w, "h1-%d:%s", n, r.URL.Path)
		}),
	}
	go func() { _ = srv.Serve(originTLS) }()
	t.Cleanup(func() { _ = srv.Close() })

	macKey := bytes.Repeat([]byte{0x21}, 32)
	e, ca, caRoots := newHardeningEngineWithCA(t, Config{
		Mode:        "debug",
		Backend:     "vpn",
		HTTPS:       true,
		UnpinMacKey: macKey,
		UnpinMacGen: 10,
	})
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(upCerts[1])

	frontAddr := startHardeningMITMFront(t, e, ca, rawLn.Addr().(*net.TCPAddr).Port, "com.test.h1")

	// Client offers ["h2", "http/1.1"], upstream only supports "http/1.1".
	rawConn, err := net.DialTimeout("tcp4", frontAddr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer rawConn.Close()
	_ = rawConn.SetDeadline(time.Now().Add(8 * time.Second))

	tlsConn := tls.Client(rawConn, &tls.Config{
		ServerName: "h1only.example.test",
		RootCAs:    caRoots,
		NextProtos: []string{"h2", "http/1.1"},
	})
	if err := tlsConn.Handshake(); err != nil {
		t.Fatalf("downstream TLS handshake failed: %v", err)
	}
	cs := tlsConn.ConnectionState()
	if cs.NegotiatedProtocol != "http/1.1" {
		t.Fatalf("downstream ALPN = %q, want http/1.1 (narrowed to match upstream)", cs.NegotiatedProtocol)
	}
	if !bytes.Equal(extractShadowEmbeddedLeaf(t, cs.PeerCertificates[0]), upCerts[0].Raw) {
		t.Fatal("embedded upstream leaf mismatch")
	}

	br := bufio.NewReader(tlsConn)
	for i, path := range []string{"/first", "/second"} {
		if _, err := fmt.Fprintf(tlsConn, "GET %s HTTP/1.1\r\nHost: h1only.example.test\r\nConnection: keep-alive\r\n\r\n", path); err != nil {
			t.Fatal(err)
		}
		resp, err := http.ReadResponse(br, nil)
		if err != nil {
			t.Fatalf("req #%d failed: %v", i+1, err)
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		want := fmt.Sprintf("h1-%d:%s", i+1, path)
		if resp.StatusCode != 200 || string(body) != want {
			t.Fatalf("req #%d got %d %q, want 200 %q", i+1, resp.StatusCode, string(body), want)
		}
	}

	if got := countingLn.accepts.Load(); got != 1 {
		t.Fatalf("origin TCP accepts = %d, want 1 (zero extra probe connections)", got)
	}
	snap := e.metrics.snapshot()
	if snap.PreconnectHit != 1 || snap.PreconnectMiss != 0 {
		t.Fatalf("unexpected preconnect metrics: %+v", snap)
	}
}

// D3 + D8: Single-connection HTTP/2 multiplexing over uTLS-mirrored preconnect (*utls.UConn).
func TestHardeningSingleConnectionH2WithUTLSMirror(t *testing.T) {
	upCerts, serverCert := makeTestUpstreamChain(t, "h2mirror.example.test")

	rawLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	countingLn := &acceptCountingListener{Listener: rawLn}
	protos := new(http.Protocols)
	protos.SetHTTP1(true)
	protos.SetHTTP2(true)
	srv := &http.Server{
		Protocols: protos,
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.ProtoMajor != 2 {
				t.Errorf("origin expected HTTP/2, got %s", r.Proto)
			}
			_, _ = fmt.Fprintf(w, "h2-ok:%s", r.URL.Path)
		}),
	}
	originTLS := tls.NewListener(countingLn, &tls.Config{
		Certificates: []tls.Certificate{serverCert},
		NextProtos:   []string{"h2", "http/1.1"},
		MinVersion:   tls.VersionTLS12,
	})
	go func() { _ = srv.Serve(originTLS) }()
	t.Cleanup(func() { _ = srv.Close() })

	macKey := bytes.Repeat([]byte{0x22}, 32)
	e, ca, caRoots := newHardeningEngineWithCA(t, Config{
		Mode:        "debug",
		Backend:     "vpn",
		HTTPS:       true,
		UnpinMacKey: macKey,
		UnpinMacGen: 11,
	})
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(upCerts[1])

	frontAddr := startHardeningMITMFront(t, e, ca, rawLn.Addr().(*net.TCPAddr).Port, "com.test.h2")

	var negotiatedALPN atomic.Value
	clientTr := &http2.Transport{
		DialTLSContext: func(ctx context.Context, network, addr string, _ *tls.Config) (net.Conn, error) {
			c, err := (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, "tcp4", frontAddr)
			if err != nil {
				return nil, err
			}
			tc := tls.Client(c, &tls.Config{
				ServerName: "h2mirror.example.test",
				RootCAs:    caRoots,
				NextProtos: []string{"h2", "http/1.1"},
			})
			if err := tc.HandshakeContext(ctx); err != nil {
				c.Close()
				return nil, err
			}
			negotiatedALPN.Store(tc.ConnectionState().NegotiatedProtocol)
			return tc, nil
		},
	}
	defer clientTr.CloseIdleConnections()
	client := &http.Client{Transport: clientTr, Timeout: 8 * time.Second}

	// Send 6 concurrent HTTP/2 streams on one downstream TLS connection.
	var wg sync.WaitGroup
	errCh := make(chan error, 6)
	for i := range 6 {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			path := fmt.Sprintf("/stream/%d", idx)
			resp, err := client.Get("https://h2mirror.example.test" + path)
			if err != nil {
				errCh <- err
				return
			}
			body, _ := io.ReadAll(resp.Body)
			resp.Body.Close()
			want := "h2-ok:" + path
			if resp.StatusCode != 200 || string(body) != want {
				errCh <- fmt.Errorf("stream %d got %d %q, want 200 %q", idx, resp.StatusCode, string(body), want)
			}
		}(i)
	}
	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Fatal(err)
	}

	if got := negotiatedALPN.Load(); got != "h2" {
		t.Fatalf("downstream ALPN = %v, want h2", got)
	}
	if got := countingLn.accepts.Load(); got != 1 {
		t.Fatalf("origin TCP accepts = %d, want 1 across 6 concurrent H2 streams", got)
	}
	snap := e.metrics.snapshot()
	if snap.PreconnectHit != 1 || snap.PreconnectMiss != 0 {
		t.Fatalf("unexpected preconnect metrics: %+v", snap)
	}
	if snap.HelloMirrorOK < 1 {
		t.Fatalf("expected uTLS HelloMirrorOK >= 1, got %+v", snap)
	}
}

// D3 + §6.4: Zero upstream connections for domain block, path block, and local responder plugin.
func TestHardeningZeroUpstreamConnectForBlockAndLocalResponder(t *testing.T) {
	upCerts, serverCert := makeTestUpstreamChain(t, "local.example.test")

	rawLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	countingLn := &acceptCountingListener{Listener: rawLn}
	originTLS := tls.NewListener(countingLn, &tls.Config{
		Certificates: []tls.Certificate{serverCert},
		NextProtos:   []string{"http/1.1"},
	})
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "origin-should-not-be-called")
	})}
	go func() { _ = srv.Serve(originTLS) }()
	t.Cleanup(func() { _ = srv.Close() })

	macKey := bytes.Repeat([]byte{0x23}, 32)
	e, ca, caRoots := newHardeningEngineWithCA(t, Config{
		Mode:        "debug",
		Backend:     "vpn",
		HTTPS:       true,
		UnpinMacKey: macKey,
		UnpinMacGen: 12,
		Rules: []Rule{
			{ID: "r1", Action: "block", Host: "blocked.example.test", Enabled: true},
			{ID: "r2", Action: "block", Host: "pathblock.example.test", Path: "/secret", Enabled: true},
		},
	})
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(upCerts[1])

	// Install & enable local-mock responder for mock.example.test/items.
	cmd := installTestPlugin(t, e, bundled(t, "local-mock"))
	cmd.Plugin.Scope = pluginScope{Host: "mock.example.test", Path: "/items", Method: "GET"}
	cmd.Action = "settings"
	cmd.Plugin.Values = map[string]any{"mode": "固定响应", "status": "201", "body": "mocked-offline"}
	pluginCall(t, e, cmd)
	cmd.Action = "enable"
	pluginCall(t, e, cmd)

	frontAddr := startHardeningMITMFront(t, e, ca, rawLn.Addr().(*net.TCPAddr).Port, "com.test.zero")

	makeClient := func(sni string) *http.Client {
		return &http.Client{
			Timeout: 4 * time.Second,
			Transport: &http.Transport{
				DialTLSContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
					c, err := (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, "tcp4", frontAddr)
					if err != nil {
						return nil, err
					}
					tc := tls.Client(c, &tls.Config{ServerName: sni, RootCAs: caRoots, NextProtos: []string{"http/1.1"}})
					if err := tc.HandshakeContext(ctx); err != nil {
						c.Close()
						return nil, err
					}
					return tc, nil
				},
			},
		}
	}

	// 1. Domain-level block: fails before TLS MITM, zero upstream connects.
	if resp, err := makeClient("blocked.example.test").Get("https://blocked.example.test/"); err == nil {
		resp.Body.Close()
		t.Fatal("expected domain-blocked TLS connection to fail")
	}

	// 2. Path-level block: MITM completes with chainless shadow leaf, returns 403, zero upstream connects.
	resp2, err := makeClient("pathblock.example.test").Get("https://pathblock.example.test/secret")
	if err != nil {
		t.Fatalf("path-blocked request failed: %v", err)
	}
	resp2.Body.Close()
	if resp2.StatusCode != 403 {
		t.Fatalf("path-blocked status = %d, want 403", resp2.StatusCode)
	}

	// 3. Local responder mock: returns mocked 201 body, zero upstream connects.
	resp3, err := makeClient("mock.example.test").Get("https://mock.example.test/items")
	if err != nil {
		t.Fatalf("local responder request failed: %v", err)
	}
	body3, _ := io.ReadAll(resp3.Body)
	resp3.Body.Close()
	if resp3.StatusCode != 201 || string(body3) != "mocked-offline" {
		t.Fatalf("local responder got %d %q, want 201 mocked-offline", resp3.StatusCode, string(body3))
	}

	if got := countingLn.accepts.Load(); got != 0 {
		t.Fatalf("origin TCP accepts = %d, want 0 for block/local-responder flows", got)
	}
}

// D4: Upstream certificate rotation consistency + bundleHash leaf cache reuse.
func TestHardeningUpstreamCertRotationConsistency(t *testing.T) {
	upA, certA := makeTestUpstreamChain(t, "rotate.example.test")
	upB, certB := makeTestUpstreamChain(t, "rotate.example.test")

	rawLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	countingLn := &acceptCountingListener{Listener: rawLn}
	var connIdx atomic.Int32
	originTLS := tls.NewListener(countingLn, &tls.Config{
		NextProtos: []string{"http/1.1"},
		MinVersion: tls.VersionTLS12,
		GetCertificate: func(*tls.ClientHelloInfo) (*tls.Certificate, error) {
			n := connIdx.Add(1)
			if n%2 == 1 {
				return &certA, nil
			}
			return &certB, nil
		},
	})
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "ok")
	})}
	go func() { _ = srv.Serve(originTLS) }()
	t.Cleanup(func() { _ = srv.Close() })

	macKey := bytes.Repeat([]byte{0x24}, 32)
	e, ca, caRoots := newHardeningEngineWithCA(t, Config{
		Mode:        "debug",
		Backend:     "vpn",
		HTTPS:       true,
		UnpinMacKey: macKey,
		UnpinMacGen: 13,
	})
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(upA[1])
	e.originRoots.AddCert(upB[1])

	frontAddr := startHardeningMITMFront(t, e, ca, rawLn.Addr().(*net.TCPAddr).Port, "com.test.rotate")

	dialAndGetEmbedded := func() []byte {
		c, err := net.DialTimeout("tcp4", frontAddr, 3*time.Second)
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		_ = c.SetDeadline(time.Now().Add(5 * time.Second))
		tc := tls.Client(c, &tls.Config{
			ServerName: "rotate.example.test",
			RootCAs:    caRoots,
			NextProtos: []string{"http/1.1"},
		})
		if err := tc.Handshake(); err != nil {
			t.Fatal(err)
		}
		embedded := extractShadowEmbeddedLeaf(t, tc.ConnectionState().PeerCertificates[0])
		_, _ = fmt.Fprint(tc, "GET / HTTP/1.1\r\nHost: rotate.example.test\r\nConnection: close\r\n\r\n")
		resp, err := http.ReadResponse(bufio.NewReader(tc), nil)
		if err != nil {
			t.Fatal(err)
		}
		_, _ = io.Copy(io.Discard, resp.Body)
		resp.Body.Close()
		return embedded
	}

	// Conn #1 -> Cert A (sign #1)
	if !bytes.Equal(dialAndGetEmbedded(), upA[0].Raw) {
		t.Fatal("conn #1 did not embed Cert A")
	}
	// Conn #2 -> Cert B (sign #2)
	if !bytes.Equal(dialAndGetEmbedded(), upB[0].Raw) {
		t.Fatal("conn #2 did not embed Cert B after upstream rotation")
	}
	// Conn #3 -> Cert A again (reuses cached leaf for bundleHash(A) -> still only 2 Keystore signs!)
	if !bytes.Equal(dialAndGetEmbedded(), upA[0].Raw) {
		t.Fatal("conn #3 did not embed Cert A")
	}

	if got := countingLn.accepts.Load(); got != 3 {
		t.Fatalf("origin accepts = %d, want 3", got)
	}
	if signs := e.metrics.snapshot().LeafKeystoreSignCount; signs != 2 {
		t.Fatalf("leafKeystoreSignCount = %d, want 2 (cached by bundleHash across A->B->A)", signs)
	}
}

// D5: 30 concurrent connections reuse cached MITM leaf (zero Keystore sign amplification)
// while opening exactly 1 upstream connection per downstream connection (zero probe connections).
func TestHardeningConcurrent30ConnectionsKeystoreReuse(t *testing.T) {
	upCerts, serverCert := makeTestUpstreamChain(t, "burst.example.test")

	rawLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	countingLn := &acceptCountingListener{Listener: rawLn}
	originTLS := tls.NewListener(countingLn, &tls.Config{
		Certificates: []tls.Certificate{serverCert},
		NextProtos:   []string{"http/1.1"},
		MinVersion:   tls.VersionTLS12,
	})
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "burst-ok")
	})}
	go func() { _ = srv.Serve(originTLS) }()
	t.Cleanup(func() { _ = srv.Close() })

	macKey := bytes.Repeat([]byte{0x25}, 32)
	e, ca, caRoots := newHardeningEngineWithCA(t, Config{
		Mode:        "debug",
		Backend:     "vpn",
		HTTPS:       true,
		UnpinMacKey: macKey,
		UnpinMacGen: 14,
	})
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(upCerts[1])

	frontAddr := startHardeningMITMFront(t, e, ca, rawLn.Addr().(*net.TCPAddr).Port, "com.test.burst")

	doOne := func() error {
		c, err := net.DialTimeout("tcp4", frontAddr, 4*time.Second)
		if err != nil {
			return err
		}
		defer c.Close()
		_ = c.SetDeadline(time.Now().Add(8 * time.Second))
		tc := tls.Client(c, &tls.Config{
			ServerName: "burst.example.test",
			RootCAs:    caRoots,
			NextProtos: []string{"http/1.1"},
		})
		if err := tc.Handshake(); err != nil {
			return err
		}
		if _, err := fmt.Fprint(tc, "GET /burst HTTP/1.1\r\nHost: burst.example.test\r\nConnection: close\r\n\r\n"); err != nil {
			return err
		}
		resp, err := http.ReadResponse(bufio.NewReader(tc), nil)
		if err != nil {
			return err
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if resp.StatusCode != 200 || string(body) != "burst-ok" {
			return fmt.Errorf("got %d %q", resp.StatusCode, string(body))
		}
		return nil
	}

	// Wrap signer with a small delay so all 30 cold-start connections genuinely collide
	// on the empty cache and exercise per-cacheKey singleflight (zero TEE amplification).
	origSign := ca.signer.sign
	ca.signer.sign = func(keyHash, digest []byte) ([]byte, error) {
		time.Sleep(15 * time.Millisecond)
		return origSign(keyHash, digest)
	}

	// Cold cache: fire 30 concurrent connections immediately WITHOUT pre-warming!
	const N = 30
	var wg sync.WaitGroup
	start := make(chan struct{})
	errCh := make(chan error, N)
	for range N {
		wg.Add(1)
		go func() {
			defer wg.Done()
			<-start
			if err := doOne(); err != nil {
				errCh <- err
			}
		}()
	}
	close(start)
	wg.Wait()
	close(errCh)
	for err := range errCh {
		t.Fatal(err)
	}

	if got := countingLn.accepts.Load(); got != N {
		t.Fatalf("origin accepts = %d, want %d (1:1 without probe overhead)", got, N)
	}
	if signs := e.metrics.snapshot().LeafKeystoreSignCount; signs != 1 {
		t.Fatalf("leafKeystoreSignCount = %d, want 1 across %d cold-start concurrent connections", signs, N)
	}
}

// D8: Fragmented cross-record ClientHello reassembly + strict safe extension whitelist + real uTLS handshake.
func TestHardeningClientHelloReassemblyAndWhitelist(t *testing.T) {
	appendExt := func(buf *bytes.Buffer, id uint16, data []byte) {
		var hdr [4]byte
		binary.BigEndian.PutUint16(hdr[0:2], id)
		binary.BigEndian.PutUint16(hdr[2:4], uint16(len(data)))
		buf.Write(hdr[:])
		buf.Write(data)
	}

	var extBuf bytes.Buffer
	// GREASE extension
	appendExt(&extBuf, 0x2a2a, nil)
	// SNI
	host := "mirror.example.test"
	sniData := make([]byte, 5+len(host))
	binary.BigEndian.PutUint16(sniData[0:2], uint16(3+len(host)))
	sniData[2] = 0
	binary.BigEndian.PutUint16(sniData[3:5], uint16(len(host)))
	copy(sniData[5:], host)
	appendExt(&extBuf, extServerName, sniData)
	// status_request, EMS, SCT, renegotiation_info
	appendExt(&extBuf, extStatusRequest, []byte{1, 0, 0, 0, 0})
	appendExt(&extBuf, extExtendedMasterSecret, nil)
	appendExt(&extBuf, extSCT, nil)
	appendExt(&extBuf, extRenegotiationInfo, []byte{0})
	// supported_groups: GREASE + X25519MLKEM768 + X25519 + CurveP256 + unsupported 0x9999
	var sg bytes.Buffer
	_ = binary.Write(&sg, binary.BigEndian, uint16(10))
	for _, g := range []uint16{0x3a3a, uint16(utls.X25519MLKEM768), uint16(utls.X25519), uint16(utls.CurveP256), 0x9999} {
		_ = binary.Write(&sg, binary.BigEndian, g)
	}
	appendExt(&extBuf, extSupportedGroups, sg.Bytes())
	// ec_point_formats
	appendExt(&extBuf, extECPointFormats, []byte{1, 0})
	// signature_algorithms & signature_algorithms_cert
	var sigs bytes.Buffer
	_ = binary.Write(&sigs, binary.BigEndian, uint16(6))
	for _, a := range []uint16{uint16(utls.ECDSAWithP256AndSHA256), uint16(utls.PSSWithSHA256), uint16(utls.PKCS1WithSHA256)} {
		_ = binary.Write(&sigs, binary.BigEndian, a)
	}
	appendExt(&extBuf, extSignatureAlgorithms, sigs.Bytes())
	appendExt(&extBuf, extSignatureAlgsCert, sigs.Bytes())
	// ALPN: h2, http/1.1
	alpnList := []byte{2, 'h', '2', 8, 'h', 't', 't', 'p', '/', '1', '.', '1'}
	alpnData := append([]byte{0, byte(len(alpnList))}, alpnList...)
	appendExt(&extBuf, extALPN, alpnData)
	// compress_certificate: Brotli (2), Zlib (1)
	appendExt(&extBuf, extCompressCertificate, []byte{4, 0, 2, 0, 1})
	// session_ticket with sensitive client ticket bytes (must be wiped to empty!)
	appendExt(&extBuf, extSessionTicket, []byte("SECRET_CLIENT_TICKET_BYTES"))
	// supported_versions: GREASE + TLS1.3 + TLS1.2
	appendExt(&extBuf, extSupportedVersions, []byte{6, 0x4a, 0x4a, 0x03, 0x04, 0x03, 0x03})
	// psk_key_exchange_modes
	appendExt(&extBuf, extPSKKeyExchangeModes, []byte{1, 1})
	// key_share: GREASE + X25519MLKEM768 + unsupported 0x9999
	var ksEntries bytes.Buffer
	for _, e := range []struct {
		g uint16
		d []byte
	}{
		{0x3a3a, []byte{0x00}},
		{uint16(utls.X25519MLKEM768), make([]byte, 32)},
		{0x9999, []byte{1, 2, 3, 4}},
	} {
		_ = binary.Write(&ksEntries, binary.BigEndian, e.g)
		_ = binary.Write(&ksEntries, binary.BigEndian, uint16(len(e.d)))
		ksEntries.Write(e.d)
	}
	var ks bytes.Buffer
	_ = binary.Write(&ks, binary.BigEndian, uint16(ksEntries.Len()))
	ks.Write(ksEntries.Bytes())
	appendExt(&extBuf, extKeyShare, ks.Bytes())
	// ALPS old & new (for "h2")
	alpsH2 := []byte{0, 3, 2, 'h', '2'}
	appendExt(&extBuf, extALPSOld, alpsH2)
	appendExt(&extBuf, extALPSNew, alpsH2)
	// ECH (raw bytes -> must become fresh GREASE ECH)
	appendExt(&extBuf, extEncryptedClientHello, []byte{0, 0, 1, 2, 3, 4})
	// Padding
	appendExt(&extBuf, extPadding, make([]byte, 16))
	// Stateful / unknown extensions that MUST be stripped:
	appendExt(&extBuf, extEarlyData, nil)
	appendExt(&extBuf, 0xabcd, []byte{0xde, 0xad, 0xbe, 0xef})
	appendExt(&extBuf, extPreSharedKey, []byte{0, 4, 1, 2, 3, 4})

	// Build ClientHello body.
	var body bytes.Buffer
	body.Write([]byte{0x03, 0x03}) // legacy version TLS 1.2
	body.Write(make([]byte, 32))   // random
	body.WriteByte(32)             // session ID len
	body.Write(make([]byte, 32))   // session ID
	ciphers := []uint16{
		0x1a1a, // GREASE
		utls.TLS_AES_128_GCM_SHA256,
		utls.TLS_CHACHA20_POLY1305_SHA256,
		utls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256,
		0x5678, // unsupported cipher
	}
	_ = binary.Write(&body, binary.BigEndian, uint16(len(ciphers)*2))
	for _, c := range ciphers {
		_ = binary.Write(&body, binary.BigEndian, c)
	}
	body.Write([]byte{1, 0}) // compression method null
	_ = binary.Write(&body, binary.BigEndian, uint16(extBuf.Len()))
	body.Write(extBuf.Bytes())

	// Wrap in 4-byte Handshake header and split across 3 separate TLS records.
	hs := make([]byte, 4+body.Len())
	hs[0] = tlsHandshakeClientHello
	hs[1] = byte(body.Len() >> 16)
	hs[2] = byte(body.Len() >> 8)
	hs[3] = byte(body.Len())
	copy(hs[4:], body.Bytes())

	var wire bytes.Buffer
	splits := []int{0, 17, len(hs) / 2, len(hs)}
	for i := 0; i < len(splits)-1; i++ {
		chunk := hs[splits[i]:splits[i+1]]
		wire.Write([]byte{tlsRecordTypeHandshake, 0x03, 0x01})
		_ = binary.Write(&wire, binary.BigEndian, uint16(len(chunk)))
		wire.Write(chunk)
	}

	gotBody, ok := extractClientHelloRecord(wire.Bytes())
	if !ok || !bytes.Equal(gotBody, body.Bytes()) {
		t.Fatalf("cross-record ClientHello reassembly failed: ok=%t len=%d want=%d", ok, len(gotBody), body.Len())
	}

	parsed, ok := parseClientHelloBytes(gotBody)
	if !ok {
		t.Fatal("parseClientHelloBytes failed")
	}

	spec, stats, err := buildMirroredUTLSSpec(parsed, "mirror.example.test", false, []string{"h2", "http/1.1"})
	if err != nil {
		t.Fatalf("buildMirroredUTLSSpec failed: %v", err)
	}
	if stats.strippedCiphers != 1 {
		t.Fatalf("strippedCiphers = %d, want 1", stats.strippedCiphers)
	}
	if stats.strippedCurves != 1 {
		t.Fatalf("strippedCurves = %d, want 1", stats.strippedCurves)
	}
	if stats.strippedExtensions != 3 {
		t.Fatalf("strippedExtensions = %d, want 3 (early_data, 0xabcd, pre_shared_key)", stats.strippedExtensions)
	}

	var sawCompress, sawALPSOld, sawALPSNew, sawECH, sawPadding, sawTicket, sawPQGroup, sawPQShare bool
	for _, ext := range spec.Extensions {
		if _, isGeneric := ext.(*utls.GenericExtension); isGeneric {
			t.Fatalf("whitelist violation: found GenericExtension %+v", ext)
		}
		switch e := ext.(type) {
		case *utls.UtlsCompressCertExtension:
			sawCompress = len(e.Algorithms) == 2 && e.Algorithms[0] == utls.CertCompressionBrotli
		case *utls.ApplicationSettingsExtension:
			sawALPSOld = len(e.SupportedProtocols) == 1 && e.SupportedProtocols[0] == "h2"
		case *utls.ApplicationSettingsExtensionNew:
			sawALPSNew = len(e.SupportedProtocols) == 1 && e.SupportedProtocols[0] == "h2"
		case *utls.GREASEEncryptedClientHelloExtension:
			sawECH = true
		case *utls.UtlsPaddingExtension:
			sawPadding = e.GetPaddingLen != nil
		case *utls.SessionTicketExtension:
			sawTicket = len(e.Ticket) == 0 && e.Session == nil
		case *utls.SupportedCurvesExtension:
			for _, c := range e.Curves {
				if c == utls.CurveID(0x9999) {
					t.Fatal("unsupported curve 0x9999 leaked into SupportedCurvesExtension")
				}
				if c == utls.X25519MLKEM768 {
					sawPQGroup = true
				}
			}
		case *utls.KeyShareExtension:
			for _, ks := range e.KeyShares {
				if ks.Group == utls.CurveID(0x9999) {
					t.Fatal("unsupported curve 0x9999 leaked into KeyShareExtension")
				}
				if ks.Group == utls.X25519MLKEM768 {
					if len(ks.Data) != 0 {
						t.Fatal("key_share Data must be nil so uTLS generates its own ephemeral key")
					}
					sawPQShare = true
				}
			}
		}
	}
	if !sawCompress || !sawALPSOld || !sawALPSNew || !sawECH || !sawPadding || !sawTicket || !sawPQGroup || !sawPQShare {
		t.Fatalf("missing expected whitelisted extensions: compress=%t alpsOld=%t alpsNew=%t ech=%t pad=%t ticket=%t pqGroup=%t pqShare=%t",
			sawCompress, sawALPSOld, sawALPSNew, sawECH, sawPadding, sawTicket, sawPQGroup, sawPQShare)
	}

	// Verify the built spec actually completes a live TLS 1.3 handshake against Go crypto/tls server!
	upCerts, serverCert := makeTestUpstreamChain(t, "mirror.example.test")
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()

	srvErr := make(chan error, 1)
	go func() {
		rawSrv, err := ln.Accept()
		if err != nil {
			srvErr <- err
			return
		}
		defer rawSrv.Close()
		_ = rawSrv.SetDeadline(time.Now().Add(5 * time.Second))
		sc := tls.Server(rawSrv, &tls.Config{
			Certificates: []tls.Certificate{serverCert},
			NextProtos:   []string{"h2"},
			MinVersion:   tls.VersionTLS13,
		})
		srvErr <- sc.Handshake()
	}()

	rawCli, err := net.DialTimeout("tcp4", ln.Addr().String(), 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer rawCli.Close()
	_ = rawCli.SetDeadline(time.Now().Add(5 * time.Second))

	roots := x509.NewCertPool()
	roots.AddCert(upCerts[1])
	uconn := utls.UClient(rawCli, &utls.Config{
		ServerName: "mirror.example.test",
		RootCAs:    roots,
	}, utls.HelloCustom)
	if err := uconn.ApplyPreset(spec); err != nil {
		t.Fatalf("ApplyPreset failed: %v", err)
	}
	if err := uconn.Handshake(); err != nil {
		t.Fatalf("uTLS mirrored handshake failed: %v", err)
	}
	if err := <-srvErr; err != nil {
		t.Fatalf("server handshake failed: %v", err)
	}
	if got := uconn.ConnectionState().NegotiatedProtocol; got != "h2" {
		t.Fatalf("uTLS negotiated ALPN = %q, want h2", got)
	}
}

// D3-QUIC: QUIC / HTTP/3 per-connection preconnect queue reuse.
func TestHardeningQUICPreconnectSingleConnection(t *testing.T) {
	macKey := bytes.Repeat([]byte{0x26}, 32)
	e, ca, _ := newHardeningEngineWithCA(t, Config{
		Mode:        "debug",
		Backend:     "vpn",
		Target:      "com.test.h3",
		HTTPS:       true,
		UnpinMacKey: macKey,
		UnpinMacGen: 15,
	})
	_, _, ctx := e.config()
	upCerts, originCert := makeTestUpstreamChain(t, "h3pre.test")
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(ca.root)
	e.originRoots.AddCert(upCerts[1])

	r := &multiplexRig{Engine: e, url: "https://h3pre.test"}
	origin := http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if req.ProtoMajor != 3 {
			t.Errorf("expected HTTP/3, got %s", req.Proto)
		}
		_, _ = io.WriteString(w, "h3-pre-ok")
	})
	r.setupQUIC(t, ctx, origin, &originCert, ca, quic.Version1, "com.test.h3")

	got := <-r.fetch(t.Context(), "/ping")
	if got != (result{200, "h3-pre-ok"}) {
		t.Fatalf("H3 fetch = %+v, want 200 h3-pre-ok", got)
	}
	snap := e.metrics.snapshot()
	if snap.PreconnectHit < 1 {
		t.Fatalf("expected QUIC PreconnectHit >= 1, got %+v", snap)
	}
	if snap.QUICProbeFallback != 0 {
		t.Fatalf("expected QUICProbeFallback == 0, got %+v", snap)
	}
	// Suppress unused import warning if http3 constant used elsewhere.
	_ = http3.NextProtoH3
}

// Phase 4 (Design D): OID-free bundle_transport=shm emits clean MITM leaf + valid AXB2 v2 bundle file.
func TestHardeningBundleShmTransportOIDFree(t *testing.T) {
	upCerts, serverCert := makeTestUpstreamChain(t, "shm.example.test")

	rawLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	originTLS := tls.NewListener(rawLn, &tls.Config{
		Certificates: []tls.Certificate{serverCert},
		NextProtos:   []string{"http/1.1"},
		MinVersion:   tls.VersionTLS12,
	})
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "shm-ok")
	})}
	go func() { _ = srv.Serve(originTLS) }()
	t.Cleanup(func() { _ = srv.Close() })

	bundleDir := t.TempDir()
	macKey := bytes.Repeat([]byte{0x77}, 32)
	const macGen uint64 = 77
	const pkgName = "com.demo.bank"

	e, ca, caRoots := newHardeningEngineWithCA(t, Config{
		Mode:            "debug",
		Backend:         "vpn",
		HTTPS:           true,
		UnpinMacKey:     macKey,
		UnpinMacGen:     macGen,
		BundleTransport: "shm",
		BundleDir:       bundleDir,
	})
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(upCerts[1])

	frontAddr := startHardeningMITMFront(t, e, ca, rawLn.Addr().(*net.TCPAddr).Port, pkgName)

	c, err := net.DialTimeout("tcp4", frontAddr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(6 * time.Second))

	tc := tls.Client(c, &tls.Config{
		ServerName: "shm.example.test",
		RootCAs:    caRoots,
		NextProtos: []string{"http/1.1"},
	})
	if err := tc.Handshake(); err != nil {
		t.Fatalf("TLS handshake failed: %v", err)
	}
	leaf := tc.ConnectionState().PeerCertificates[0]

	// 1. Leaf certificate MUST NOT contain AxiomShadowExt OID or "AXSH" magic anywhere in DER!
	for _, ext := range leaf.Extensions {
		if ext.Id.Equal(oidAxiomShadowExt) {
			t.Fatal("OID 1.3.6.1.3.4158.1 must NOT be present in bundle_transport=shm mode")
		}
	}
	if bytes.Contains(leaf.Raw, []byte(axiomShadowExtMagic)) {
		t.Fatal("leaf DER must NOT contain AXSH magic in bundle_transport=shm mode")
	}

	// 2. Canonical 16-byte serial invariant: len == 16 && (b[0] & 0xC0) == 0x40.
	serialBytes := leaf.SerialNumber.Bytes()
	if len(serialBytes) != 16 || (serialBytes[0]&0xC0) != 0x40 {
		t.Fatalf("non-canonical serial: len=%d first=0x%02x", len(serialBytes), serialBytes[0])
	}
	var serial16 [16]byte
	copy(serial16[:], serialBytes)

	// 3. Verify AXB2 bundle file written to <bundleDir>/<macGen>/<pkg>/<serial_hex>.bin.
	bundlePath := filepath.Join(bundleDir, "77", pkgName, hex.EncodeToString(serial16[:])+".bin")
	data, err := os.ReadFile(bundlePath)
	if err != nil {
		t.Fatalf("expected AXB2 bundle file at %s: %v", bundlePath, err)
	}
	if len(data) < axiomBundleFileHeaderSize+4 {
		t.Fatalf("AXB2 bundle too short: %d", len(data))
	}
	if string(data[0:4]) != axiomBundleFileMagic || data[4] != axiomBundleFileVersion {
		t.Fatalf("bad AXB2 header: %x", data[:8])
	}
	flags := data[5]
	if flags&axiomShadowFlagHasChain == 0 {
		t.Fatalf("expected HAS_CHAIN flag, got 0x%x", flags)
	}
	if gotGen := binary.LittleEndian.Uint64(data[8:16]); gotGen != macGen {
		t.Fatalf("AXB2 macGen = %d, want %d", gotGen, macGen)
	}
	if !bytes.Equal(data[16:32], serial16[:]) {
		t.Fatal("AXB2 serial mismatch")
	}
	tailLen := int(binary.LittleEndian.Uint32(data[64:68]))
	if axiomBundleFileHeaderSize+tailLen != len(data) {
		t.Fatalf("AXB2 tailLen=%d total=%d mismatch", tailLen, len(data))
	}
	tail := data[axiomBundleFileHeaderSize:]

	wantTag := computeAxiomShadowHMACV2(
		macKey,
		leaf.RawSubjectPublicKeyInfo,
		"shm.example.test",
		leaf.NotBefore.Unix(),
		leaf.NotAfter.Unix(),
		macGen,
		serial16,
		flags,
		tail,
	)
	if !bytes.Equal(data[32:64], wantTag[:]) {
		t.Fatal("AXB2 v2 HMAC verification failed")
	}
	if tail[0] != 2 {
		t.Fatalf("embedded upstream chain count = %d, want 2", tail[0])
	}
	clen := int(binary.LittleEndian.Uint16(tail[2:4]))
	if !bytes.Equal(tail[4:4+clen], upCerts[0].Raw) {
		t.Fatal("AXB2 embedded upstream leaf DER mismatch")
	}

	// 4. Complete HTTP request over the same preconnected socket.
	if _, err := fmt.Fprint(tc, "GET /shm HTTP/1.1\r\nHost: shm.example.test\r\nConnection: close\r\n\r\n"); err != nil {
		t.Fatal(err)
	}
	resp, err := http.ReadResponse(bufio.NewReader(tc), nil)
	if err != nil {
		t.Fatal(err)
	}
	body, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != 200 || string(body) != "shm-ok" {
		t.Fatalf("got %d %q, want 200 shm-ok", resp.StatusCode, string(body))
	}
}

// Phase 4 regression: SHM cache hits must always re-spool after Companion unlinks the file
// (process restart, multi-process late attach, or 32-slot ring eviction), and concurrent cold
// misses across different packages share 1 Keystore signature while writing spools for both.
func TestHardeningBundleShmCacheHitRespoolsAndMultiPkgSingleflight(t *testing.T) {
	upCerts, serverCert := makeTestUpstreamChain(t, "shm-reuse.example.test")

	rawLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	originTLS := tls.NewListener(rawLn, &tls.Config{
		Certificates: []tls.Certificate{serverCert},
		NextProtos:   []string{"http/1.1"},
		MinVersion:   tls.VersionTLS12,
	})
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, "ok")
	})}
	go func() { _ = srv.Serve(originTLS) }()
	t.Cleanup(func() { _ = srv.Close() })

	bundleDir := t.TempDir()
	macKey := bytes.Repeat([]byte{0x78}, 32)
	const macGen uint64 = 78
	e, ca, caRoots := newHardeningEngineWithCA(t, Config{
		Mode:            "debug",
		Backend:         "vpn",
		HTTPS:           true,
		UnpinMacKey:     macKey,
		UnpinMacGen:     macGen,
		BundleTransport: "shm",
		BundleDir:       bundleDir,
	})
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(upCerts[1])

	origSign := ca.signer.sign
	ca.signer.sign = func(keyHash, digest []byte) ([]byte, error) {
		time.Sleep(15 * time.Millisecond)
		return origSign(keyHash, digest)
	}

	destPort := rawLn.Addr().(*net.TCPAddr).Port
	frontA := startHardeningMITMFront(t, e, ca, destPort, "com.demo.alpha")
	frontB := startHardeningMITMFront(t, e, ca, destPort, "com.demo.beta")

	dialOnce := func(front string) ([16]byte, error) {
		var ser [16]byte
		c, err := net.DialTimeout("tcp4", front, 3*time.Second)
		if err != nil {
			return ser, err
		}
		defer c.Close()
		_ = c.SetDeadline(time.Now().Add(6 * time.Second))
		tc := tls.Client(c, &tls.Config{
			ServerName: "shm-reuse.example.test",
			RootCAs:    caRoots,
			NextProtos: []string{"http/1.1"},
		})
		if err := tc.Handshake(); err != nil {
			return ser, err
		}
		sb := tc.ConnectionState().PeerCertificates[0].SerialNumber.Bytes()
		if len(sb) != 16 {
			return ser, fmt.Errorf("serial len = %d", len(sb))
		}
		copy(ser[:], sb)
		_, _ = fmt.Fprint(tc, "GET / HTTP/1.1\r\nHost: shm-reuse.example.test\r\nConnection: close\r\n\r\n")
		resp, err := http.ReadResponse(bufio.NewReader(tc), nil)
		if err != nil {
			return ser, err
		}
		_, _ = io.Copy(io.Discard, resp.Body)
		resp.Body.Close()
		return ser, nil
	}

	// 1. Concurrent cold start across two different packages shares 1 Keystore signature
	//    and writes valid spool files for BOTH packages.
	var serA, serB [16]byte
	var errA, errB error
	var wg sync.WaitGroup
	start := make(chan struct{})
	wg.Add(2)
	go func() {
		defer wg.Done()
		<-start
		serA, errA = dialOnce(frontA)
	}()
	go func() {
		defer wg.Done()
		<-start
		serB, errB = dialOnce(frontB)
	}()
	close(start)
	wg.Wait()
	if errA != nil || errB != nil {
		t.Fatalf("concurrent multi-pkg handshakes failed: A=%v B=%v", errA, errB)
	}
	if serA != serB {
		t.Fatalf("expected singleflight shared leaf serial, got %x vs %x", serA, serB)
	}
	if signs := e.metrics.snapshot().LeafKeystoreSignCount; signs != 1 {
		t.Fatalf("leafKeystoreSignCount = %d, want 1", signs)
	}
	serialHex := hex.EncodeToString(serA[:])
	pathA := filepath.Join(bundleDir, "78", "com.demo.alpha", serialHex+".bin")
	pathB := filepath.Join(bundleDir, "78", "com.demo.beta", serialHex+".bin")
	if _, err := os.Stat(pathA); err != nil {
		t.Fatalf("missing spool for com.demo.alpha: %v", err)
	}
	if _, err := os.Stat(pathB); err != nil {
		t.Fatalf("missing spool for com.demo.beta: %v", err)
	}

	// 2. Simulate Companion delivering and unlinking pathA (e.g. before app restart or ring eviction).
	if err := os.Remove(pathA); err != nil {
		t.Fatal(err)
	}
	serA2, err := dialOnce(frontA)
	if err != nil {
		t.Fatalf("second handshake for com.demo.alpha failed: %v", err)
	}
	if serA2 != serA {
		t.Fatalf("expected cached leaf reuse, serial changed %x -> %x", serA, serA2)
	}
	if signs := e.metrics.snapshot().LeafKeystoreSignCount; signs != 1 {
		t.Fatalf("cache hit should not re-sign leaf, got %d", signs)
	}
	if _, err := os.Stat(pathA); err != nil {
		t.Fatalf("SHM cache hit must re-spool after Companion unlink, but %s missing: %v", pathA, err)
	}
}

// D4-QUIC: Per-connection ConnContext binding isolates failed downstream handshakes and
// expires unused preconnect slots cleanly without FIFO desynchronization.
func TestHardeningQUICPreconnectSlotBindingAndFailureCleanup(t *testing.T) {
	// 1. Unit test quicPreconnectSlot idle timeout and single-take semantics.
	slot := newQuicPreconnectSlot(20 * time.Millisecond)
	if got := slot.take(); got != nil {
		t.Fatalf("empty slot take = %v, want nil", got)
	}
	// Closing a fresh slot before set() prevents late connections from being retained.
	closedSlot := newQuicPreconnectSlot(time.Second)
	closedSlot.closeUnused()
	if got := closedSlot.take(); got != nil {
		t.Fatalf("closed slot take = %v, want nil", got)
	}

	// 2. End-to-end: a failed downstream QUIC handshake on a single UDP 4-tuple must
	//    never shift or poison a subsequent valid connection's preconnect slot.
	macKey := bytes.Repeat([]byte{0x27}, 32)
	e, ca, _ := newHardeningEngineWithCA(t, Config{
		Mode:        "debug",
		Backend:     "vpn",
		Target:      "com.test.h3slot",
		HTTPS:       true,
		UnpinMacKey: macKey,
		UnpinMacGen: 16,
	})
	_, _, ctx := e.config()
	upCerts, originCert := makeTestUpstreamChain(t, "h3slot.test")
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(ca.root)
	e.originRoots.AddCert(upCerts[1])

	serverUDP := listenUDP(t)
	srv := &http3.Server{
		Handler: http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
			_, _ = io.WriteString(w, "slot-ok")
		}),
		TLSConfig:  &tls.Config{Certificates: []tls.Certificate{originCert}},
		QUICConfig: &quic.Config{Versions: []quic.Version{quic.Version1}},
	}
	go func() { _ = srv.Serve(serverUDP) }()
	t.Cleanup(func() { _ = srv.Close() })

	frontUDP := listenUDP(t)
	done := make(chan struct{})
	go func() {
		defer close(done)
		f := flow{
			App:        "com.test.h3slot",
			IP:         "127.0.0.1",
			Port:       serverUDP.LocalAddr().(*net.UDPAddr).Port,
			Connection: uid(),
			Source:     "本地 VPN",
		}
		e.udp(ctx, f, &udpPeer{UDPConn: frontUDP}, ca)
	}()
	t.Cleanup(func() {
		e.switchMode(Config{Mode: "off"})
		select {
		case <-done:
		case <-time.After(3 * time.Second):
			t.Error("QUIC listener survived session shutdown")
		}
	})

	// Single client UDP socket so all 3 handshakes share the exact same UDP 4-tuple.
	clientUDP := listenUDP(t)
	clientTr := &quic.Transport{Conn: clientUDP}
	t.Cleanup(func() { _ = clientTr.Close() })
	frontAddr := frontUDP.LocalAddr().(*net.UDPAddr)

	// Handshake #1 (valid): keep connection open while testing failed handshake #2.
	h3Tr1 := &http3.Transport{
		TLSClientConfig: &tls.Config{
			ServerName: "h3slot.test",
			RootCAs:    e.originRoots,
			NextProtos: []string{http3.NextProtoH3},
		},
		QUICConfig: &quic.Config{Versions: []quic.Version{quic.Version1}, HandshakeIdleTimeout: 5 * time.Second},
		Dial: func(dctx context.Context, _ string, tlsCfg *tls.Config, qCfg *quic.Config) (*quic.Conn, error) {
			return clientTr.Dial(dctx, frontAddr, tlsCfg, qCfg)
		},
	}
	defer h3Tr1.Close()
	req1, _ := http.NewRequestWithContext(t.Context(), http.MethodGet, "https://h3slot.test/first", nil)
	resp1, err := h3Tr1.RoundTrip(req1)
	if err != nil {
		t.Fatalf("first H3 request failed: %v", err)
	}
	body1, _ := io.ReadAll(resp1.Body)
	resp1.Body.Close()
	if resp1.StatusCode != 200 || string(body1) != "slot-ok" {
		t.Fatalf("first H3 = %d %q, want 200 slot-ok", resp1.StatusCode, string(body1))
	}

	// Handshake #2 (fails downstream verification after GetConfigForClient):
	// must NOT leave an orphaned upstream preconnect blocking handshake #3.
	badCtx, badCancel := context.WithTimeout(t.Context(), 3*time.Second)
	badConn, badErr := clientTr.Dial(badCtx, frontAddr, &tls.Config{
		ServerName: "h3slot.test",
		RootCAs:    x509.NewCertPool(), // Rejects MITM CA
		NextProtos: []string{http3.NextProtoH3},
	}, &quic.Config{Versions: []quic.Version{quic.Version1}, HandshakeIdleTimeout: 3 * time.Second})
	badCancel()
	if badErr == nil {
		_ = badConn.CloseWithError(0, "")
		t.Fatal("expected bad-CA QUIC handshake to fail")
	}

	// Handshake #3 (valid) on the same UDP 4-tuple must reuse its own preconnect slot.
	h3Tr3 := &http3.Transport{
		TLSClientConfig: &tls.Config{
			ServerName: "h3slot.test",
			RootCAs:    e.originRoots,
			NextProtos: []string{http3.NextProtoH3},
		},
		QUICConfig: &quic.Config{Versions: []quic.Version{quic.Version1}, HandshakeIdleTimeout: 5 * time.Second},
		Dial: func(dctx context.Context, _ string, tlsCfg *tls.Config, qCfg *quic.Config) (*quic.Conn, error) {
			return clientTr.Dial(dctx, frontAddr, tlsCfg, qCfg)
		},
	}
	defer h3Tr3.Close()
	req3, _ := http.NewRequestWithContext(t.Context(), http.MethodGet, "https://h3slot.test/after-fail", nil)
	resp3, err := h3Tr3.RoundTrip(req3)
	if err != nil {
		t.Fatalf("third H3 request failed after aborted handshake: %v", err)
	}
	body3, _ := io.ReadAll(resp3.Body)
	resp3.Body.Close()
	if resp3.StatusCode != 200 || string(body3) != "slot-ok" {
		t.Fatalf("after-fail H3 = %d %q, want 200 slot-ok", resp3.StatusCode, string(body3))
	}

	snap := e.metrics.snapshot()
	if snap.PreconnectHit < 2 {
		t.Fatalf("expected PreconnectHit >= 2 across two valid H3 connections, got %+v", snap)
	}
	if snap.QUICProbeFallback != 0 {
		t.Fatalf("expected QUICProbeFallback == 0, got %+v", snap)
	}
}

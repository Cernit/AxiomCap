package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func startNoALPNMITMFront(t *testing.T, e *Engine, ca *axiomCapCA, originAddr, app string) string {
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
					Port:       443,
					Connection: uid(),
					Source:     "Root 透明代理",
					upstream:   &proxyUpstream{target: originAddr},
				}
				e.tcp(ctx, f, conn, ca)
			}(c)
		}
	}()
	return front.Addr().String()
}

// Regression test for WebSocket clients (e.g. PixUI) that omit the TLS ALPN extension
// connecting to an upstream server that supports HTTP/2 + HTTP/1.1. Preconnect must not
// inject ALPN h2, otherwise upstream negotiates h2 while downstream speaks HTTP/1.1 and
// Upgrade: websocket fails with "http2: invalid Upgrade request header: [\"websocket\"]".
func TestPreconnectNoALPNClientWebSocketAgainstH2Upstream(t *testing.T) {
	for _, mirror := range []bool{true, false} {
		t.Run(fmt.Sprintf("mirror=%v", mirror), func(t *testing.T) {
			const host = "rocom-ws.example.test"
			upCerts, serverCert := makeTestUpstreamChain(t, host)

			rawLn, err := net.Listen("tcp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			countingLn := &acceptCountingListener{Listener: rawLn}

			var mu sync.Mutex
			var seenClientALPNs [][]string
			originTLS := tls.NewListener(countingLn, &tls.Config{
				Certificates: []tls.Certificate{serverCert},
				NextProtos:   []string{"h2", "http/1.1"},
				MinVersion:   tls.VersionTLS12,
				GetConfigForClient: func(hello *tls.ClientHelloInfo) (*tls.Config, error) {
					mu.Lock()
					seenClientALPNs = append(seenClientALPNs, append([]string(nil), hello.SupportedProtos...))
					mu.Unlock()
					return nil, nil
				},
			})

			upgrader := websocket.Upgrader{CheckOrigin: func(*http.Request) bool { return true }}
			protos := new(http.Protocols)
			protos.SetHTTP1(true)
			protos.SetHTTP2(true)
			srv := &http.Server{
				Protocols: protos,
				Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					ws, err := upgrader.Upgrade(w, r, nil)
					if err != nil {
						t.Errorf("origin websocket upgrade failed: %v", err)
						return
					}
					defer ws.Close()
					for {
						kind, payload, err := ws.ReadMessage()
						if err != nil {
							return
						}
						if err := ws.WriteMessage(kind, payload); err != nil {
							return
						}
					}
				}),
			}
			go func() { _ = srv.Serve(originTLS) }()
			t.Cleanup(func() { _ = srv.Close() })

			macKey := bytes.Repeat([]byte{0x42}, 32)
			mirrorFlag := mirror
			e, ca, caRoots := newHardeningEngineWithCA(t, Config{
				Mode:           "debug",
				Backend:        "tproxy",
				HTTPS:          true,
				UnpinMacKey:    macKey,
				UnpinMacGen:    20,
				UpstreamMirror: &mirrorFlag,
			})
			e.originRoots = x509.NewCertPool()
			e.originRoots.AddCert(upCerts[1])

			frontAddr := startNoALPNMITMFront(t, e, ca, rawLn.Addr().String(), "com.tencent.nrc")

			// Client omits NextProtos (no ALPN extension), matching PixUI / native WS clients.
			dialer := websocket.Dialer{
				HandshakeTimeout: 5 * time.Second,
				NetDialContext: func(ctx context.Context, network, _ string) (net.Conn, error) {
					return (&net.Dialer{Timeout: 3 * time.Second}).DialContext(ctx, "tcp4", frontAddr)
				},
				TLSClientConfig: &tls.Config{
					ServerName: host,
					RootCAs:    caRoots,
					MinVersion: tls.VersionTLS12,
				},
			}
			ws, resp, err := dialer.Dial("wss://"+host+"/", http.Header{"User-Agent": {"PixUI/0.4.0 Android 21"}})
			if err != nil {
				code := 0
				if resp != nil {
					code = resp.StatusCode
				}
				t.Fatalf("WebSocket dial failed (HTTP %d): %v", code, err)
			}
			if resp == nil || resp.StatusCode != http.StatusSwitchingProtocols {
				t.Fatalf("unexpected upgrade status: %+v", resp)
			}

			_ = ws.SetReadDeadline(time.Now().Add(3 * time.Second))
			wantMsg := []byte("hello-rocom-ws")
			if err := ws.WriteMessage(websocket.BinaryMessage, wantMsg); err != nil {
				t.Fatalf("write WS message: %v", err)
			}
			kind, gotMsg, err := ws.ReadMessage()
			if err != nil || kind != websocket.BinaryMessage || !bytes.Equal(gotMsg, wantMsg) {
				t.Fatalf("read WS echo got (%d, %q, %v), want binary %q", kind, gotMsg, err, wantMsg)
			}
			_ = ws.Close()

			row := waitFor(t, e, func(x Exchange) bool {
				return x.Host == host && x.State == "连接结束" && x.MessageCount >= 2
			})
			if row.Code != 101 || row.Application != "WebSocket" {
				t.Fatalf("unexpected captured exchange: code=%d app=%q state=%q note=%q",
					row.Code, row.Application, row.State, row.Note)
			}

			mu.Lock()
			gotALPNs := append([][]string(nil), seenClientALPNs...)
			mu.Unlock()
			if len(gotALPNs) != 1 || len(gotALPNs[0]) != 0 {
				t.Fatalf("upstream saw ALPN offers %v, want single handshake with empty ALPN", gotALPNs)
			}
			if got := countingLn.accepts.Load(); got != 1 {
				t.Fatalf("origin TCP accepts = %d, want 1 (reused preconnect)", got)
			}
			snap := e.metrics.snapshot()
			if snap.PreconnectHit != 1 || snap.PreconnectMiss != 0 {
				t.Fatalf("unexpected preconnect metrics: %+v", snap)
			}
		})
	}
}

// Defense-in-depth: even if an HTTP/1.1 Upgrade request ever reaches an h2PreconnectRoundTripper,
// it must be routed over a fresh HTTP/1.1 upstream connection instead of failing in x/net/http2.
func TestH2PreconnectRoundTripperRoutesUpgradeOverHTTP1(t *testing.T) {
	const host = "upgrade-guard.example.test"
	upCerts, serverCert := makeTestUpstreamChain(t, host)

	rawLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	originTLS := tls.NewListener(rawLn, &tls.Config{
		Certificates: []tls.Certificate{serverCert},
		NextProtos:   []string{"h2", "http/1.1"},
		MinVersion:   tls.VersionTLS12,
	})
	upgrader := websocket.Upgrader{CheckOrigin: func(*http.Request) bool { return true }}
	protos := new(http.Protocols)
	protos.SetHTTP1(true)
	protos.SetHTTP2(true)
	srv := &http.Server{
		Protocols: protos,
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			ws, err := upgrader.Upgrade(w, r, nil)
			if err != nil {
				t.Errorf("origin upgrade failed: %v", err)
				return
			}
			defer ws.Close()
			_, _, _ = ws.ReadMessage()
		}),
	}
	go func() { _ = srv.Serve(originTLS) }()
	t.Cleanup(func() { _ = srv.Close() })

	e := newEngine()
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(upCerts[1])

	plan := upstreamDialPlan{
		destAddr:   rawLn.Addr().String(),
		serverName: host,
		alpnOffer:  []string{"h2", "http/1.1"},
		timeout:    5 * time.Second,
	}
	res, err := e.dialUpstreamTLS(context.Background(), plan)
	if err != nil {
		t.Fatalf("dialUpstreamTLS: %v", err)
	}
	if res.alpn != "h2" {
		t.Fatalf("preconnected upstream ALPN = %q, want h2", res.alpn)
	}
	pre := newUpstreamPreconnect(res, plan, 30*time.Second)
	rt := newH2PreconnectRoundTripper(e, pre)
	defer rt.Close()

	req, err := http.NewRequestWithContext(context.Background(), http.MethodGet, "https://"+host+"/", nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Connection", "Upgrade")
	req.Header.Set("Upgrade", "websocket")
	req.Header.Set("Sec-WebSocket-Version", "13")
	req.Header.Set("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")

	resp, err := rt.RoundTrip(req)
	if err != nil {
		t.Fatalf("h2PreconnectRoundTripper Upgrade failed: %v", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusSwitchingProtocols {
		t.Fatalf("status = %d, want 101", resp.StatusCode)
	}
	if _, ok := resp.Body.(io.ReadWriteCloser); !ok {
		t.Fatalf("101 response body is %T, want io.ReadWriteCloser", resp.Body)
	}
}

// When upstream preconnect stalls and hits its dial timeout, refreshing the downstream
// deadline prevents spurious local "write ... i/o timeout" handshake failures, and if
// the client already gave up during the upstream wait, the record reports an upstream
// connection failure rather than a misleading CA-trust/ALPN handshake failure.
func TestPreconnectUpstreamTimeoutDeadlineAndAttribution(t *testing.T) {
	prevTimeout := tlsHandshakeTimeout
	tlsHandshakeTimeout = 200 * time.Millisecond
	t.Cleanup(func() { tlsHandshakeTimeout = prevTimeout })

	const host = "blackhole.example.test"

	// Listener that accepts TCP and stalls forever (simulates blackholed TLS upstream).
	blackholeLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var heldConns []net.Conn
	var heldMu sync.Mutex
	var stopBlackhole atomic.Bool
	go func() {
		for {
			c, err := blackholeLn.Accept()
			if err != nil {
				return
			}
			if stopBlackhole.Load() {
				_ = c.Close()
				return
			}
			heldMu.Lock()
			heldConns = append(heldConns, c)
			heldMu.Unlock()
		}
	}()
	t.Cleanup(func() {
		stopBlackhole.Store(true)
		_ = blackholeLn.Close()
		heldMu.Lock()
		for _, c := range heldConns {
			_ = c.Close()
		}
		heldMu.Unlock()
	})

	macKey := bytes.Repeat([]byte{0x55}, 32)
	e, ca, caRoots := newHardeningEngineWithCA(t, Config{
		Mode:        "debug",
		Backend:     "tproxy",
		HTTPS:       true,
		UnpinMacKey: macKey,
		UnpinMacGen: 21,
	})
	frontAddr := startNoALPNMITMFront(t, e, ca, blackholeLn.Addr().String(), "com.tencent.nrc")

	// 1. Client stays connected beyond upstream preconnect timeout (200ms) and trusts CA:
	//    downstream TLS handshake must still succeed thanks to refreshed downstream deadline.
	rawConn, err := net.DialTimeout("tcp4", frontAddr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	_ = rawConn.SetDeadline(time.Now().Add(3 * time.Second))
	tlsConn := tls.Client(rawConn, &tls.Config{
		ServerName: host,
		RootCAs:    caRoots,
		NextProtos: []string{"http/1.1"},
	})
	if err := tlsConn.Handshake(); err != nil {
		t.Fatalf("downstream TLS handshake failed after upstream timeout (deadline starved?): %v", err)
	}
	_ = tlsConn.Close()

	// 2. Client aborts while upstream preconnect is timing out:
	//    record must be classified as "连接失败" (not misleading "握手失败"/CA trust).
	abortRaw, err := net.DialTimeout("tcp4", frontAddr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	hello := buildMinimalClientHello(t, "aborted.example.test", []string{"http/1.1"})
	if _, err := abortRaw.Write(hello); err != nil {
		t.Fatal(err)
	}
	// Close client socket shortly after sending ClientHello, before the 200ms upstream dial finishes.
	time.Sleep(30 * time.Millisecond)
	_ = abortRaw.Close()

	abortRow := waitFor(t, e, func(x Exchange) bool { return x.Host == "aborted.example.test" })
	if abortRow.State != "连接失败" || abortRow.TLSReason != "" {
		t.Fatalf("aborted-during-upstream-timeout got state=%q reason=%q note=%q, want 连接失败 with empty TLSReason",
			abortRow.State, abortRow.TLSReason, abortRow.Note)
	}
	if !strings.Contains(abortRow.Note, "上游连接失败") {
		t.Fatalf("expected upstream connection failure note, got %q", abortRow.Note)
	}

	// 3. Client actively rejects fallback cert with TLS alert after upstream preconnect timed out:
	//    record stays "握手失败"/"handshake" but Note explains upstream preconnect failed.
	_, otherCA := testAuthority(t, "other")
	wrongRoots := x509.NewCertPool()
	wrongRoots.AddCert(otherCA.root)

	alertRaw, err := net.DialTimeout("tcp4", frontAddr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	_ = alertRaw.SetDeadline(time.Now().Add(3 * time.Second))
	alertTLS := tls.Client(alertRaw, &tls.Config{
		ServerName: "alert-after-timeout.example.test",
		RootCAs:    wrongRoots,
		NextProtos: []string{"http/1.1"},
	})
	if err := alertTLS.Handshake(); err == nil {
		t.Fatal("expected alert client to reject untrusted cert")
	}
	_ = alertTLS.Close()

	alertRow := waitFor(t, e, func(x Exchange) bool { return x.Host == "alert-after-timeout.example.test" })
	if alertRow.State != "握手失败" || alertRow.TLSReason != "handshake" {
		t.Fatalf("alert-after-upstream-timeout got state=%q reason=%q note=%q, want 握手失败/handshake",
			alertRow.State, alertRow.TLSReason, alertRow.Note)
	}
	if !strings.Contains(alertRow.Note, "上游预连接失败") {
		t.Fatalf("expected upstream preconnect failure explanation in Note, got %q", alertRow.Note)
	}
}

package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"net/http/httptrace"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"dev.axiomcap/remote"
)

func TestLANLaunchValidation(t *testing.T) {
	for _, address := range []string{"", "127.0.0.2", "127.0.0.1:0", "0.0.0.0:9527", "localhost", "10.0.0.1:65536", "::1", "10.0.0.1:123@10.0.0.2:123", "203.0.113.2:443", "[::1]:443", "https://10.0.0.2:44"} {
		if _, err := endpointAddress(address); err == nil {
			t.Fatal("accepted", address)
		}
	}
	for addr, want := range map[string]string{"10.0.0.2": "10.0.0.2:9527", "172.16.4.5:23": "172.16.4.5:23", "127.0.0.1": "127.0.0.1:9527"} {
		if got, err := endpointAddress(addr); err != nil || got != want {
			t.Fatal(addr, got, err)
		}
	}
}

func testCert(t *testing.T, use x509.ExtKeyUsage) tls.Certificate {
	t.Helper()
	k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	cert, err := remote.Certificate(k, use)
	if err != nil {
		t.Fatal(err)
	}
	return cert
}

func testServer(t *testing.T, cert tls.Certificate, h http.HandlerFunc) *httptest.Server {
	t.Helper()
	s := httptest.NewUnstartedServer(h)
	s.Config.ErrorLog = log.New(io.Discard, "", 0)
	s.TLS = &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{cert}, ClientAuth: tls.RequireAnyClientCert,
		VerifyConnection: func(cs tls.ConnectionState) error { return remote.Verify(cs, x509.ExtKeyUsageClientAuth, "") }}
	s.StartTLS()
	t.Cleanup(s.Close)
	return s
}

func pinnedTestPhone(t *testing.T, h http.HandlerFunc) *phone {
	t.Helper()
	cert := testCert(t, x509.ExtKeyUsageServerAuth)
	s := testServer(t, cert, h)
	e := target(s.Listener.Addr().String(), remote.ID(cert.Leaf), testCert(t, x509.ExtKeyUsageClientAuth))
	t.Cleanup(e.client.CloseIdleConnections)
	return &phone{request: e.request}
}

func TestWrongIdentityReceivesNoRequests(t *testing.T) {
	var received atomic.Int32
	s := testServer(t, testCert(t, x509.ExtKeyUsageServerAuth), func(w http.ResponseWriter, r *http.Request) { received.Add(1) })
	e := target(s.Listener.Addr().String(), remote.ID(testCert(t, x509.ExtKeyUsageServerAuth).Leaf), testCert(t, x509.ExtKeyUsageClientAuth))
	if err := checkPhone(t.Context(), e); err != errIdentity || received.Load() != 0 {
		t.Fatal("wrong identity", err, received.Load())
	}
}

func TestDevicesRequiresProofOfPhoneIdentity(t *testing.T) {
	// A matching public certificate alone must not be enough to report
	// the phone online. The server also has to sign the TLS handshake.
	cert := testCert(t, x509.ExtKeyUsageServerAuth)
	cert.PrivateKey = testCert(t, x509.ExtKeyUsageServerAuth).PrivateKey
	s := testServer(t, cert, func(http.ResponseWriter, *http.Request) { t.Error("unexpected request") })
	dev := device{ID: remote.ID(cert.Leaf), Address: s.Listener.Addr().String()}
	d := &desktop{dir: t.TempDir()}
	if got := d.deviceStatuses(t.Context(), []device{dev}); got[0] != "无法连接此地址" {
		t.Fatal("reported a phone online before verifying the handshake", got)
	}
}

func TestDeviceProbeTimesOutOnSlowDial(t *testing.T) {
	t.Parallel()
	cert := testCert(t, x509.ExtKeyUsageServerAuth)
	s := testServer(t, cert, func(w http.ResponseWriter, r *http.Request) {
		io.WriteString(w, `{"apiVersion":"v1"}`)
	})
	dev := device{ID: remote.ID(cert.Leaf), Address: s.Listener.Addr().String()}
	d := &desktop{dir: t.TempDir(), cert: testCert(t, x509.ExtKeyUsageClientAuth)}
	// Delay the real dial past the two-second probe limit, before TLS.
	var dials atomic.Int32
	ctx := httptrace.WithClientTrace(t.Context(), &httptrace.ClientTrace{
		ConnectStart: func(_, _ string) {
			dials.Add(1)
			time.Sleep(2200 * time.Millisecond)
		},
	})
	if got := d.deviceStatuses(ctx, []device{dev}); got[0] != "检测超时" || dials.Load() != 1 {
		t.Fatal("slow dial", got, dials.Load())
	}
}

func TestTransportFailureDiagnostics(t *testing.T) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	e := target(ln.Addr().String(), strings.Repeat("1", 64), testCert(t, x509.ExtKeyUsageClientAuth))
	defer e.client.CloseIdleConnections()
	e.client.Transport.(*http.Transport).TLSHandshakeTimeout = 100 * time.Millisecond
	for _, stage := range []string{"TLS 握手超时", "TCP 连接失败"} {
		err := checkPhone(t.Context(), e)
		d, ok := describeError(err, true)
		if !ok || d.Code != "device_unavailable" || !strings.Contains(d.Message, stage) ||
			strings.Contains(d.String(), ln.Addr().String()) || d.Retryable {
			t.Fatal(stage, err, d)
		}
		ln.Close()
	}
}

func TestWriteNotRetriedAfterConnect(t *testing.T) {
	var received atomic.Int32
	cert := testCert(t, x509.ExtKeyUsageServerAuth)
	s := testServer(t, cert, func(w http.ResponseWriter, r *http.Request) {
		received.Add(1)
		c, _, err := w.(http.Hijacker).Hijack()
		if err != nil {
			t.Error(err)
			return
		}
		c.Close()
	})
	d := &desktop{dir: t.TempDir(), cert: testCert(t, x509.ExtKeyUsageClientAuth), discover: func(context.Context, func(string) bool) { t.Error("retried uncertain outcome") }}
	dev := device{ID: remote.ID(cert.Leaf), Address: "192.168.1.1:9527"}
	if err := d.update(func(s *devices) error { s.Active, s.Phones = dev.ID, []device{dev}; return nil }); err != nil {
		t.Fatal(err)
	}
	d.current, d.cached = dev, target(s.Listener.Addr().String(), dev.ID, d.cert)
	err := d.phone("").post(t.Context(), "session_delete", struct{}{}, &struct{}{})
	if !errors.Is(err, unavailable) || received.Load() != 1 {
		t.Fatal("repeated request", err, received.Load())
	}
}

func TestRecoveryDuringDiscovery(t *testing.T) {
	for _, mode := range []string{"same address announced", "CLI updated address", "disconnected"} {
		t.Run(mode, func(t *testing.T) {
			var reads atomic.Int32
			cert := testCert(t, x509.ExtKeyUsageServerAuth)
			s := testServer(t, cert, func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Path {
				case "/v1/capabilities":
					io.WriteString(w, `{"apiVersion":"v1"}`)
				case "/v1/capture_status":
					reads.Add(1)
					io.WriteString(w, "{}")
				default:
					t.Error(r.URL.Path)
				}
			})
			dev := device{ID: remote.ID(cert.Leaf), Address: "192.168.1.1:9527"}
			d := &desktop{dir: t.TempDir(), cert: testCert(t, x509.ExtKeyUsageClientAuth)}
			if err := d.update(func(s *devices) error { s.Active, s.Phones = dev.ID, []device{dev}; return nil }); err != nil {
				t.Fatal(err)
			}
			// Fail the first dial before HTTP can send anything. The phone
			// comes back while the desktop is waiting for DNS-SD replies.
			d.current, d.cached = dev, target(s.Listener.Addr().String(), dev.ID, d.cert)
			tr := d.cached.client.Transport.(*http.Transport)
			dial := tr.DialContext
			var online atomic.Bool
			tr.DialContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
				if !online.Load() {
					return nil, errors.New("offline")
				}
				return dial(ctx, network, addr)
			}
			d.discover = func(ctx context.Context, visit func(string) bool) {
				online.Store(true)
				if mode == "same address announced" {
					visit(dev.Address)
					return
				}
				cli := &desktop{dir: d.dir}
				if err := cli.update(func(state *devices) error {
					state.Phones[0].Address = s.Listener.Addr().String()
					if mode == "disconnected" {
						state.Active = ""
					}
					return nil
				}); err != nil {
					t.Fatal(err)
				}
			}
			err := d.phone("").post(t.Context(), "capture_status", struct{}{}, &struct{}{})
			if mode == "disconnected" {
				if err != errPair || reads.Load() != 0 {
					t.Fatal("ignored disconnect", err, reads.Load())
				}
			} else if err != nil || reads.Load() != 1 {
				t.Fatal("missed recovery", err, reads.Load())
			}
		})
	}
}

func TestInterruptedReusedConnection(t *testing.T) {
	for _, op := range []string{"capabilities", "capture_status", "capture_start", "session_delete", "records_analyze", "plugin_tool"} {
		t.Run(op, func(t *testing.T) {
			cert := testCert(t, x509.ExtKeyUsageServerAuth)
			var requests atomic.Int32
			var first atomic.Value
			s := testServer(t, cert, func(w http.ResponseWriter, r *http.Request) {
				switch requests.Add(1) {
				case 1:
					first.Store(r.RemoteAddr)
				case 2:
					if first.Load() == r.RemoteAddr {
						t.Error("devices must open its own connection")
					}
				case 3:
					if first.Load() != r.RemoteAddr {
						t.Error("expected a pooled connection")
					}
					// Lose the connection before any response headers arrive.
					c, _, err := w.(http.Hijacker).Hijack()
					if err != nil {
						t.Error(err)
						return
					}
					c.Close()
					return
				case 4:
					if first.Load() == r.RemoteAddr || r.URL.Path != "/v1/"+op {
						t.Error("expected the same read over a new connection")
					}
				default:
					t.Error("too many attempts")
				}
				io.WriteString(w, `{"apiVersion":"v1"}`)
			})
			dev := device{ID: remote.ID(cert.Leaf), Address: s.Listener.Addr().String()}
			d := &desktop{dir: t.TempDir(), cert: testCert(t, x509.ExtKeyUsageClientAuth)}
			if err := d.update(func(s *devices) error { s.Active, s.Phones = dev.ID, []device{dev}; return nil }); err != nil {
				t.Fatal(err)
			}
			p := d.phone("")
			if _, err := p.capabilities(t.Context(), struct{}{}); err != nil {
				t.Fatal(err)
			}
			if status := d.deviceStatuses(t.Context(), []device{dev}); status[0] != "可连接" {
				t.Fatal(status)
			}
			args := toolJSON{}
			if op == "records_analyze" {
				args["cursor"] = "single-use"
			}
			err := p.post(t.Context(), op, args, &struct{}{})
			if op == "capabilities" || op == "capture_status" {
				if err != nil || requests.Load() != 4 {
					t.Fatal("failed to recover read", err, requests.Load())
				}
			} else if !errors.Is(err, unavailable) || requests.Load() != 3 {
				t.Fatal("replayed unsafe request", err, requests.Load())
			} else if op == "capture_start" {
				detail, ok := describeError(err, false)
				if !ok || detail.OperationID == "" || !strings.Contains(detail.Message, "复用") ||
					!strings.Contains(detail.Suggestion, "operations_get") || detail.Retryable {
					t.Fatal("missing recovery instructions", detail)
				}
			}
		})
	}
}

func TestScanStopsIfSelectedPhoneChanges(t *testing.T) {
	d := &desktop{dir: t.TempDir(), cert: testCert(t, x509.ExtKeyUsageClientAuth)}
	var calls atomic.Int32
	first, second := testCert(t, x509.ExtKeyUsageServerAuth), testCert(t, x509.ExtKeyUsageServerAuth)
	b := testServer(t, second, func(w http.ResponseWriter, r *http.Request) {
		t.Error("forwarded cursor to a different phone")
	})
	a := testServer(t, first, func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		if err := d.update(func(s *devices) error {
			s.Active = remote.ID(second.Leaf)
			return nil
		}); err != nil {
			t.Error(err)
		}
		io.WriteString(w, `{"source":"closedHistory","version":"v","total":2000,"scanned":1024,"scanComplete":false,"nextCursor":"more"}`)
	})
	if err := d.update(func(s *devices) error {
		s.Active = remote.ID(first.Leaf)
		s.Phones = []device{{s.Active, a.Listener.Addr().String()}, {remote.ID(second.Leaf), b.Listener.Addr().String()}}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	_, err := d.phone("").readRecords(t.Context(), "records_analyze", &analysis{SessionID: "s", Source: "closedHistory"})
	if err != errIdentity || calls.Load() != 1 {
		t.Fatal("scan did not stop at selection change", err, calls.Load())
	}
}

func TestLANBrowserBoundary(t *testing.T) {
	var requests atomic.Int32
	p := pinnedTestPhone(t, func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.Header.Get("Cookie") != "" || r.Header.Get("X-Forwarded-Host") != "" {
			t.Error("forwarded arbitrary headers")
		}
		w.Header().Set("Set-Cookie", "private=bad")
		if r.Method == "GET" {
			w.Header().Set("Content-Security-Policy", "frame-ancestors 'none'")
			io.WriteString(w, "<html>")
			return
		}
		if r.Header.Get("Origin") != "" || r.Header.Get("Authorization") != "" {
			t.Error("forwarded browser credentials")
		}
		switch r.URL.Path {
		case "/v1/capabilities":
			io.WriteString(w, "{}")
		case "/v1/records_get":
			http.Redirect(w, r, "/outside", 307)
		default:
			t.Error("unexpected path", r.URL.Path)
		}
	})
	b := &browser{host: "127.0.0.1:3456", phone: p, handle: rand.Text()}
	request := func(path, handle string, status int, change func(*http.Request)) []byte {
		t.Helper()
		r := httptest.NewRequest("POST", path, strings.NewReader(`{"client":"web"}`))
		r.Host = b.host
		r.Header.Set("Origin", "http://"+b.host)
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Cookie", "unwanted=1")
		r.Header.Set("X-Forwarded-Host", "unwanted.test")
		if handle != "" {
			r.Header.Set("Authorization", "Bearer "+handle)
		}
		if change != nil {
			change(r)
		}
		w := httptest.NewRecorder()
		b.ServeHTTP(w, r)
		if w.Code != status || w.Header().Get("Cache-Control") != "no-store" || w.Header().Get("Set-Cookie") != "" ||
			w.Header().Get("Location") != "" || strings.Contains(w.Body.String(), "phone-grant") {
			t.Fatalf("bad status or leaked data %s %d want %d", path, w.Code, status)
		}
		if r.Method == "GET" && w.Code == 200 && w.Header().Get("Content-Security-Policy") == "" {
			t.Error("lost CSP")
		}
		return w.Body.Bytes()
	}
	for _, change := range []func(*http.Request){
		func(r *http.Request) { r.Host = "other.example" },
		func(r *http.Request) { r.Header.Del("Origin") },
		func(r *http.Request) { r.Header.Set("Origin", "null") },
		func(r *http.Request) { r.Header.Add("Origin", "http://"+b.host) },
		func(r *http.Request) { r.Header.Set("Content-Type", "text/plain") },
		func(r *http.Request) { r.Method = "OPTIONS" },
	} {
		request("/v1/capabilities", b.handle, 403, change)
	}
	for _, path := range []string{"/v1/pair?query", "/v1/%70air", "/v1/../pair", "//example.org/v1/pair"} {
		request(path, "", 403, nil)
	}
	request("/v1/pair", "", 400, func(r *http.Request) { r.Body = io.NopCloser(strings.NewReader(strings.Repeat("x", 4097))) })
	request("/v1/capabilities", "phone-grant", 401, nil)
	if requests.Load() != 0 {
		t.Fatal("forwarded invalid requests")
	}
	request("/", "", 200, func(r *http.Request) { r.Method = "GET"; r.Header.Del("Origin") })
	request("/v1/pair", b.handle, 403, nil)
	request("/v1/unpair", b.handle, 403, nil)
	request("/v1/capabilities", "", 401, nil)
	request("/v1/capabilities", b.handle, 200, nil)
	request("/v1/records_get", b.handle, 502, nil)
	if requests.Load() != 3 {
		t.Fatal("unexpected forwarding", requests.Load())
	}
}

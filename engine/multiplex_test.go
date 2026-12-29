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
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/quic-go/quic-go"
)

type multiplexRig struct {
	*Engine
	client        *http.Client
	url, protocol string
	fronts        atomic.Int32
}

// Use real sockets on both sides; the original destination is intentionally
// different from the authority, which still has to pass certificate checks.
func multiplex(t *testing.T, protocol string, origin http.Handler, rules ...Rule) *multiplexRig {
	t.Helper()
	e, ca := testAuthority(t, "probe")
	e.rules(rules)
	rig := &multiplexRig{Engine: e, protocol: protocol}
	roots := x509.NewCertPool()
	roots.AddCert(ca.root)
	e.originRoots = roots
	_, _, ctx := e.config()
	t.Cleanup(func() { e.switchMode(Config{Mode: "off"}) })
	secure := strings.HasPrefix(protocol, "HTTPS")
	rig.url = "http://api.test"
	if secure {
		rig.url = "https://api.test"
	}
	cert, err := ca.certificate(&tls.ClientHelloInfo{ServerName: "api.test"})
	if err != nil {
		t.Fatal(err)
	}
	if protocol == "HTTPS/3" {
		rig.setupQUIC(t, ctx, origin, cert, ca, quic.Version1, "probe")
		return rig
	}
	srv := httptest.NewUnstartedServer(origin)
	srv.Config.Protocols = new(http.Protocols)
	if secure {
		srv.Config.Protocols.SetHTTP2(true)
		srv.EnableHTTP2 = true
		srv.TLS = &tls.Config{Certificates: []tls.Certificate{*cert}}
		srv.StartTLS()
	} else {
		srv.Config.Protocols.SetUnencryptedHTTP2(true)
		srv.Start()
	}
	t.Cleanup(srv.Close)
	front, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { front.Close() })
	go func() {
		for {
			conn, err := front.Accept()
			if err != nil {
				return
			}
			rig.fronts.Add(1)
			f := flow{App: "probe", IP: "127.0.0.1", Port: srv.Listener.Addr().(*net.TCPAddr).Port, Connection: uid(), Source: "本地 VPN"}
			go e.tcp(ctx, f, conn, ca)
		}
	}()
	tr := e.transport(front.Addr().String(), 2, secure)
	if secure {
		tr.Protocols.SetHTTP1(false)
	} // ALPN h2 only.
	t.Cleanup(tr.CloseIdleConnections)
	rig.client = &http.Client{Transport: tr, Timeout: 6 * time.Second}
	return rig
}

func (r *multiplexRig) fetch(ctx context.Context, path string) <-chan result {
	done := make(chan result, 1)
	go func() {
		req, _ := http.NewRequestWithContext(ctx, "GET", r.url+path, nil)
		resp, err := r.client.Do(req)
		if err != nil {
			done <- result{0, err.Error()}
			return
		}
		defer resp.Body.Close()
		b, err := io.ReadAll(resp.Body)
		if err != nil {
			done <- result{0, err.Error()}
			return
		}
		done <- result{resp.StatusCode, string(b)}
	}()
	return done
}

func TestMultiplexedBreakpoints(t *testing.T) {
	for _, protocol := range []string{"HTTP/2", "HTTPS/2", "HTTPS/3"} {
		t.Run(protocol, func(t *testing.T) {
			var calls atomic.Int32
			origin := http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				calls.Add(1)
				w.Header().Set("Content-Length", fmt.Sprint(len(req.URL.RequestURI())))
				w.Header().Set("Trailer", "X-Checksum")
				if httpVersion(req.TLS != nil, req.ProtoMajor, req.ProtoMinor) != protocol || req.Host != "api.test" {
					t.Errorf("upstream got %s %s", req.Proto, req.Host)
				}
				_, _ = io.WriteString(w, req.URL.RequestURI())
				w.Header().Set("X-Checksum", "ok")
			})
			r := multiplex(t, protocol, origin, rule("request", "/hold"), rule("response", "/hold"), rule("block", "/denied"))
			a := r.fetch(t.Context(), "/hold?x=1")
			one := pending(t, r.Engine)
			if one.Protocol != protocol || calls.Load() != 0 {
				t.Fatal(one, calls.Load())
			}
			if got := <-r.fetch(t.Context(), "/free"); got != (result{200, "/free"}) {
				t.Fatal(got)
			}
			if got := <-r.fetch(t.Context(), "/denied"); got.code != 403 {
				t.Fatal(got)
			}
			free := waitFor(t, r.Engine, func(x Exchange) bool { return x.Path == "/free" && x.State == "已完成" })
			if free.Connection != one.Connection || free.UpstreamProtocol != protocol || free.Response.Trailers.Get("X-Checksum") != "ok" {
				t.Fatal(free)
			}
			if protocol == "HTTPS/3" && (free.StreamID == "" || one.StreamID == "" || free.StreamID == one.StreamID) {
				t.Fatal("missing or reused HTTP/3 stream ID", one.StreamID, free.StreamID)
			}
			m := *one.Request
			m.URL = r.url + "/hold?x=2"
			if err := r.resolve(one.Ticket, decision{edit, &m}); err != nil {
				t.Fatal(err)
			}
			two := pending(t, r.Engine)
			if two.ID != one.ID || string(two.Response.Body) != "/hold?x=2" {
				t.Fatal(two)
			}
			if err := r.resolve(two.Ticket, decision{edit, &Message{Code: 201, Body: []byte("changed")}}); err != nil {
				t.Fatal(err)
			}
			if got := <-a; got != (result{201, "changed"}) {
				t.Fatal(got)
			}
			if r.fronts.Load() != 1 || calls.Load() != 2 {
				t.Fatal(r.fronts.Load(), calls.Load())
			}
		})
	}
}

func TestGRPCStreaming(t *testing.T) {
	for _, protocol := range []string{"HTTP/2", "HTTPS/2"} {
		t.Run(protocol, func(t *testing.T) {
			frame := []byte{0, 0, 0, 0, 3, 0x0a, 1, 'x'}
			origin := http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				if req.Header.Get("Te") != "trailers" || req.ProtoMajor != 2 {
					t.Errorf("got %s %v", req.Proto, req.Header)
				}
				w.Header().Set("Content-Type", "application/grpc+proto")
				buf := make([]byte, len(frame))
				for i := 0; i < 2; i++ {
					if _, err := io.ReadFull(req.Body, buf); err != nil || !bytes.Equal(buf, frame) {
						t.Errorf("upload: %v %x", err, buf)
						return
					}
					w.Write(buf)
					w.(http.Flusher).Flush()
				}
				_, _ = io.Copy(io.Discard, req.Body)
				if req.Trailer.Get("X-Upload-End") != "finished" {
					t.Errorf("request trailers lost: %v", req.Trailer)
				}
				w.Header().Set(http.TrailerPrefix+"Grpc-Status", "7")
				w.Header().Set(http.TrailerPrefix+"Grpc-Message", "permission%20denied")
			})
			r := multiplex(t, protocol, origin)
			if protocol == "HTTPS/2" {
				// A breakpoint on both legs must not deadlock a duplex RPC.
				r.rules([]Rule{rule("request", "/test.Service/Chat"), rule("response", "/test.Service/Chat")})
			}
			pr, pw := io.Pipe()
			defer pw.Close()
			req, _ := http.NewRequestWithContext(t.Context(), "POST", r.url+"/test.Service/Chat", pr)
			req.Header.Set("Content-Type", "application/grpc")
			req.Header.Set("Te", "trailers")
			req.Trailer = http.Header{"X-Upload-End": {"finished"}}
			go func() { _, _ = pw.Write(frame) }()
			resp, err := r.client.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			defer resp.Body.Close()
			buf := make([]byte, len(frame))
			if _, err := io.ReadFull(resp.Body, buf); err != nil || !bytes.Equal(buf, frame) {
				t.Fatal("first response", err, buf)
			}
			live := waitFor(t, r.Engine, func(x Exchange) bool {
				return x.State == "传输中" && x.Response != nil && bytes.Equal(x.Response.Body, frame)
			})
			if !live.Partial || live.CanReplay || !bytes.Equal(live.Request.Body, frame) {
				t.Fatal(live)
			}
			if _, err := pw.Write(frame); err != nil {
				t.Fatal(err)
			}
			pw.Close()
			got, err := io.ReadAll(resp.Body)
			if err != nil || !bytes.Equal(got, frame) || resp.Trailer.Get("Grpc-Status") != "7" {
				t.Fatal("second response", err, got, resp.Trailer)
			}
			x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已完成" })
			if x.Application != "gRPC" || x.GRPCStatus != "7" || x.Response.Trailers.Get("Grpc-Message") != "permission%20denied" || x.Request.Trailers.Get("X-Upload-End") != "finished" || !bytes.Equal(x.Request.Body, bytes.Repeat(frame, 2)) || x.Partial {
				t.Fatalf("incomplete gRPC: %+v %+v", x, x.Request)
			}
		})
	}
}

func TestMultiplexedCancellation(t *testing.T) {
	for _, protocol := range []string{"HTTP/2", "HTTPS/2", "HTTPS/3"} {
		t.Run(protocol, func(t *testing.T) {
			r := multiplex(t, protocol, http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				if req.URL.Path != "/ok" {
					t.Errorf("cancelled request reached origin: %q", req.URL.Path)
				}
				_, _ = io.WriteString(w, "ok")
			}), rule("request", "/cancel"))
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			ch := r.fetch(ctx, "/cancel")
			held := pending(t, r.Engine)
			cancel()
			if got := <-ch; got.code != 0 {
				t.Fatal(got)
			}
			waitFor(t, r.Engine, func(x Exchange) bool {
				return x.ID == held.ID && x.Ticket == "" && x.State == "连接已取消"
			})
			if r.resolve(held.Ticket, decision{Action: pass}) == nil {
				t.Fatal("reused cancelled ticket")
			}
			if got := <-r.fetch(t.Context(), "/ok"); got != (result{200, "ok"}) || r.fronts.Load() != 1 {
				t.Fatal(got, r.fronts.Load())
			}
		})
	}
}

func TestMultiplexedLargeBodies(t *testing.T) {
	payload := bytes.Repeat([]byte("AxiomCap\x00decaf\xff"), 24<<10)
	for _, protocol := range []string{"HTTP/2", "HTTPS/2", "HTTPS/3"} {
		t.Run(protocol, func(t *testing.T) {
			r := multiplex(t, protocol, http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				if req.ContentLength > 0 {
					w.Header().Set("Content-Length", fmt.Sprint(req.ContentLength))
				}
				if _, err := io.Copy(w, req.Body); err != nil {
					t.Errorf("origin echo: %v", err)
				}
			}), rule("request", "/echo"), rule("response", "/echo"))
			for _, known := range []bool{true, false} {
				path := fmt.Sprintf("/echo?known=%t", known)
				req, _ := http.NewRequestWithContext(t.Context(), "POST", r.url+path, bytes.NewReader(payload))
				if !known {
					req.ContentLength = -1
				}
				resp, err := r.client.Do(req)
				if err != nil {
					t.Fatal(err)
				}
				b, err := io.ReadAll(resp.Body)
				resp.Body.Close()
				if err != nil || !bytes.Equal(payload, b) || resp.StatusCode != 200 {
					t.Fatalf("body changed: status=%d n=%d err=%v", resp.StatusCode, len(b), err)
				}
				x := waitFor(t, r.Engine, func(x Exchange) bool { return x.Path == path && x.State == "已完成" })
				if !x.Partial || x.CanReplay || x.Size != int64(len(payload)) || x.Request.Size != x.Size ||
					!bytes.Equal(x.Request.Body, payload[:bodyLimit]) || !bytes.Equal(x.Response.Body, payload[:bodyLimit]) {
					t.Fatal(x)
				}
			}
		})
	}
}

type canceledTransport func(*http.Request) (*http.Response, error)

func (f canceledTransport) RoundTrip(req *http.Request) (*http.Response, error) { return f(req) }

func TestRequestCanceledBeforeSend(t *testing.T) {
	for _, shortBody := range []bool{true, false} {
		e := newEngine()
		e.switchMode(Config{Mode: "debug"})
		ctx, cancel := context.WithCancel(t.Context())
		cancel()
		req := httptest.NewRequestWithContext(ctx, "POST", "http://example.test/submit", strings.NewReader("data"))
		if shortBody {
			req.ContentLength++
		}
		rec := httptest.NewRecorder()
		tr := canceledTransport(func(*http.Request) (*http.Response, error) {
			t.Fatal("canceled request reached upstream")
			return nil, nil
		})
		e.proxy(flow{Transport: "TCP"}, false, e.session, tr).ServeHTTP(rec, req)
		x := waitFor(t, e, func(x Exchange) bool { return x.Path == "/submit" })
		if x.State != "请求已取消" || !strings.Contains(x.Note, "未发往上游") || rec.Body.Len() != 0 ||
			x.DeliveredCode != 0 || listFieldsOf(&x).Failure {
			t.Fatal(x)
		}
		e.switchMode(Config{Mode: "off"})
	}
}

func TestRequestCancellationDuringSend(t *testing.T) {
	for _, tc := range []struct {
		name          string
		cancel, abort bool
		err           error
	}{
		{"client", true, false, context.Canceled},
		{"reset after cancellation", true, false, io.EOF},
		{"transport", false, true, context.Canceled},
		{"deadline", false, false, context.DeadlineExceeded},
		{"network", false, false, io.ErrUnexpectedEOF},
	} {
		t.Run(tc.name, func(t *testing.T) {
			e := newEngine()
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			e.switchMode(Config{Mode: "debug"})
			defer e.switchMode(Config{Mode: "off"})
			rec := httptest.NewRecorder()
			req := httptest.NewRequestWithContext(ctx, "GET", "http://example.test/send", nil)
			tr := canceledTransport(func(*http.Request) (*http.Response, error) {
				if tc.cancel {
					cancel()
				}
				return nil, fmt.Errorf("upstream: %w", tc.err)
			})
			func() {
				defer func() {
					if p := recover(); p != nil && p != http.ErrAbortHandler || (p != nil) != tc.abort {
						t.Fatalf("unexpected abort: %v", p)
					}
				}()
				e.proxy(flow{Transport: "TCP"}, false, e.session, tr).ServeHTTP(rec, req)
			}()
			x := waitFor(t, e, func(x Exchange) bool { return x.Path == "/send" })
			if tc.cancel || tc.abort {
				if x.State != "请求已取消" || x.DeliveredCode != 0 || x.Delivered != nil ||
					rec.Body.Len() != 0 || listFieldsOf(&x).Failure || !strings.Contains(x.Note, "可能已收到") {
					t.Fatal(x)
				}
			} else if x.State != "发送失败" || x.DeliveredCode != 502 || rec.Code != 502 || !listFieldsOf(&x).Failure {
				t.Fatal(x)
			}
		})
	}
}

func TestHTTP2NegotiatesHTTP1Origin(t *testing.T) {
	var count atomic.Int32
	s := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		count.Add(1)
		if req.ProtoMajor != 1 {
			t.Error(req.Proto)
		}
		_, _ = io.WriteString(w, "legacy")
	}))
	defer s.Close()
	e := newEngine()
	e.originRoots = x509.NewCertPool()
	e.originRoots.AddCert(s.Certificate())
	e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	tr := e.transport(s.Listener.Addr().String(), 2, true)
	defer tr.CloseIdleConnections()
	req := httptest.NewRequest("POST", s.URL+"/legacy", strings.NewReader("sent once"))
	req.Proto, req.ProtoMajor, req.ProtoMinor = "HTTP/2.0", 2, 0
	rec := httptest.NewRecorder()
	e.proxy(flow{Host: req.URL.Hostname(), Transport: "TCP", ALPN: "h2"}, true, e.session, tr).ServeHTTP(rec, req)
	x := waitFor(t, e, func(x Exchange) bool { return x.State == "已完成" })
	if count.Load() != 1 || rec.Body.String() != "legacy" || x.Protocol != "HTTPS/2" || x.UpstreamProtocol != "HTTPS/1.1" {
		t.Fatal(x, count.Load())
	}
}

func TestEventStreamEviction(t *testing.T) {
	ready, finish := context.WithCancel(t.Context())
	r := multiplex(t, "HTTPS/3", http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		_, _ = io.WriteString(w, "data: first\n\n")
		w.(http.Flusher).Flush()
		select {
		case <-ready.Done():
			_, _ = io.WriteString(w, "data: second\n\n")
		case <-req.Context().Done():
		}
	}), rule("response", "/events"))
	defer finish()
	resp, err := r.client.Get(r.url + "/events")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	stream := waitFor(t, r.Engine, func(x Exchange) bool {
		return x.Application == "SSE" && x.Response != nil && string(x.Response.Body) == "data: first\n\n"
	})
	for i := 0; i < rowLimit; i++ {
		r.put(r.record(flow{}, stream.Session))
	}
	if _, ok := r.lookup(stream.ID); ok {
		t.Fatal("stream should be evicted")
	}
	finish()
	b, err := io.ReadAll(resp.Body)
	if err != nil || string(b) != "data: first\n\ndata: second\n\n" {
		t.Fatal(err, string(b))
	}
	if _, ok := r.lookup(stream.ID); ok {
		t.Fatal("end of stream resurrected evicted row")
	}
}

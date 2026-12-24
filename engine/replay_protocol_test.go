package main

import (
	"crypto/tls"
	"crypto/x509"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
)

// A replay dials the edited URL independently. Each local service speaks
// only the selected protocol and uses a certificate for the loopback IP.
func TestIndependentProtocolReplay(t *testing.T) {
	for _, tc := range []struct {
		proto, transport string
		version          quic.Version
	}{{"HTTP/2", "TCP", 0}, {"HTTPS/2", "TCP", 0}, {"HTTPS/3", "QUIC v1", quic.Version1}, {"HTTPS/3", "QUIC v2", quic.Version2}} {
		t.Run(tc.proto+"-"+tc.transport, func(t *testing.T) {
			var calls atomic.Int32
			h := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				calls.Add(1)
				b, err := io.ReadAll(r.Body)
				if err != nil || string(b) != "hello" || r.Trailer.Get("X-Checksum") != "demo" ||
					httpVersion(r.TLS != nil, r.ProtoMajor, r.ProtoMinor) != tc.proto {
					t.Errorf("upstream %s: body=%q trailers=%v err=%v", r.Proto, b, r.Trailer, err)
				}
				w.Header().Set("Trailer", "X-Result")
				_, _ = io.WriteString(w, "ok")
				w.Header().Set("X-Result", "done")
			})
			s := httptest.NewUnstartedServer(h)
			s.Config.Protocols = new(http.Protocols)
			e := newEngine()
			e.switchMode(Config{Mode: "debug"})
			defer e.switchMode(Config{Mode: "off"})
			e.originRoots = x509.NewCertPool()
			if tc.proto == "HTTP/2" {
				s.Config.Protocols.SetUnencryptedHTTP2(true)
				s.Start()
			} else {
				s.Config.Protocols.SetHTTP2(true)
				s.EnableHTTP2 = true
				s.StartTLS()
				e.originRoots.AddCert(s.Certificate())
			}
			defer s.Close()
			target := s.URL
			if tc.version != 0 {
				udp := listenUDP(t)
				quicServer := &http3.Server{
					Handler:    h,
					TLSConfig:  &tls.Config{Certificates: s.TLS.Certificates},
					QUICConfig: &quic.Config{Versions: []quic.Version{tc.version}},
				}
				defer quicServer.Close()
				go func() { _ = quicServer.Serve(udp) }()
				target = "https://" + udp.LocalAddr().String()
			}
			m := Message{URL: target + "/replay", Method: "POST", Body: []byte("hello"), Trailers: http.Header{"X-Checksum": {"demo"}}}
			parent := e.record(flow{Protocol: tc.proto, Transport: tc.transport}, e.session)
			parent.CanReplay, parent.Request = true, &m
			edited := m
			edited.Trailers = nil // UI editing should retain the original trailers.
			id, err := e.replay(parent, &edited)
			if err != nil {
				t.Fatal(err)
			}
			x := waitFor(t, e, func(x Exchange) bool { return x.ID == id && x.State != "发送中" })
			if x.Code != 200 || x.Protocol != tc.proto || x.Transport != tc.transport || x.Parent != parent.ID || x.IP != "127.0.0.1" || x.Response.Trailers.Get("X-Result") != "done" || calls.Load() != 1 {
				t.Fatal(x)
			}
			if strings.HasPrefix(tc.proto, "HTTPS/") {
				// A separate engine without the origin's test root must reject it.
				untrusted := newEngine()
				untrusted.originRoots = x509.NewCertPool()
				id, err := untrusted.replay(parent, &edited)
				if err != nil {
					t.Fatal(err)
				}
				bad := waitFor(t, untrusted, func(x Exchange) bool { return x.ID == id && x.State != "发送中" })
				if bad.Code != 0 || bad.State != "重放失败" || !strings.Contains(bad.Note, "certificate") || calls.Load() != 1 {
					t.Fatal("untrusted origin accepted or request retried", bad, calls.Load())
				}
			}
		})
	}
}

// Protocol fixtures can construct a parent without going through a socket.
// Install it in the test engine; exercise the same reference-only entry as JNI.
func (e *Engine) replay(parent Exchange, m *Message) (string, error) {
	e.mu.Lock()
	if _, ok := e.rows[parent.ID]; !ok {
		e.putLocked(parent)
	}
	row := e.rows[parent.ID]
	e.mu.Unlock()
	cmd := command{Session: parent.Session, ID: parent.ID, Rev: row.changedAt, Edit: m}
	preview, err := e.previewReplay(cmd)
	if err != nil {
		return "", err
	}
	cmd.Token = preview.Operation
	return e.replayLocal(cmd)
}

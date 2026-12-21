package main

import (
	"bufio"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"net"
	"net/http"
	"testing"
	"testing/synctest"
	"time"
)

func testAuthority(t *testing.T, target string) (*Engine, *axiomCapCA) {
	t.Helper()
	e := newEngine()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	e.signDigest = func(digest []byte) ([]byte, error) {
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
	cfg := Config{Mode: "debug", HTTPS: true, Target: target, Rules: []Rule{{Enabled: true, Path: "/local", Action: "block"}}}
	ca, err := e.captureCA(cfg, der)
	if err != nil {
		t.Fatal(err)
	}
	if ca.root.Subject.CommonName != "AxiomCapCa" {
		t.Fatalf("expected CA CommonName AxiomCapCa, got %q", ca.root.Subject.CommonName)
	}
	e.switchMode(cfg)
	return e, ca
}

func TestHTTPSForSelectedApp(t *testing.T) {
	checkHTTPS(t, "probe", "probe")
}

func TestHTTPSForAllApps(t *testing.T) {
	checkHTTPS(t, "", "other")
}

func checkHTTPS(t *testing.T, target, secondApp string) {
	t.Helper()
	e, ca := testAuthority(t, target)
	_, _, ctx := e.config()
	defer e.switchMode(Config{Mode: "off"})
	roots := x509.NewCertPool()
	roots.AddCert(ca.root)
	for _, req := range []struct{ app, host string }{
		{"probe", "api.service.test"}, {secondApp, "images.other.test"}, {secondApp, "api.service.test"},
	} {
		t.Run(req.app+"/"+req.host, func(t *testing.T) {
			host := req.host
			a, b := net.Pipe()
			defer a.Close()
			a.SetDeadline(time.Now().Add(3 * time.Second))
			go e.tcp(ctx, flow{App: req.app, IP: "127.0.0.1", Port: 443}, b, ca)
			client := tls.Client(a, &tls.Config{ServerName: host, RootCAs: roots})
			if err := client.Handshake(); err != nil {
				t.Fatal(err)
			}
			leaf := client.ConnectionState().PeerCertificates[0]
			if len(leaf.DNSNames) != 1 || leaf.DNSNames[0] != host || leaf.VerifyHostname("unrelated.test") == nil {
				t.Fatal("expected one exact SAN", leaf.DNSNames)
			}
			if _, err := fmt.Fprintf(client, "GET /local HTTP/1.1\r\nHost: %s\r\n\r\n", host); err != nil {
				t.Fatal(err)
			}
			resp, err := http.ReadResponse(bufio.NewReader(client), nil)
			if err != nil {
				t.Fatal(err)
			}
			defer resp.Body.Close()
			if resp.StatusCode != 403 {
				t.Fatal(resp.Status)
			}
			waitFor(t, e, func(x Exchange) bool {
				return x.App == req.app && x.Host == host && x.Protocol == "HTTPS/1.1" && x.DeliveredCode == 403
			})
		})
	}
	if len(ca.leaves) != 2 {
		t.Fatalf("cached %d leaves", len(ca.leaves))
	}
}

func TestHTTPSRequiresAppAndValidSNI(t *testing.T) {
	e, ca := testAuthority(t, "probe")
	cfg, _, _ := e.config()
	for _, f := range []flow{{Host: "a.test"}, {App: "other", Host: "a.test"}, {App: "probe"}, {App: "probe", Host: "*.test"}, {App: "probe", Host: "127.0.0.1"}, {App: "probe", Host: "a.test:443"}} {
		if cfg.debugHTTPS(f) {
			t.Errorf("unexpected TLS handling for %+v", f)
		}
	}
	for _, c := range []Config{{Mode: "debug"}, {Mode: "guard", HTTPS: true}, {Mode: "guard", Target: "probe", HTTPS: true}} {
		if cert, err := e.captureCA(c, ca.root.Raw); err != nil || cert != nil || c.debugHTTPS(flow{App: "probe", Host: "a.test"}) {
			t.Fatal("expected passthrough", c)
		}
	}
	cfg.Target = ""
	if cfg.debugHTTPS(flow{Host: "a.test"}) || cfg.debugHTTPS(flow{App: "other", Host: "*.test"}) {
		t.Fatal("unknown owner or invalid SNI accepted")
	}
	if _, err := e.captureCA(cfg, nil); err == nil {
		t.Fatal("missing CA accepted")
	}
}

func TestHTTPSRenewalAndExpiry(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		e, ca := testAuthority(t, "")
		if want := time.Now().AddDate(99, 0, 0); !ca.root.NotAfter.Equal(want) {
			t.Fatalf("CA expiry = %v, want %v", ca.root.NotAfter, want)
		}
		cfg, _, _ := e.config()
		hello := &tls.ClientHelloInfo{ServerName: "service.test"}
		first, err := ca.certificate(hello)
		if err != nil {
			t.Fatal(err)
		}
		if again, err := ca.certificate(hello); err != nil || first != again {
			t.Fatal("certificate not cached", err)
		}
		time.Sleep(time.Until(ca.root.NotAfter) - time.Hour)
		later, err := ca.certificate(hello)
		if err != nil || later == first || !later.Leaf.NotAfter.Equal(ca.root.NotAfter) {
			t.Fatal("bad leaf lifetime", err)
		}
		time.Sleep(time.Until(ca.root.NotAfter))
		if _, err := ca.certificate(hello); err == nil {
			t.Fatal("expired CA signed a leaf")
		}
		if _, err := e.captureCA(cfg, ca.root.Raw); err == nil {
			t.Fatal("expired CA accepted for capture")
		}
	})
}

func TestTLSHelloPreservesOtherProtocols(t *testing.T) {
	for _, test := range []struct {
		protos    []string
		wantHTTP1 bool
	}{
		{nil, true}, {[]string{"h2", "http/1.1"}, true}, {[]string{"h2"}, false}, {[]string{"mqtt"}, false},
	} {
		a, b := net.Pipe()
		deadline := time.Now().Add(2 * time.Second)
		a.SetDeadline(deadline)
		b.SetDeadline(deadline)
		done := make(chan struct{})
		go func() {
			defer close(done)
			client := tls.Client(a, &tls.Config{ServerName: "api.service.test", NextProtos: test.protos})
			_ = client.Handshake()
		}()
		ch, data := hello(b, b)
		name, http1 := ch.host, len(ch.protos) == 0 || ch.offers("http/1.1")
		header := make([]byte, 1)
		n, err := data.Read(header)
		a.Close()
		b.Close()
		<-done
		if ch.offers("h2") != (len(test.protos) > 0 && test.protos[0] == "h2") || name != "api.service.test" || http1 != test.wantHTTP1 || n != 1 || err != nil || header[0] != 22 {
			t.Fatalf("ALPN=%v name=%s http1=%t, header=%v err=%v", test.protos, name, http1, header, err)
		}
	}
}

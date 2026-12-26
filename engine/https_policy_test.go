package main

import (
	"crypto/tls"
	"crypto/x509"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func (c Config) debugHTTPS(f flow) bool { return c.httpsReason(f) == "" }

func TestHTTPSPolicyNamesAndOrder(t *testing.T) {
	p := httpsPolicy{Only: []string{"*.test.example", "ONLY.EXAMPLE."}, Exclude: []string{"no.test.example", "*.skip.test.example"}}
	if p.validate() != nil {
		t.Fatal(p)
	}
	c := Config{HTTPS: true, Mode: "debug", TLS: p}
	for host, want := range map[string]string{"ok.test.example": "", "ONLY.example": "", "no.test.example": "excluded",
		"test.example": "scope", "nottest.example": "scope", "bad.example": "scope", "ok.test.example.com": "scope", "s.skip.test.example.": "excluded", "": "sni", "127.0.0.1": "sni"} {
		if got := c.httpsReason(flow{App: "test", Host: host}); got != want {
			t.Errorf("%s got %s want %s", host, got, want)
		}
	}
	c.TLS.Bypass = true
	if c.httpsReason(flow{App: "test", Host: "ok.test.example"}) != "bypass" {
		t.Fatal("bypass all")
	}
	for _, entry := range []string{"https://example.com", "*.", "**.test", "127.0.0.1", "foo.*.test", "*.foo..test", "foo.test:443", "*"} {
		if (httpsPolicy{Only: []string{entry}}).validate() == nil {
			t.Fatal(entry)
		}
	}
}

func TestHTTPSBypassUsesUpstreamCertificate(t *testing.T) {
	e, ca := testAuthority(t, "")
	_, _, ctx := e.config()
	defer e.switchMode(Config{Mode: "off"})
	e.updateRules(Config{TLS: httpsPolicy{Exclude: []string{"example.com"}}})
	origin := httptest.NewTLSServer(http.NotFoundHandler())
	defer origin.Close()
	addr := origin.Listener.Addr().(*net.TCPAddr)
	a, b := net.Pipe()
	defer a.Close()
	a.SetDeadline(time.Now().Add(3 * time.Second))
	go e.tcp(ctx, flow{App: "test", IP: addr.IP.String(), Port: addr.Port}, b, ca)
	roots := x509.NewCertPool()
	roots.AddCert(origin.Certificate())
	client := tls.Client(a, &tls.Config{ServerName: "example.com", RootCAs: roots, VerifyConnection: func(s tls.ConnectionState) error {
		if !s.PeerCertificates[0].Equal(origin.Certificate()) {
			t.Error("wrong certificate")
		}
		return nil
	}})
	if err := client.Handshake(); err != nil {
		t.Fatal(err)
	}
	waitFor(t, e, func(x Exchange) bool { return x.TLSReason == "excluded" && x.Host == "example.com" && x.Request == nil })
	if len(ca.leaves) != 0 {
		t.Fatal("signed certificate for excluded domain")
	}
}

func TestCaptureEvictionsAreSessionSpecific(t *testing.T) {
	e := newEngine()
	for _, expected := range []int{2, 0} {
		e.switchMode(Config{Mode: "debug"})
		count := rowLimit + 2
		if expected == 0 {
			count = 1
		}
		for n := 0; n < count; n++ {
			e.put(e.record(flow{}, e.session))
		}
		e.switchMode(Config{Mode: "off"})
		if got := e.snapshot(0).(map[string]any)["CaptureDropped"]; got != expected {
			t.Fatal(got, expected)
		}
	}
}

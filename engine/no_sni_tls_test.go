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
	"crypto/x509/pkix"
	"encoding/binary"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/net/http2"
)

func startSelfSignedIPHTTPServer(t *testing.T, network, listenAddr string, ips []net.IP, dnsNames []string, h http.Handler) (string, *x509.Certificate, *atomic.Value, func()) {
	t.Helper()
	now := time.Now().UTC().Truncate(time.Second)
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(101),
		Subject:      pkix.Name{CommonName: ips[0].String()},
		IPAddresses:  ips,
		DNSNames:     dnsNames,
		NotBefore:    now.Add(-time.Hour),
		NotAfter:     now.Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		t.Fatal(err)
	}

	rawLn, err := net.Listen(network, listenAddr)
	if err != nil {
		t.Skipf("cannot listen on %s %s: %v", network, listenAddr, err)
	}
	var lastSNI atomic.Value
	lastSNI.Store("UNSET")
	tlsCfg := &tls.Config{
		Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: key, Leaf: cert}},
		NextProtos:   []string{"h2", "http/1.1"},
		MinVersion:   tls.VersionTLS12,
		GetConfigForClient: func(info *tls.ClientHelloInfo) (*tls.Config, error) {
			lastSNI.Store(info.ServerName)
			return nil, nil
		},
	}
	protos := new(http.Protocols)
	protos.SetHTTP1(true)
	protos.SetHTTP2(true)
	srv := &http.Server{Handler: h, Protocols: protos}
	tlsLn := tls.NewListener(rawLn, tlsCfg)
	go func() { _ = srv.Serve(tlsLn) }()
	return rawLn.Addr().String(), cert, &lastSNI, func() {
		_ = srv.Close()
		_ = rawLn.Close()
	}
}

func assertValidIPShadowExt(t *testing.T, leaf *x509.Certificate, macKey []byte, macGen uint64, wantTarget string, wantUpstreamDER []byte) {
	t.Helper()
	var found *pkix.Extension
	for i := range leaf.Extensions {
		if leaf.Extensions[i].Id.Equal(oidAxiomShadowExt) {
			found = &leaf.Extensions[i]
			break
		}
	}
	if found == nil {
		t.Fatal("missing AxiomShadowExt on IP MITM leaf")
	}
	if found.Critical {
		t.Fatal("AxiomShadowExt MUST be non-critical")
	}
	val := found.Value
	if len(val) < axiomShadowHeaderSize+6 || string(val[0:4]) != "AXSH" || val[4] != 1 {
		t.Fatalf("bad AxiomShadowExt header: len=%d", len(val))
	}
	flags := val[5]
	if flags&axiomShadowFlagIPTarget == 0 {
		t.Fatalf("expected axiomShadowFlagIPTarget set, got flags=0x%x", flags)
	}
	if wantUpstreamDER != nil && flags&axiomShadowFlagHasChain == 0 {
		t.Fatalf("expected axiomShadowFlagHasChain set, got flags=0x%x", flags)
	}
	if gotGen := binary.LittleEndian.Uint64(val[8:16]); gotGen != macGen {
		t.Fatalf("macGen = %d, want %d", gotGen, macGen)
	}
	tail := val[axiomShadowHeaderSize:]
	wantTag := computeAxiomShadowHMAC(
		macKey,
		leaf.RawSubjectPublicKeyInfo,
		wantTarget,
		leaf.NotBefore.Unix(),
		leaf.NotAfter.Unix(),
		macGen,
		flags,
		tail,
	)
	if !bytes.Equal(val[16:48], wantTag[:]) {
		t.Fatal("AxiomShadowExt HMAC mismatch for IP target")
	}
	if wantUpstreamDER != nil {
		if tail[0] < 1 {
			t.Fatalf("expected embedded upstream cert, count=%d", tail[0])
		}
		clen := int(binary.LittleEndian.Uint16(tail[2:4]))
		if !bytes.Equal(tail[4:4+clen], wantUpstreamDER) {
			t.Fatal("embedded upstream leaf cert mismatch")
		}
	}
}

func TestNoSNIAndIPTLSDecryptionEndToEnd(t *testing.T) {
	t.Run("pure IPv4 self-signed HTTP/1.1 with shadow extension", func(t *testing.T) {
		originAddr, originCert, lastSNI, closeOrigin := startSelfSignedIPHTTPServer(
			t, "tcp4", "127.0.0.1:0", []net.IP{net.IPv4(127, 0, 0, 1)}, nil,
			http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = fmt.Fprintf(w, "ip-ok:%s:%s", r.Host, r.URL.Path)
			}),
		)
		defer closeOrigin()
		_, portStr, _ := net.SplitHostPort(originAddr)
		var port int
		fmt.Sscanf(portStr, "%d", &port)

		e, ca := testAuthority(t, "probe")
		macKey := bytes.Repeat([]byte{0x5A}, 32)
		ca.setShadowMac(macKey, 11)
		_, _, ctx := e.config()
		defer e.switchMode(Config{Mode: "off"})

		a, b := net.Pipe()
		defer a.Close()
		_ = a.SetDeadline(time.Now().Add(5 * time.Second))
		go e.tcp(ctx, flow{App: "probe", IP: "127.0.0.1", Port: port}, b, ca)

		roots := x509.NewCertPool()
		roots.AddCert(ca.root)
		// ServerName is empty (no SNI); verify cert against CA + IP 127.0.0.1.
		client := tls.Client(a, &tls.Config{
			ServerName:         "",
			InsecureSkipVerify: true,
			NextProtos:         []string{"http/1.1"},
			VerifyConnection: func(cs tls.ConnectionState) error {
				if _, err := cs.PeerCertificates[0].Verify(x509.VerifyOptions{
					Roots:   roots,
					DNSName: "127.0.0.1",
				}); err != nil {
					return err
				}
				return nil
			},
		})
		if err := client.Handshake(); err != nil {
			t.Fatalf("no-SNI IP handshake failed: %v", err)
		}
		leaf := client.ConnectionState().PeerCertificates[0]
		if len(leaf.IPAddresses) == 0 || !leaf.IPAddresses[0].Equal(net.IPv4(127, 0, 0, 1)) {
			t.Fatalf("unexpected MITM IP SANs: %v", leaf.IPAddresses)
		}
		assertValidIPShadowExt(t, leaf, macKey, 11, "127.0.0.1", originCert.Raw)

		if _, err := fmt.Fprintf(client, "GET /ping HTTP/1.1\r\nHost: 127.0.0.1:%d\r\nConnection: close\r\n\r\n", port); err != nil {
			t.Fatal(err)
		}
		resp, err := http.ReadResponse(bufio.NewReader(client), nil)
		if err != nil {
			t.Fatal(err)
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if resp.StatusCode != 200 || string(body) != fmt.Sprintf("ip-ok:127.0.0.1:%d:/ping", port) {
			t.Fatalf("resp=%d body=%q", resp.StatusCode, string(body))
		}
		if gotSNI := lastSNI.Load().(string); gotSNI != "" {
			t.Fatalf("upstream received unexpected SNI %q", gotSNI)
		}
		x := waitFor(t, e, func(x Exchange) bool {
			return x.Protocol == "HTTPS/1.1" && x.Path == "/ping" && x.State == "已完成"
		})
		if x.Host != "127.0.0.1" || x.IP != "127.0.0.1" || x.Code != 200 {
			t.Fatalf("unexpected exchange: %+v", x.Summary)
		}
	})

	t.Run("pure IPv4 HTTP/2 with no SNI", func(t *testing.T) {
		originAddr, _, _, closeOrigin := startSelfSignedIPHTTPServer(
			t, "tcp4", "127.0.0.1:0", []net.IP{net.IPv4(127, 0, 0, 1)}, nil,
			http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = fmt.Fprintf(w, "h2:%d:%s", r.ProtoMajor, r.Host)
			}),
		)
		defer closeOrigin()
		_, portStr, _ := net.SplitHostPort(originAddr)
		var port int
		fmt.Sscanf(portStr, "%d", &port)

		e, ca := testAuthority(t, "probe")
		_, _, ctx := e.config()
		defer e.switchMode(Config{Mode: "off"})

		a, b := net.Pipe()
		defer a.Close()
		_ = a.SetDeadline(time.Now().Add(5 * time.Second))
		go e.tcp(ctx, flow{App: "probe", IP: "127.0.0.1", Port: port}, b, ca)

		roots := x509.NewCertPool()
		roots.AddCert(ca.root)
		clientConn := tls.Client(a, &tls.Config{
			ServerName: "127.0.0.1", // Go strips IP from wire SNI and verifies IP SAN
			RootCAs:    roots,
			NextProtos: []string{"h2"},
		})
		if err := clientConn.Handshake(); err != nil {
			t.Fatalf("h2 IP handshake failed: %v", err)
		}
		h2tr := &http2.Transport{}
		cc, err := h2tr.NewClientConn(clientConn)
		if err != nil {
			t.Fatal(err)
		}
		defer cc.Close()
		req, _ := http.NewRequest("GET", fmt.Sprintf("https://127.0.0.1:%d/h2", port), nil)
		resp, err := cc.RoundTrip(req)
		if err != nil {
			t.Fatal(err)
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if resp.StatusCode != 200 || !strings.HasPrefix(string(body), "h2:2:127.0.0.1") {
			t.Fatalf("resp=%d body=%q", resp.StatusCode, string(body))
		}
		x := waitFor(t, e, func(x Exchange) bool {
			return x.Protocol == "HTTPS/2" && x.Path == "/h2" && x.State == "已完成"
		})
		if x.Host != "127.0.0.1" || x.Code != 200 {
			t.Fatalf("unexpected h2 exchange: %+v", x.Summary)
		}
	})

	t.Run("HTTPDNS no-SNI copies upstream DNS SANs and forwards domain Host", func(t *testing.T) {
		originAddr, originCert, lastSNI, closeOrigin := startSelfSignedIPHTTPServer(
			t, "tcp4", "127.0.0.1:0",
			[]net.IP{net.IPv4(127, 0, 0, 1)},
			[]string{"*.httpdns.test", "edge.httpdns.test"},
			http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = fmt.Fprintf(w, "httpdns:%s:%s", r.Host, r.URL.Path)
			}),
		)
		defer closeOrigin()
		_, portStr, _ := net.SplitHostPort(originAddr)
		var port int
		fmt.Sscanf(portStr, "%d", &port)

		e, ca := testAuthority(t, "probe")
		macKey := bytes.Repeat([]byte{0x77}, 32)
		ca.setShadowMac(macKey, 15)
		_, _, ctx := e.config()
		defer e.switchMode(Config{Mode: "off"})

		a, b := net.Pipe()
		defer a.Close()
		_ = a.SetDeadline(time.Now().Add(5 * time.Second))
		go e.tcp(ctx, flow{App: "probe", IP: "127.0.0.1", Port: port}, b, ca)

		roots := x509.NewCertPool()
		roots.AddCert(ca.root)
		// No SNI on wire, yet client verifies api.httpdns.test against the MITM leaf's copied SAN!
		client := tls.Client(a, &tls.Config{
			ServerName:         "",
			InsecureSkipVerify: true,
			NextProtos:         []string{"http/1.1"},
			VerifyConnection: func(cs tls.ConnectionState) error {
				_, err := cs.PeerCertificates[0].Verify(x509.VerifyOptions{
					Roots:   roots,
					DNSName: "api.httpdns.test",
				})
				return err
			},
		})
		if err := client.Handshake(); err != nil {
			t.Fatalf("HTTPDNS no-SNI handshake failed: %v", err)
		}
		leaf := client.ConnectionState().PeerCertificates[0]
		assertValidIPShadowExt(t, leaf, macKey, 15, "127.0.0.1", originCert.Raw)

		if _, err := fmt.Fprint(client, "GET /feed HTTP/1.1\r\nHost: api.httpdns.test\r\nConnection: close\r\n\r\n"); err != nil {
			t.Fatal(err)
		}
		resp, err := http.ReadResponse(bufio.NewReader(client), nil)
		if err != nil {
			t.Fatal(err)
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if resp.StatusCode != 200 || string(body) != "httpdns:api.httpdns.test:/feed" {
			t.Fatalf("resp=%d body=%q", resp.StatusCode, string(body))
		}
		if gotSNI := lastSNI.Load().(string); gotSNI != "" {
			t.Fatalf("upstream should receive empty SNI, got %q", gotSNI)
		}
		x := waitFor(t, e, func(x Exchange) bool {
			return x.Protocol == "HTTPS/1.1" && x.Path == "/feed" && x.State == "已完成"
		})
		if x.Host != "api.httpdns.test" || x.IP != "127.0.0.1" || x.Code != 200 {
			t.Fatalf("unexpected HTTPDNS exchange: %+v", x.Summary)
		}
	})

	t.Run("IPv6 no-SNI self-signed HTTPS with shadow extension", func(t *testing.T) {
		originAddr, originCert, _, closeOrigin := startSelfSignedIPHTTPServer(
			t, "tcp6", "[::1]:0", []net.IP{net.IPv6loopback}, nil,
			http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				_, _ = fmt.Fprintf(w, "v6-ok:%s", r.URL.Path)
			}),
		)
		defer closeOrigin()
		_, portStr, _ := net.SplitHostPort(originAddr)
		var port int
		fmt.Sscanf(portStr, "%d", &port)

		e, ca := testAuthority(t, "probe")
		macKey := bytes.Repeat([]byte{0x33}, 32)
		ca.setShadowMac(macKey, 19)
		_, _, ctx := e.config()
		defer e.switchMode(Config{Mode: "off"})

		a, b := net.Pipe()
		defer a.Close()
		_ = a.SetDeadline(time.Now().Add(5 * time.Second))
		go e.tcp(ctx, flow{App: "probe", IP: "::1", Port: port}, b, ca)

		roots := x509.NewCertPool()
		roots.AddCert(ca.root)
		client := tls.Client(a, &tls.Config{
			ServerName: "::1",
			RootCAs:    roots,
			NextProtos: []string{"http/1.1"},
		})
		if err := client.Handshake(); err != nil {
			t.Fatalf("IPv6 no-SNI handshake failed: %v", err)
		}
		leaf := client.ConnectionState().PeerCertificates[0]
		if len(leaf.IPAddresses) == 0 || !leaf.IPAddresses[0].Equal(net.IPv6loopback) {
			t.Fatalf("unexpected IPv6 SANs: %v", leaf.IPAddresses)
		}
		assertValidIPShadowExt(t, leaf, macKey, 19, "::1", originCert.Raw)

		if _, err := fmt.Fprintf(client, "GET /v6 HTTP/1.1\r\nHost: [::1]:%d\r\nConnection: close\r\n\r\n", port); err != nil {
			t.Fatal(err)
		}
		resp, err := http.ReadResponse(bufio.NewReader(client), nil)
		if err != nil {
			t.Fatal(err)
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if resp.StatusCode != 200 || string(body) != "v6-ok:/v6" {
			t.Fatalf("resp=%d body=%q", resp.StatusCode, string(body))
		}
		x := waitFor(t, e, func(x Exchange) bool {
			return x.Protocol == "HTTPS/1.1" && x.Path == "/v6" && x.State == "已完成"
		})
		if x.Host != "::1" || x.IP != "::1" || x.Code != 200 {
			t.Fatalf("unexpected IPv6 exchange: %+v", x.Summary)
		}
	})

	t.Run("certificateForFlow accepts IP-literal SNI", func(t *testing.T) {
		_, ca := testAuthority(t, "")
		macKey := bytes.Repeat([]byte{0x99}, 32)
		ca.setShadowMac(macKey, 23)
		cert, err := ca.certificateForFlow(context.Background(), "", &tls.ClientHelloInfo{ServerName: "192.0.2.55"}, false)
		if err != nil {
			t.Fatal(err)
		}
		if len(cert.Leaf.IPAddresses) != 1 || !cert.Leaf.IPAddresses[0].Equal(net.IPv4(192, 0, 2, 55)) {
			t.Fatalf("unexpected IP SANs: %v", cert.Leaf.IPAddresses)
		}
		assertValidIPShadowExt(t, cert.Leaf, macKey, 23, "192.0.2.55", nil)
	})
}

package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
)

func TestAutoBypassDefaultAndLegacyJSON(t *testing.T) {
	if !(httpsPolicy{}).autoBypassEnabled() {
		t.Fatal("zero-value httpsPolicy must default AutoBypass to true")
	}
	var legacy httpsPolicy
	if err := json.Unmarshal([]byte(`{"Bypass":false,"Only":[],"Exclude":[]}`), &legacy); err != nil {
		t.Fatal(err)
	}
	if !legacy.autoBypassEnabled() {
		t.Fatal("legacy httpsPolicy JSON without AutoBypass must default to true")
	}
	var disabled httpsPolicy
	if err := json.Unmarshal([]byte(`{"Bypass":false,"AutoBypass":false,"Only":[],"Exclude":[]}`), &disabled); err != nil {
		t.Fatal(err)
	}
	if disabled.autoBypassEnabled() {
		t.Fatal("explicit AutoBypass=false must disable auto bypass")
	}

	w := importDomains(map[string]string{
		"httpsPolicy": `{"Bypass":false,"Only":["*.example.test"],"Exclude":[]}`,
	}, nil)
	saved := w.slot("https").saved.HTTPS
	if saved == nil || saved.AutoBypass == nil || !*saved.AutoBypass {
		t.Fatalf("importDomains must normalize missing AutoBypass to true, got %+v", saved)
	}
	raw, err := json.Marshal(saved)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(raw), `"AutoBypass":true`) {
		t.Fatalf("normalized savedHTTPS must serialize AutoBypass, got %s", raw)
	}

	wOff := importDomains(map[string]string{
		"httpsPolicy": `{"Bypass":false,"AutoBypass":false,"Only":[],"Exclude":[]}`,
	}, nil)
	if wOff.slot("https").saved.HTTPS.AutoBypass == nil || *wOff.slot("https").saved.HTTPS.AutoBypass {
		t.Fatalf("importDomains must preserve AutoBypass=false, got %+v", wOff.slot("https").saved.HTTPS)
	}

	// Remote preview: omitting AutoBypass on an unchanged policy is a no-op;
	// changing AutoBypass to false is accepted and persisted.
	d := setupWorkspace(t)
	web := d.pair("web")
	var view configView
	d.post(web, "config_get", `{"domain":"https"}`, 200, &view)
	if view.Config.HTTPS == nil || view.Config.HTTPS.AutoBypass == nil || !*view.Config.HTTPS.AutoBypass {
		t.Fatalf("config_get https missing normalized AutoBypass=true: %+v", view.Config.HTTPS)
	}
	d.post(web, "config_preview", fmt.Sprintf(`{"domain":"https","expectedRevision":%q,"patch":{"httpsPolicy":{"Bypass":false,"Only":[],"Exclude":[]}}}`, view.Saved), 400, nil)
	d.post(web, "config_preview", fmt.Sprintf(`{"domain":"https","expectedRevision":%q,"patch":{"httpsPolicy":{"Bypass":false,"AutoBypass":false,"Only":[],"Exclude":[]}}}`, view.Saved), 200, &view)
	if view.Change == nil || view.Change.Patch.HTTPS == nil || view.Change.Patch.HTTPS.AutoBypass == nil || *view.Change.Patch.HTTPS.AutoBypass {
		t.Fatalf("expected AutoBypass=false in preview patch, got %+v", view.Change)
	}
}

func captureClientHelloRaw(t *testing.T, cfg *tls.Config) []byte {
	t.Helper()
	a, b := net.Pipe()
	done := make(chan []byte, 1)
	go func() {
		defer b.Close()
		buf := make([]byte, 8192)
		n, _ := b.Read(buf)
		done <- append([]byte(nil), buf[:n]...)
	}()
	c := tls.Client(a, cfg)
	_ = c.SetDeadline(time.Now().Add(time.Second))
	_ = c.Handshake()
	_ = c.Close()
	raw := <-done
	if len(raw) < 40 {
		t.Fatalf("failed to capture ClientHello (len=%d)", len(raw))
	}
	return raw
}

func buildSyntheticClientHelloRecord(sni string, randomByte byte, sessionID []byte, ciphers []uint16, extraExts []rawTLSExt) []byte {
	var body []byte
	body = append(body, 0x03, 0x03) // legacy_version TLS 1.2
	body = append(body, bytes.Repeat([]byte{randomByte}, 32)...)
	body = append(body, byte(len(sessionID)))
	body = append(body, sessionID...)

	var cs []byte
	for _, c := range ciphers {
		cs = binary.BigEndian.AppendUint16(cs, c)
	}
	body = binary.BigEndian.AppendUint16(body, uint16(len(cs)))
	body = append(body, cs...)
	body = append(body, 1, 0) // compression methods: null

	var exts []byte
	appendExt := func(id uint16, data []byte) {
		exts = binary.BigEndian.AppendUint16(exts, id)
		exts = binary.BigEndian.AppendUint16(exts, uint16(len(data)))
		exts = append(exts, data...)
	}
	if sni != "" {
		var sniData []byte
		entryLen := 1 + 2 + len(sni)
		sniData = binary.BigEndian.AppendUint16(sniData, uint16(entryLen))
		sniData = append(sniData, 0)
		sniData = binary.BigEndian.AppendUint16(sniData, uint16(len(sni)))
		sniData = append(sniData, sni...)
		appendExt(extServerName, sniData)
	}
	for _, e := range extraExts {
		appendExt(e.id, e.data)
	}
	body = binary.BigEndian.AppendUint16(body, uint16(len(exts)))
	body = append(body, exts...)

	hs := make([]byte, 4+len(body))
	hs[0] = tlsHandshakeClientHello
	hs[1] = byte(len(body) >> 16)
	hs[2] = byte(len(body) >> 8)
	hs[3] = byte(len(body))
	copy(hs[4:], body)

	rec := make([]byte, 5+len(hs))
	rec[0] = tlsRecordTypeHandshake
	rec[1], rec[2] = 0x03, 0x01
	binary.BigEndian.PutUint16(rec[3:5], uint16(len(hs)))
	copy(rec[5:], hs)
	return rec
}

func TestClientHelloFingerprintStabilityAndDistinction(t *testing.T) {
	rawA1 := captureClientHelloRaw(t, &tls.Config{
		ServerName:         "a.example.test",
		NextProtos:         []string{"h2", "http/1.1"},
		InsecureSkipVerify: true,
	})
	rawA2 := captureClientHelloRaw(t, &tls.Config{
		ServerName:         "b.example.test",
		NextProtos:         []string{"h2", "http/1.1"},
		InsecureSkipVerify: true,
	})
	fpA1 := clientHelloFingerprint(rawA1)
	fpA2 := clientHelloFingerprint(rawA2)
	if len(fpA1) != 32 || fpA1 != fpA2 {
		t.Fatalf("expected stable 32-hex fingerprint across SNIs, got %q vs %q", fpA1, fpA2)
	}

	rawB := captureClientHelloRaw(t, &tls.Config{
		ServerName:         "a.example.test",
		MinVersion:         tls.VersionTLS12,
		MaxVersion:         tls.VersionTLS12,
		CipherSuites:       []uint16{tls.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256},
		InsecureSkipVerify: true,
	})
	fpB := clientHelloFingerprint(rawB)
	if fpB == "" || fpB == fpA1 {
		t.Fatalf("expected distinct fingerprint for different TLS stack, got fpA=%q fpB=%q", fpA1, fpB)
	}

	// Volatile extensions (SNI, padding, ticket, key_share, PSK, ECH, GREASE)
	// and per-connection Random/SessionID must not alter the fingerprint.
	ciphers1 := []uint16{0x0a0a, tls.TLS_AES_128_GCM_SHA256, tls.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256}
	ciphers2 := []uint16{0x2a2a, tls.TLS_AES_128_GCM_SHA256, tls.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256}
	sv1 := []byte{4, 0x1a, 0x1a, 0x03, 0x04}
	sv2 := []byte{4, 0x4a, 0x4a, 0x03, 0x04}
	alpn := []byte{0, 3, 2, 'h', '2'}
	syn1 := buildSyntheticClientHelloRecord("one.test", 0x11, []byte{1, 2, 3, 4}, ciphers1, []rawTLSExt{
		{id: 0x0a0a, data: nil},
		{id: extSupportedVersions, data: sv1},
		{id: extALPN, data: alpn},
		{id: extPadding, data: make([]byte, 16)},
		{id: extSessionTicket, data: []byte{9, 8, 7}},
		{id: extKeyShare, data: []byte{0, 0}},
		{id: extPreSharedKey, data: []byte{1, 2}},
		{id: extEncryptedClientHello, data: []byte{3, 4}},
	})
	syn2 := buildSyntheticClientHelloRecord("two.test", 0x99, []byte{5, 6}, ciphers2, []rawTLSExt{
		{id: 0x7a7a, data: []byte{0}},
		{id: extSupportedVersions, data: sv2},
		{id: extALPN, data: alpn},
		{id: extPadding, data: make([]byte, 64)},
	})
	if fp1, fp2 := clientHelloFingerprint(syn1), clientHelloFingerprint(syn2); fp1 == "" || fp1 != fp2 {
		t.Fatalf("volatile fields altered fingerprint: %q vs %q", fp1, fp2)
	}

	if got := clientHelloFingerprint([]byte("not-a-tls-hello")); got != "" {
		t.Fatalf("unparseable hello must return empty fingerprint, got %q", got)
	}
}

func TestIsCertRejectionAlert(t *testing.T) {
	for _, code := range certRejectionAlerts {
		if !isCertRejectionAlert(code) {
			t.Errorf("expected alert %d (%s) to match", code, code)
		}
		wrappedOp := &net.OpError{Op: "remote error", Err: errors.New(code.Error())}
		if !isCertRejectionAlert(wrappedOp) {
			t.Errorf("expected net.OpError remote %s to match", code)
		}
		wrappedText := fmt.Errorf("handshake failed: remote error: %s", code.Error())
		if !isCertRejectionAlert(wrappedText) {
			t.Errorf("expected text-wrapped remote %s to match", code)
		}
	}

	nonCert := []error{
		nil,
		io.EOF,
		io.ErrUnexpectedEOF,
		&net.OpError{Op: "read", Err: syscall.ECONNRESET},
		&net.OpError{Op: "write", Err: syscall.EPIPE},
		context.Canceled,
		context.DeadlineExceeded,
		tls.AlertError(0),   // close_notify
		tls.AlertError(40),  // handshake_failure
		tls.AlertError(70),  // protocol_version
		tls.AlertError(120), // no_application_protocol
		&net.OpError{Op: "remote error", Err: errors.New("tls: handshake failure")},
		&net.OpError{Op: "remote error", Err: errors.New("tls: protocol version not supported")},
		&net.OpError{Op: "remote error", Err: errors.New("tls: no application protocol")},
	}
	for _, err := range nonCert {
		if isCertRejectionAlert(err) {
			t.Errorf("expected non-cert error %v NOT to trigger auto-bypass", err)
		}
	}
}

func makeMultiHostOrigin(t *testing.T, hosts []string, body string) (*httptest.Server, *x509.CertPool) {
	t.Helper()
	_, srvCA := testAuthority(t, "origin-server")
	certs := make(map[string]*tls.Certificate, len(hosts))
	for _, h := range hosts {
		cert, err := srvCA.certificate(&tls.ClientHelloInfo{ServerName: h})
		if err != nil {
			t.Fatal(err)
		}
		certs[domain(h)] = cert
	}
	srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = io.WriteString(w, body)
	}))
	srv.TLS = &tls.Config{
		MinVersion: tls.VersionTLS12,
		GetCertificate: func(h *tls.ClientHelloInfo) (*tls.Certificate, error) {
			if c := certs[domain(h.ServerName)]; c != nil {
				return c, nil
			}
			return srvCA.certificate(h)
		},
	}
	srv.StartTLS()
	t.Cleanup(srv.Close)
	roots := x509.NewCertPool()
	roots.AddCert(srvCA.root)
	return srv, roots
}

func dialEngineTLSHTTP(t *testing.T, e *Engine, ca *axiomCapCA, originAddr *net.TCPAddr, app string, tlsCfg *tls.Config) (string, string, error) {
	t.Helper()
	_, _, ctx := e.config()
	a, b := net.Pipe()
	t.Cleanup(func() { _ = a.Close(); _ = b.Close() })
	cid := uid()
	go e.tcp(ctx, flow{
		App:        app,
		IP:         originAddr.IP.String(),
		Port:       443,
		Connection: cid,
		Source:     "Root 透明代理",
		upstream:   &proxyUpstream{target: originAddr.String()},
	}, b, ca)

	tr := &http.Transport{
		DisableKeepAlives: true,
		DialTLSContext: func(dctx context.Context, _, _ string) (net.Conn, error) {
			_ = a.SetDeadline(time.Now().Add(4 * time.Second))
			c := tls.Client(a, tlsCfg.Clone())
			if err := c.HandshakeContext(dctx); err != nil {
				_ = a.Close()
				return nil, err
			}
			_ = a.SetDeadline(time.Now().Add(4 * time.Second))
			return c, nil
		},
	}
	defer tr.CloseIdleConnections()
	req, err := http.NewRequestWithContext(t.Context(), http.MethodGet, "https://"+tlsCfg.ServerName+"/ok", nil)
	if err != nil {
		return cid, "", err
	}
	resp, err := (&http.Client{Transport: tr, Timeout: 4 * time.Second}).Do(req)
	if err != nil {
		return cid, "", err
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	return cid, string(raw), err
}

func TestTLSAutoBypassSingleHostReconnect(t *testing.T) {
	const host = "pin.example.test"
	origin, originRoots := makeMultiHostOrigin(t, []string{host}, "from-origin")
	originAddr := origin.Listener.Addr().(*net.TCPAddr)

	e, ca := testAuthority(t, "com.example.app")
	defer e.switchMode(Config{Mode: "off"})
	e.originRoots = originRoots

	// Client trusts ONLY the real origin cert (rejects AxiomCap's MITM CA).
	untrustedCfg := &tls.Config{
		ServerName: host,
		RootCAs:    originRoots,
		NextProtos: []string{"http/1.1"},
		MinVersion: tls.VersionTLS12,
	}

	// 1st attempt: MITM fails with cert rejection alert.
	cid1, _, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.app", untrustedCfg)
	if err == nil {
		t.Fatal("expected first attempt to fail when client rejects MITM CA")
	}
	row1 := waitFor(t, e, func(x Exchange) bool { return x.Connection == cid1 && x.State == "握手失败" })
	if row1.TLSReason != "handshake" {
		t.Fatalf("attempt 1 got reason=%q, want handshake", row1.TLSReason)
	}

	// 2nd attempt: reconnect with same TLS stack automatically downgrades to auto_bypass passthrough.
	cid2, body, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.app", untrustedCfg)
	if err != nil {
		t.Fatalf("expected second attempt to succeed via auto_bypass, got err: %v", err)
	}
	if body != "from-origin" {
		t.Fatalf("got body %q, want from-origin", body)
	}
	row2 := waitFor(t, e, func(x Exchange) bool { return x.Connection == cid2 && x.TLSReason == "auto_bypass" })
	if row2.Protocol != "TLS" || row2.Request != nil {
		t.Fatalf("auto_bypass record must remain opaque TLS without HTTP parsing: %+v", row2.Summary)
	}
}

func TestTLSAutoBypassMultiStackSameHostNoCollateralDamage(t *testing.T) {
	const host = "down.pandora.qq.com"
	origin, originRoots := makeMultiHostOrigin(t, []string{host}, "hello-pandora")
	originAddr := origin.Listener.Addr().(*net.TCPAddr)

	e, ca := testAuthority(t, "com.tencent.nrc")
	defer e.switchMode(Config{Mode: "off"})
	e.originRoots = originRoots

	caRoots := x509.NewCertPool()
	caRoots.AddCert(ca.root)

	// Client B mimics libUE4.so (TLS 1.2 only, narrower cipher list, no ALPN, rejects proxy CA).
	clientB := &tls.Config{
		ServerName:   host,
		RootCAs:      originRoots,
		MinVersion:   tls.VersionTLS12,
		MaxVersion:   tls.VersionTLS12,
		CipherSuites: []uint16{tls.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256, tls.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256},
	}
	// Client A mimics PixUI (TLS 1.3 + ALPN http/1.1, trusts proxy CA).
	clientA := &tls.Config{
		ServerName: host,
		RootCAs:    caRoots,
		MinVersion: tls.VersionTLS12,
		MaxVersion: tls.VersionTLS13,
		NextProtos: []string{"http/1.1"},
	}

	// Client B fails first on down.pandora.qq.com.
	cidB1, _, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.tencent.nrc", clientB)
	if err == nil {
		t.Fatal("expected Client B first attempt to fail")
	}
	waitFor(t, e, func(x Exchange) bool { return x.Connection == cidB1 && x.TLSReason == "handshake" })

	// Client A hits the SAME domain and must STILL be MITM-decrypted.
	cidA1, bodyA1, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.tencent.nrc", clientA)
	if err != nil || bodyA1 != "hello-pandora" {
		t.Fatalf("Client A failed: body=%q err=%v", bodyA1, err)
	}
	rowA1 := waitFor(t, e, func(x Exchange) bool { return x.Connection == cidA1 && x.State == "已完成" })
	if rowA1.TLSReason != "" || rowA1.Protocol != "HTTPS/1.1" || rowA1.Request == nil || rowA1.Response == nil {
		t.Fatalf("Client A must be decrypted, got %+v", rowA1.Summary)
	}

	// Client B reconnects to down.pandora.qq.com and gets auto_bypass passthrough.
	cidB2, bodyB2, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.tencent.nrc", clientB)
	if err != nil || bodyB2 != "hello-pandora" {
		t.Fatalf("Client B reconnect failed: body=%q err=%v", bodyB2, err)
	}
	waitFor(t, e, func(x Exchange) bool { return x.Connection == cidB2 && x.TLSReason == "auto_bypass" })

	// Client A continues to decrypt cleanly on down.pandora.qq.com.
	cidA2, bodyA2, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.tencent.nrc", clientA)
	if err != nil || bodyA2 != "hello-pandora" {
		t.Fatalf("Client A second attempt failed: body=%q err=%v", bodyA2, err)
	}
	rowA2 := waitFor(t, e, func(x Exchange) bool { return x.Connection == cidA2 && x.State == "已完成" })
	if rowA2.TLSReason != "" || rowA2.Request == nil {
		t.Fatalf("Client A must remain decrypted after Client B auto-bypass, got %+v", rowA2.Summary)
	}
}

func TestTLSAutoBypassLevel2StackPromotionAndPinningProtection(t *testing.T) {
	staticHosts := []string{"s1.example.test", "s2.example.test", "s3.example.test", "s4.example.test"}
	sharedHosts := []string{"ok.example.test", "p1.example.test", "p2.example.test", "p3.example.test", "normal4.example.test"}
	allHosts := append(append([]string(nil), staticHosts...), sharedHosts...)

	origin, originRoots := makeMultiHostOrigin(t, allHosts, "ok-body")
	originAddr := origin.Listener.Addr().(*net.TCPAddr)

	e, ca := testAuthority(t, "com.example.game")
	defer e.switchMode(Config{Mode: "off"})
	e.originRoots = originRoots

	caRoots := x509.NewCertPool()
	caRoots.AddCert(ca.root)

	// Static TLS stack (FP_STATIC): rejects proxy CA on 3 distinct hosts with 0 successes.
	makeStaticCfg := func(host string) *tls.Config {
		return &tls.Config{
			ServerName:   host,
			RootCAs:      originRoots,
			MinVersion:   tls.VersionTLS12,
			MaxVersion:   tls.VersionTLS12,
			CipherSuites: []uint16{tls.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384, tls.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384},
		}
	}
	for _, h := range staticHosts[:3] {
		cid, _, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.game", makeStaticCfg(h))
		if err == nil {
			t.Fatalf("expected static stack to reject proxy CA on %s", h)
		}
		waitFor(t, e, func(x Exchange) bool { return x.Connection == cid && x.TLSReason == "handshake" })
	}

	// 4th brand-new host on FP_STATIC must auto-bypass immediately on the FIRST connection.
	cid4, body4, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.game", makeStaticCfg(staticHosts[3]))
	if err != nil || body4 != "ok-body" {
		t.Fatalf("expected Level 2 stack promotion on 4th host, got body=%q err=%v", body4, err)
	}
	waitFor(t, e, func(x Exchange) bool { return x.Connection == cid4 && x.Host == staticHosts[3] && x.TLSReason == "auto_bypass" })

	// Shared TLS stack (FP_SHARED): succeeds once on ok.example.test, then rejects 3 pinned hosts.
	makeSharedCfg := func(host string, roots *x509.CertPool) *tls.Config {
		return &tls.Config{
			ServerName: host,
			RootCAs:    roots,
			MinVersion: tls.VersionTLS12,
			MaxVersion: tls.VersionTLS13,
			NextProtos: []string{"http/1.1"},
		}
	}
	cidOK, bodyOK, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.game", makeSharedCfg("ok.example.test", caRoots))
	if err != nil || bodyOK != "ok-body" {
		t.Fatalf("shared stack ok.example.test failed: %v", err)
	}
	waitFor(t, e, func(x Exchange) bool { return x.Connection == cidOK && x.State == "已完成" })

	for _, h := range []string{"p1.example.test", "p2.example.test", "p3.example.test"} {
		cid, _, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.game", makeSharedCfg(h, originRoots))
		if err == nil {
			t.Fatalf("expected pinned host %s to reject proxy CA", h)
		}
		waitFor(t, e, func(x Exchange) bool { return x.Connection == cid && x.TLSReason == "handshake" })
	}

	// Shared stack must NOT be promoted to Level 2: 4th normal host is still decrypted.
	cidNorm, bodyNorm, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.game", makeSharedCfg("normal4.example.test", caRoots))
	if err != nil || bodyNorm != "ok-body" {
		t.Fatalf("shared stack normal4.example.test failed: body=%q err=%v", bodyNorm, err)
	}
	rowNorm := waitFor(t, e, func(x Exchange) bool { return x.Connection == cidNorm && x.State == "已完成" })
	if rowNorm.TLSReason != "" || rowNorm.Request == nil {
		t.Fatalf("shared stack must NOT promote to Level 2, got %+v", rowNorm.Summary)
	}

	// Previously pinned host p1.example.test STILL matches Level 1 auto_bypass.
	cidPinRetry, bodyPinRetry, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.game", makeSharedCfg("p1.example.test", originRoots))
	if err != nil || bodyPinRetry != "ok-body" {
		t.Fatalf("pinned host p1.example.test reconnect failed: body=%q err=%v", bodyPinRetry, err)
	}
	waitFor(t, e, func(x Exchange) bool { return x.Connection == cidPinRetry && x.TLSReason == "auto_bypass" })

	// Empty fingerprint ("") only matches Level 1 and never triggers Level 2 promotion.
	var tr tlsAutoBypassTracker
	for _, h := range []string{"e1.test", "e2.test", "e3.test", "e4.test"} {
		tr.recordCertReject("s1", "app", h, "", tlsAlertUnknownCA)
	}
	if !tr.shouldBypass("s1", "app", "e1.test", "") {
		t.Fatal("empty fingerprint must still match Level 1 for failed host")
	}
	if tr.shouldBypass("s1", "app", "e5.test", "") {
		t.Fatal("empty fingerprint must never promote to Level 2 for unseen host")
	}
}

func TestTLSAutoBypassNonCertErrorsDoNotTrigger(t *testing.T) {
	// 1. Bare client EOF must not populate auto-bypass.
	const eofHost = "eof.example.test"
	origin, originRoots := makeMultiHostOrigin(t, []string{eofHost}, "ok-eof")
	originAddr := origin.Listener.Addr().(*net.TCPAddr)

	e, ca := testAuthority(t, "com.example.eof")
	defer e.switchMode(Config{Mode: "off"})
	e.originRoots = originRoots
	_, _, ctx := e.config()

	caRoots := x509.NewCertPool()
	caRoots.AddCert(ca.root)

	clientConn, serverConn := net.Pipe()
	eofCID := uid()
	go e.tcp(ctx, flow{App: "com.example.eof", IP: originAddr.IP.String(), Port: originAddr.Port, Connection: eofCID, Source: "Root 透明代理"}, serverConn, ca)
	helloRaw := buildMinimalClientHello(t, eofHost, []string{"http/1.1"})
	if _, err := clientConn.Write(helloRaw); err != nil {
		t.Fatal(err)
	}
	_ = clientConn.SetReadDeadline(time.Now().Add(3 * time.Second))
	_, _ = clientConn.Read(make([]byte, 8192))
	_ = clientConn.Close()
	waitFor(t, e, func(x Exchange) bool { return x.Connection == eofCID && x.State == "握手失败" })

	// Next connection with the same stack must still attempt MITM (not auto_bypass).
	cid2, body2, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.eof", &tls.Config{
		ServerName: eofHost,
		RootCAs:    caRoots,
		NextProtos: []string{"http/1.1"},
	})
	if err != nil || body2 != "ok-eof" {
		t.Fatalf("expected MITM after bare EOF, got body=%q err=%v", body2, err)
	}
	row2 := waitFor(t, e, func(x Exchange) bool { return x.Connection == cid2 && x.State == "已完成" })
	if row2.TLSReason != "" || row2.Request == nil {
		t.Fatalf("bare EOF must not trigger auto_bypass, got %+v", row2.Summary)
	}

	// 2. Upstream preconnect timeout (preconnectDialErr != nil) must not trigger auto-bypass
	// even if the client rejects the fallback certificate with a TLS alert.
	prevTimeout := tlsHandshakeTimeout
	tlsHandshakeTimeout = 150 * time.Millisecond
	t.Cleanup(func() { tlsHandshakeTimeout = prevTimeout })

	blackholeLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	var held []net.Conn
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
			held = append(held, c)
			heldMu.Unlock()
		}
	}()
	t.Cleanup(func() {
		stopBlackhole.Store(true)
		_ = blackholeLn.Close()
		heldMu.Lock()
		for _, c := range held {
			_ = c.Close()
		}
		heldMu.Unlock()
	})

	macKey := bytes.Repeat([]byte{0x77}, 32)
	e2, ca2, _ := newHardeningEngineWithCA(t, Config{
		Mode:        "debug",
		Backend:     "tproxy",
		HTTPS:       true,
		UnpinMacKey: macKey,
		UnpinMacGen: 31,
	})
	frontAddr := startNoALPNMITMFront(t, e2, ca2, blackholeLn.Addr().String(), "com.example.timeout")

	_, otherCA := testAuthority(t, "other")
	wrongRoots := x509.NewCertPool()
	wrongRoots.AddCert(otherCA.root)

	rawConn, err := net.DialTimeout("tcp4", frontAddr, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	_ = rawConn.SetDeadline(time.Now().Add(3 * time.Second))
	alertTLS := tls.Client(rawConn, &tls.Config{
		ServerName: "blackhole-alert.example.test",
		RootCAs:    wrongRoots,
		NextProtos: []string{"http/1.1"},
	})
	if err := alertTLS.Handshake(); err == nil {
		t.Fatal("expected handshake failure")
	}
	_ = alertTLS.Close()
	waitFor(t, e2, func(x Exchange) bool { return x.Host == "blackhole-alert.example.test" && x.TLSReason == "handshake" })

	_, sess2, _ := e2.config()
	fp := clientHelloFingerprint(captureClientHelloRaw(t, &tls.Config{
		ServerName:         "blackhole-alert.example.test",
		NextProtos:         []string{"http/1.1"},
		InsecureSkipVerify: true,
	}))
	if e2.autoBypass.shouldBypass(sess2, "com.example.timeout", "blackhole-alert.example.test", fp) {
		t.Fatal("upstream preconnect failure must not record auto-bypass entry")
	}
}

func TestTLSAutoBypassToggleOffAndCacheResets(t *testing.T) {
	const host = "reset.example.test"
	origin, originRoots := makeMultiHostOrigin(t, []string{host}, "origin-reset")
	originAddr := origin.Listener.Addr().(*net.TCPAddr)

	e, ca := testAuthority(t, "com.example.reset")
	defer e.switchMode(Config{Mode: "off"})
	e.originRoots = originRoots

	untrustedCfg := &tls.Config{
		ServerName: host,
		RootCAs:    originRoots,
		NextProtos: []string{"http/1.1"},
		MinVersion: tls.VersionTLS12,
	}

	// 1. AutoBypass = false: repeated cert rejections must always stay 握手失败.
	e.updateRules(Config{TLS: httpsPolicy{AutoBypass: new(false)}})
	for attempt := range 2 {
		cid, _, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.reset", untrustedCfg)
		if err == nil {
			t.Fatalf("attempt %d: expected handshake failure when AutoBypass=false", attempt)
		}
		waitFor(t, e, func(x Exchange) bool { return x.Connection == cid && x.TLSReason == "handshake" })
	}

	// 2. Enable AutoBypass and verify every cache reset mechanism restores MITM attempts.
	e.updateRules(Config{TLS: httpsPolicy{AutoBypass: new(true)}})
	triggerAndVerifyBypass := func(label string) {
		t.Helper()
		cid1, _, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.reset", untrustedCfg)
		if err == nil {
			t.Fatalf("%s: expected initial MITM handshake failure after reset", label)
		}
		waitFor(t, e, func(x Exchange) bool { return x.Connection == cid1 && x.TLSReason == "handshake" })

		cid2, body, err := dialEngineTLSHTTP(t, e, ca, originAddr, "com.example.reset", untrustedCfg)
		if err != nil || body != "origin-reset" {
			t.Fatalf("%s: expected auto_bypass on reconnect, got body=%q err=%v", label, body, err)
		}
		waitFor(t, e, func(x Exchange) bool { return x.Connection == cid2 && x.TLSReason == "auto_bypass" })
	}

	// Reset A: explicit clearAutoBypass command.
	triggerAndVerifyBypass("initial")
	if _, err := e.execute(command{Op: "clearAutoBypass"}, nil); err != nil {
		t.Fatal(err)
	}
	triggerAndVerifyBypass("clearAutoBypass")

	// Reset B: setCA.
	_, _, ctx := e.config()
	e.setCA(ctx, ca)
	triggerAndVerifyBypass("setCA")

	// Reset C: updateUnpinMac.
	e.updateUnpinMac(bytes.Repeat([]byte{0x11}, 32), 2, "ext", "")
	e.updateUnpinMac(nil, 0, "", "")
	triggerAndVerifyBypass("updateUnpinMac")

	// Reset D: saving https workspace domain.
	if _, err := e.workspaceCommand(command{Op: "workspaceLoad", Read: json.RawMessage(`{}`)}); err != nil {
		t.Fatal(err)
	}
	saveDomain(t, e, "https", `{"httpsPolicy":{"Bypass":false,"AutoBypass":true,"Only":[],"Exclude":[]}}`, true)
	triggerAndVerifyBypass("saveDomain(https)")

	// Reset E: switchMode (new capture session).
	cfg, _, _ := e.config()
	newCtx := e.switchMode(cfg)
	e.setCA(newCtx, ca)
	triggerAndVerifyBypass("switchMode")
}

func TestQUICAutoBypassCertRejectReconnect(t *testing.T) {
	const host = "h3pin.example.test"
	e, ca := testAuthority(t, "probe")
	_, _, ctx := e.config()
	defer e.switchMode(Config{Mode: "off"})

	_, srvCA := testAuthority(t, "h3-origin")
	originCert, err := srvCA.certificate(&tls.ClientHelloInfo{ServerName: host})
	if err != nil {
		t.Fatal(err)
	}
	originRoots := x509.NewCertPool()
	originRoots.AddCert(srvCA.root)

	serverUDP := listenUDP(t)
	h3Srv := &http3.Server{
		TLSConfig:  &tls.Config{Certificates: []tls.Certificate{*originCert}},
		QUICConfig: &quic.Config{Versions: []quic.Version{quic.Version1}},
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			_, _ = io.WriteString(w, "h3-origin")
		}),
	}
	go func() { _ = h3Srv.Serve(serverUDP) }()
	t.Cleanup(func() { _ = h3Srv.Close() })
	originPort := serverUDP.LocalAddr().(*net.UDPAddr).Port

	runQUICAttempt := func() (string, string, error) {
		front := listenUDP(t)
		cid := uid()
		done := make(chan struct{})
		go func() {
			defer close(done)
			f := flow{App: "probe", IP: "127.0.0.1", Port: originPort, Connection: cid, Source: "Root 透明代理"}
			e.udp(ctx, f, &udpPeer{UDPConn: front}, ca)
		}()
		t.Cleanup(func() { _ = front.Close() })

		tr := &http3.Transport{
			TLSClientConfig: &tls.Config{
				MinVersion: tls.VersionTLS13,
				ServerName: host,
				RootCAs:    originRoots,
			},
			QUICConfig: &quic.Config{
				Versions:             []quic.Version{quic.Version1},
				HandshakeIdleTimeout: 3 * time.Second,
			},
			Dial: func(dctx context.Context, _ string, tlsCfg *tls.Config, cfg *quic.Config) (*quic.Conn, error) {
				return dialQUIC(dctx, front.LocalAddr().String(), tlsCfg, cfg)
			},
		}
		defer tr.Close()

		req, _ := http.NewRequestWithContext(t.Context(), http.MethodGet, "https://"+host+"/h3ok", nil)
		resp, err := (&http.Client{Transport: tr, Timeout: 4 * time.Second}).Do(req)
		if err != nil {
			return cid, "", err
		}
		defer resp.Body.Close()
		body, readErr := io.ReadAll(resp.Body)
		return cid, string(body), readErr
	}

	// 1st QUIC attempt: client rejects AxiomCap cert with CRYPTO_ERROR -> 握手失败.
	cid1, _, err := runQUICAttempt()
	if err == nil {
		t.Fatal("expected first QUIC attempt to fail when client rejects MITM CA")
	}
	row1 := waitFor(t, e, func(x Exchange) bool { return x.Connection == cid1 && x.State == "握手失败" })
	if row1.TLSReason != "handshake" || row1.Host != host {
		t.Fatalf("unexpected QUIC first failure: %+v", row1.Summary)
	}

	// 2nd QUIC attempt: automatically passes through encrypted UDP to upstream and succeeds.
	cid2, body2, err := runQUICAttempt()
	if err != nil || body2 != "h3-origin" {
		t.Fatalf("expected second QUIC attempt to succeed via auto_bypass, got body=%q err=%v", body2, err)
	}
	row2 := waitFor(t, e, func(x Exchange) bool { return x.Connection == cid2 && x.TLSReason == "auto_bypass" })
	if row2.Protocol != "QUIC" || row2.State != "数据报" || row2.Request != nil {
		t.Fatalf("unexpected QUIC auto_bypass exchange: %+v", row2.Summary)
	}
}

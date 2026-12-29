package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/asn1"
	"encoding/binary"
	"math/big"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func makeTestUpstreamChain(t *testing.T, dnsName string) ([]*x509.Certificate, tls.Certificate) {
	t.Helper()
	now := time.Now().UTC().Truncate(time.Second)

	rootKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	rootTmpl := &x509.Certificate{
		SerialNumber:          big.NewInt(1),
		Subject:               pkix.Name{CommonName: "Test Upstream Root"},
		NotBefore:             now.Add(-time.Hour),
		NotAfter:              now.Add(24 * time.Hour),
		IsCA:                  true,
		BasicConstraintsValid: true,
		KeyUsage:              x509.KeyUsageCertSign,
	}
	rootDER, err := x509.CreateCertificate(rand.Reader, rootTmpl, rootTmpl, &rootKey.PublicKey, rootKey)
	if err != nil {
		t.Fatal(err)
	}
	rootCert, err := x509.ParseCertificate(rootDER)
	if err != nil {
		t.Fatal(err)
	}

	leafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	leafTmpl := &x509.Certificate{
		SerialNumber: big.NewInt(2),
		Subject:      pkix.Name{CommonName: dnsName},
		DNSNames:     []string{dnsName},
		NotBefore:    now.Add(-time.Minute),
		NotAfter:     now.Add(12 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	leafDER, err := x509.CreateCertificate(rand.Reader, leafTmpl, rootCert, &leafKey.PublicKey, rootKey)
	if err != nil {
		t.Fatal(err)
	}
	leafCert, err := x509.ParseCertificate(leafDER)
	if err != nil {
		t.Fatal(err)
	}
	return []*x509.Certificate{leafCert, rootCert}, tls.Certificate{
		Certificate: [][]byte{leafDER, rootDER},
		PrivateKey:  leafKey,
		Leaf:        leafCert,
	}
}

func TestAxiomShadowExtOidAndRoundTrip(t *testing.T) {
	// Verify OID DER content bytes match C++ kOidAxiomShadowExt = {0x2B, 0x06, 0x01, 0x03, 0xA0, 0x3E, 0x01}.
	rawOID, err := asn1.Marshal(oidAxiomShadowExt)
	if err != nil {
		t.Fatal(err)
	}
	wantOID := []byte{0x06, 0x07, 0x2B, 0x06, 0x01, 0x03, 0xA0, 0x3E, 0x01}
	if !bytes.Equal(rawOID, wantOID) {
		t.Fatalf("OID DER = %x, want %x", rawOID, wantOID)
	}

	// Start a real local mTLS upstream server (requires client cert) to verify
	// probeUpstreamTCP captures the full server chain before client cert exchange.
	upCerts, serverTLSCert := makeTestUpstreamChain(t, "pin.example.test")
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{
		Certificates: []tls.Certificate{serverTLSCert},
		ClientAuth:   tls.RequireAnyClientCert,
		MinVersion:   tls.VersionTLS12,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_ = conn.(*tls.Conn).Handshake()
			}(c)
		}
	}()

	// Issue AxiomCapCa with UnpinMacKey enabled.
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

	macKey := make([]byte, 32)
	for i := range macKey {
		macKey[i] = byte(0x10 + i)
	}
	cfg := Config{
		Mode:        "debug",
		HTTPS:       true,
		UnpinMacKey: macKey,
		UnpinMacGen: 7,
	}
	ca, err := e.captureCA(cfg, caDER)
	if err != nil {
		t.Fatal(err)
	}

	cert, err := ca.certificateForFlow(
		context.Background(),
		ln.Addr().String(),
		&tls.ClientHelloInfo{ServerName: "PIN.EXAMPLE.TEST"},
		false,
	)
	if err != nil {
		t.Fatal(err)
	}

	// Verify the extension is present, non-critical, and HMAC validates against parsed cert fields.
	var found *pkix.Extension
	for i := range cert.Leaf.Extensions {
		if cert.Leaf.Extensions[i].Id.Equal(oidAxiomShadowExt) {
			found = &cert.Leaf.Extensions[i]
			break
		}
	}
	if found == nil {
		t.Fatal("missing AxiomShadowExt in issued MITM leaf")
	}
	if found.Critical {
		t.Fatal("AxiomShadowExt MUST be non-critical")
	}

	val := found.Value
	if len(val) < axiomShadowHeaderSize+6 {
		t.Fatalf("short ext value: %d", len(val))
	}
	if string(val[0:4]) != "AXSH" || val[4] != 1 {
		t.Fatalf("bad magic/version: %q v=%d", val[0:4], val[4])
	}
	flags := val[5]
	if flags&axiomShadowFlagHasChain == 0 {
		t.Fatalf("expected HAS_CHAIN flag, got 0x%x", flags)
	}
	if gotGen := binary.LittleEndian.Uint64(val[8:16]); gotGen != 7 {
		t.Fatalf("gen = %d, want 7", gotGen)
	}

	tail := val[axiomShadowHeaderSize:]
	wantTag := computeAxiomShadowHMAC(
		macKey,
		cert.Leaf.RawSubjectPublicKeyInfo,
		"pin.example.test",
		cert.Leaf.NotBefore.Unix(),
		cert.Leaf.NotAfter.Unix(),
		7,
		flags,
		tail,
	)
	if !bytes.Equal(val[16:48], wantTag[:]) {
		t.Fatal("HMAC mismatch against parsed X.509 fields")
	}

	chainCount := int(tail[0])
	if chainCount != 2 || tail[1] != 0 {
		t.Fatalf("chainCount=%d reserved2=%d, want 2, 0", chainCount, tail[1])
	}
	off := 2
	for i, wantCert := range upCerts {
		clen := int(binary.LittleEndian.Uint16(tail[off : off+2]))
		off += 2
		gotDER := tail[off : off+clen]
		off += clen
		if !bytes.Equal(gotDER, wantCert.Raw) {
			t.Fatalf("upstream cert[%d] mismatch", i)
		}
	}
}

func TestUpstreamCertCacheSingleflightAndNegativeCache(t *testing.T) {
	cache := newUpstreamCertCache()
	now := time.Unix(1700000000, 0)
	cache.nowFn = func() time.Time { return now }

	var calls atomic.Int32
	gate := make(chan struct{})
	cache.tcpFn = func(ctx context.Context, destAddr, sni string) (upstreamBundle, bool) {
		calls.Add(1)
		<-gate
		return upstreamBundle{certs: [][]byte{{0x30, 0x01, 0x00}}}, true
	}

	var wg sync.WaitGroup
	for range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			b := cache.lookup(context.Background(), "1.2.3.4:443", "sf.test", false)
			if b.failed || len(b.certs) != 1 {
				t.Errorf("unexpected bundle: %+v", b)
			}
		}()
	}
	time.Sleep(20 * time.Millisecond)
	close(gate)
	wg.Wait()

	if got := calls.Load(); got != 1 {
		t.Fatalf("singleflight probe calls = %d, want 1", got)
	}

	// Second lookup within 60s fallback TTL hits cache.
	now = now.Add(45 * time.Second)
	b := cache.lookup(context.Background(), "1.2.3.4:443", "sf.test", false)
	if b.failed || calls.Load() != 1 {
		t.Fatalf("expected cache hit within 60s, calls=%d", calls.Load())
	}
	// After 60s TTL expires, re-probes.
	now = now.Add(20 * time.Second)
	b = cache.lookup(context.Background(), "1.2.3.4:443", "sf.test", false)
	if b.failed || calls.Load() != 2 {
		t.Fatalf("expected cache expiry after 60s, calls=%d", calls.Load())
	}

	// Negative cache test.
	var negCalls atomic.Int32
	cache.tcpFn = func(ctx context.Context, destAddr, sni string) (upstreamBundle, bool) {
		negCalls.Add(1)
		return upstreamBundle{failed: true}, false
	}
	b = cache.lookup(context.Background(), "1.2.3.4:443", "offline.test", false)
	if !b.failed || negCalls.Load() != 1 {
		t.Fatalf("expected failed probe")
	}
	now = now.Add(20 * time.Second)
	b = cache.lookup(context.Background(), "1.2.3.4:443", "offline.test", false)
	if !b.failed || negCalls.Load() != 1 {
		t.Fatalf("expected negative cache hit within 30s, calls=%d", negCalls.Load())
	}
	now = now.Add(15 * time.Second)
	b = cache.lookup(context.Background(), "1.2.3.4:443", "offline.test", false)
	if !b.failed || negCalls.Load() != 2 {
		t.Fatalf("expected negative cache expiry after 30s, calls=%d", negCalls.Load())
	}
}

func TestAxiomShadowExtSizeBudgetsAndSCTPacking(t *testing.T) {
	macKey := bytes.Repeat([]byte{0xAB}, 32)
	spki := []byte{0x30, 0x05, 0x01, 0x02, 0x03, 0x04, 0x05}

	// Pack SCT list.
	scts := packRFC6962SCTList([][]byte{{1, 2, 3}, {4, 5}})
	wantSCTs := []byte{0x00, 0x09, 0x00, 0x03, 1, 2, 3, 0x00, 0x02, 4, 5}
	if !bytes.Equal(scts, wantSCTs) {
		t.Fatalf("SCTList = %x, want %x", scts, wantSCTs)
	}

	// Oversized leaf (>12 KiB) must be skipped while still producing a valid HMAC header.
	bigLeaf := bytes.Repeat([]byte{0x30}, axiomShadowMaxChainBudget+1)
	ext, err := buildAxiomShadowExtension(macKey, 1, spki, "big.test", 100, 200, upstreamBundle{
		certs:   [][]byte{bigLeaf},
		sctList: scts,
	})
	if err != nil {
		t.Fatal(err)
	}
	if ext.Value[5]&axiomShadowFlagHasChain != 0 {
		t.Fatal("oversized leaf should not set HAS_CHAIN")
	}
	if ext.Value[5]&axiomShadowFlagHasSCTs == 0 {
		t.Fatal("expected HAS_SCTS to remain set")
	}
	if ext.Value[axiomShadowHeaderSize] != 0 {
		t.Fatalf("chain_count = %d, want 0", ext.Value[axiomShadowHeaderSize])
	}

	// Total extension must stay <= 16 KiB even with large chain + SCT + OCSP.
	c1 := bytes.Repeat([]byte{0x30}, 5000)
	c2 := bytes.Repeat([]byte{0x30}, 5000)
	ocsp := bytes.Repeat([]byte{0x30}, 7000)
	ext2, err := buildAxiomShadowExtension(macKey, 2, spki, "cap.test", 100, 200, upstreamBundle{
		certs:   [][]byte{c1, c2},
		sctList: scts,
		ocsp:    ocsp,
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(ext2.Value) > axiomShadowMaxExtSize {
		t.Fatalf("ext size %d exceeds %d", len(ext2.Value), axiomShadowMaxExtSize)
	}
	if ext2.Value[axiomShadowHeaderSize] != 2 {
		t.Fatalf("expected 2 certs preserved, got %d", ext2.Value[axiomShadowHeaderSize])
	}
	if ext2.Value[5]&axiomShadowFlagHasOCSP != 0 {
		t.Fatal("expected OCSP dropped to keep ext within 16 KiB")
	}
}

func TestNoShadowExtensionWhenMacKeyEmpty(t *testing.T) {
	e, ca := testAuthority(t, "")
	_ = e
	cert, err := ca.certificateForFlow(context.Background(), "127.0.0.1:443", &tls.ClientHelloInfo{ServerName: "plain.test"}, false)
	if err != nil {
		t.Fatal(err)
	}
	for _, ext := range cert.Leaf.Extensions {
		if ext.Id.Equal(oidAxiomShadowExt) {
			t.Fatal("unexpected AxiomShadowExt when UnpinMacKey is empty")
		}
	}
}

func TestEngineLiveUnpinMacUpdateAndClear(t *testing.T) {
	upCerts, serverTLSCert := makeTestUpstreamChain(t, "live.example.test")
	ln, err := tls.Listen("tcp", "127.0.0.1:0", &tls.Config{
		Certificates: []tls.Certificate{serverTLSCert},
		MinVersion:   tls.VersionTLS12,
	})
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(conn net.Conn) {
				defer conn.Close()
				_ = conn.(*tls.Conn).Handshake()
			}(c)
		}
	}()

	e, ca := testAuthority(t, "")
	ctx := e.switchMode(Config{Mode: "debug", Backend: "vpn", HTTPS: true})
	e.setCA(ctx, ca)
	defer e.switchMode(Config{Mode: "off"})

	// 1. Capture started without UnpinMacKey: leaf has no AxiomShadowExt and is cached.
	c1, err := ca.certificateForFlow(context.Background(), ln.Addr().String(), &tls.ClientHelloInfo{ServerName: "live.example.test"}, false)
	if err != nil {
		t.Fatal(err)
	}
	for _, ext := range c1.Leaf.Extensions {
		if ext.Id.Equal(oidAxiomShadowExt) {
			t.Fatal("unexpected AxiomShadowExt before unpinMac RPC")
		}
	}

	// 2. Reject invalid key lengths.
	if _, err := e.execute(command{Op: "unpinMac", Config: Config{UnpinMacKey: []byte{1, 2, 3}, UnpinMacGen: 1}}, nil); err == nil {
		t.Fatal("expected error for invalid UnpinMacKey length")
	}

	// 3. Enable Unpin mid-capture via unpinMac RPC: flushes leaf cache and activates shadow extension.
	macKey := bytes.Repeat([]byte{0x42}, 32)
	if _, err := e.execute(command{Op: "unpinMac", Config: Config{UnpinMacKey: macKey, UnpinMacGen: 9}}, nil); err != nil {
		t.Fatalf("unpinMac enable failed: %v", err)
	}
	if !ca.hasShadowMac() {
		t.Fatal("expected hasShadowMac() == true after unpinMac enable")
	}
	c2, err := ca.certificateForFlow(context.Background(), ln.Addr().String(), &tls.ClientHelloInfo{ServerName: "live.example.test"}, false)
	if err != nil {
		t.Fatal(err)
	}
	var found *pkix.Extension
	for i := range c2.Leaf.Extensions {
		if c2.Leaf.Extensions[i].Id.Equal(oidAxiomShadowExt) {
			found = &c2.Leaf.Extensions[i]
			break
		}
	}
	if found == nil {
		t.Fatal("missing AxiomShadowExt after mid-capture unpinMac enable")
	}
	if gotGen := binary.LittleEndian.Uint64(found.Value[8:16]); gotGen != 9 {
		t.Fatalf("macGen = %d, want 9", gotGen)
	}
	tail := found.Value[axiomShadowHeaderSize:]
	if int(tail[0]) != len(upCerts) {
		t.Fatalf("embedded upstream chain count = %d, want %d", tail[0], len(upCerts))
	}
	wantTag := computeAxiomShadowHMAC(
		macKey,
		c2.Leaf.RawSubjectPublicKeyInfo,
		"live.example.test",
		c2.Leaf.NotBefore.Unix(),
		c2.Leaf.NotAfter.Unix(),
		9,
		found.Value[5],
		tail,
	)
	if !bytes.Equal(found.Value[16:48], wantTag[:]) {
		t.Fatal("HMAC mismatch after mid-capture unpinMac enable")
	}

	// 4. Disable Unpin mid-capture via empty unpinMac RPC: clears key & flushes leaf cache.
	if _, err := e.execute(command{Op: "unpinMac", Config: Config{}}, nil); err != nil {
		t.Fatalf("unpinMac clear failed: %v", err)
	}
	if ca.hasShadowMac() {
		t.Fatal("expected hasShadowMac() == false after unpinMac clear")
	}
	c3, err := ca.certificateForFlow(context.Background(), ln.Addr().String(), &tls.ClientHelloInfo{ServerName: "live.example.test"}, false)
	if err != nil {
		t.Fatal(err)
	}
	for _, ext := range c3.Leaf.Extensions {
		if ext.Id.Equal(oidAxiomShadowExt) {
			t.Fatal("unexpected AxiomShadowExt after unpinMac clear")
		}
	}
}

func TestFailedUpstreamLeafNotPinnedFor24Hours(t *testing.T) {
	upCerts, _ := makeTestUpstreamChain(t, "flaky.example.test")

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

	macKey := bytes.Repeat([]byte{0x5A}, 32)
	ca, err := e.captureCA(Config{
		Mode:        "debug",
		HTTPS:       true,
		UnpinMacKey: macKey,
		UnpinMacGen: 3,
	}, caDER)
	if err != nil {
		t.Fatal(err)
	}

	now := time.Now().UTC().Truncate(time.Second)
	ca.upstream.nowFn = func() time.Time { return now }

	var probeCalls atomic.Int32
	var shouldFail atomic.Bool
	shouldFail.Store(true)
	ca.upstream.tcpFn = func(ctx context.Context, destAddr, sni string) (upstreamBundle, bool) {
		probeCalls.Add(1)
		if shouldFail.Load() {
			return upstreamBundle{failed: true}, false
		}
		return upstreamBundle{certs: [][]byte{upCerts[0].Raw, upCerts[1].Raw}}, true
	}

	findShadowExt := func(c *tls.Certificate) *pkix.Extension {
		for i := range c.Leaf.Extensions {
			if c.Leaf.Extensions[i].Id.Equal(oidAxiomShadowExt) {
				return &c.Leaf.Extensions[i]
			}
		}
		return nil
	}

	hello := &tls.ClientHelloInfo{ServerName: "flaky.example.test"}

	// 1. First handshake fails upstream probe -> issues chainless shadow leaf with short TTL (30s).
	c1, err := ca.certificateForFlow(context.Background(), "1.2.3.4:443", hello, false)
	if err != nil {
		t.Fatal(err)
	}
	ext1 := findShadowExt(c1)
	if ext1 == nil {
		t.Fatal("missing AxiomShadowExt on failed-probe leaf")
	}
	if ext1.Value[5]&axiomShadowFlagHasChain != 0 || ext1.Value[axiomShadowHeaderSize] != 0 {
		t.Fatalf("expected chainless leaf on failed probe, flags=0x%x count=%d", ext1.Value[5], ext1.Value[axiomShadowHeaderSize])
	}
	if probeCalls.Load() != 1 {
		t.Fatalf("probeCalls = %d, want 1", probeCalls.Load())
	}

	// 2. Within 30s negative cache window -> reuses cached degraded leaf without extra probe.
	now = now.Add(10 * time.Second)
	c2, err := ca.certificateForFlow(context.Background(), "1.2.3.4:443", hello, false)
	if err != nil {
		t.Fatal(err)
	}
	if c2 != c1 || probeCalls.Load() != 1 {
		t.Fatalf("expected short-TTL cache hit within 30s, same=%t probes=%d", c2 == c1, probeCalls.Load())
	}

	// 3. After 30s negative TTL expires and upstream recovers -> re-probes and embeds real chain!
	shouldFail.Store(false)
	now = now.Add(25 * time.Second)
	c3, err := ca.certificateForFlow(context.Background(), "1.2.3.4:443", hello, false)
	if err != nil {
		t.Fatal(err)
	}
	if c3 == c1 {
		t.Fatal("degraded chainless leaf remained pinned after negative TTL expiry")
	}
	if probeCalls.Load() != 2 {
		t.Fatalf("probeCalls = %d, want 2", probeCalls.Load())
	}
	ext3 := findShadowExt(c3)
	if ext3 == nil || ext3.Value[5]&axiomShadowFlagHasChain == 0 || int(ext3.Value[axiomShadowHeaderSize]) != 2 {
		t.Fatalf("expected full upstream chain after recovery, ext=%v", ext3)
	}

	// 4. Recovered full-chain leaf stays cached past 30s (standard 24h leaf TTL).
	now = now.Add(5 * time.Minute)
	c4, err := ca.certificateForFlow(context.Background(), "1.2.3.4:443", hello, false)
	if err != nil {
		t.Fatal(err)
	}
	if c4 != c3 || probeCalls.Load() != 2 {
		t.Fatalf("expected recovered leaf to stay cached, same=%t probes=%d", c4 == c3, probeCalls.Load())
	}
}

package main

import (
	"context"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509/pkix"
	"encoding/asn1"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	utls "github.com/refraction-networking/utls"
)

const (
	axiomShadowExtMagic           = "AXSH"
	axiomShadowExtVersion         = 1
	axiomBundleFileMagic          = "AXB2"
	axiomBundleFileVersion        = 2
	axiomBundleFileHeaderSize     = 68
	axiomShadowFlagHasChain       = 1 << 0
	axiomShadowFlagHasSCTs        = 1 << 1
	axiomShadowFlagHasOCSP        = 1 << 2
	axiomShadowFlagIPTarget       = 1 << 3
	axiomShadowHeaderSize         = 48
	axiomShadowMaxExtSize         = 16384
	axiomShadowMaxBundleTailSize  = 16000
	axiomShadowMaxChainBudget     = 12288
	axiomShadowMaxCertCount       = 6
	axiomShadowMaxSCTListSize     = 4096
	axiomShadowMaxOCSPSize        = 8192
	axiomShadowTranscriptPrefix   = "axiomcap-shadow-v1\x00"
	axiomShadowTranscriptPrefixV2 = "axiomcap-shadow-v2\x00"

	upstreamCacheMaxEntries = 256
	upstreamCacheTTL        = 60 * time.Second
	upstreamNegativeTTL     = 30 * time.Second
	upstreamTCPProbeTimeout = 2500 * time.Millisecond
	upstreamQUICTimeout     = 2 * time.Second
)

var (
	// OID 1.3.6.1.3.4158.1 (iso.org.dod.internet.experimental.4158.1).
	// DER content bytes: 2B 06 01 03 A0 3E 01.
	oidAxiomShadowExt = asn1.ObjectIdentifier{1, 3, 6, 1, 3, 4158, 1}
	errProbeCaptured  = errors.New("axiomcap: upstream certificate captured")
)

type upstreamBundle struct {
	certs     [][]byte // Upstream DER certificate chain (leaf at index 0)
	sctList   []byte   // RFC 6962 SignedCertificateTimestampList (optional)
	ocsp      []byte   // DER OCSPResponse (optional)
	fetchedAt time.Time
	failed    bool // Negative cache marker
}

type upstreamProbeCall struct {
	done   chan struct{}
	bundle upstreamBundle
}

type upstreamCertCache struct {
	mu         sync.Mutex
	entries    map[string]*upstreamBundle
	inflight   map[string]*upstreamProbeCall
	nowFn      func() time.Time
	tcpFn      func(ctx context.Context, destAddr, sni string) (upstreamBundle, bool)
	tcpProxyFn func(ctx context.Context, destAddr, sni string, proxy *proxyUpstream) (upstreamBundle, bool)
	quicFn     func(ctx context.Context, destAddr, sni string) (upstreamBundle, bool)
}

func newUpstreamCertCache() *upstreamCertCache {
	return &upstreamCertCache{
		entries:    make(map[string]*upstreamBundle),
		inflight:   make(map[string]*upstreamProbeCall),
		nowFn:      time.Now,
		tcpFn:      probeUpstreamTCP,
		tcpProxyFn: probeUpstreamTCPViaProxy,
		quicFn:     probeUpstreamQUIC,
	}
}

func (c *upstreamCertCache) now() time.Time {
	if c.nowFn != nil {
		return c.nowFn()
	}
	return time.Now()
}

func (c *upstreamCertCache) lookup(ctx context.Context, destAddr, sni string, allowQUIC bool) upstreamBundle {
	return c.lookupViaProxy(ctx, destAddr, sni, allowQUIC, nil)
}

func (c *upstreamCertCache) lookupViaProxy(ctx context.Context, destAddr, sni string, allowQUIC bool, proxy *proxyUpstream) upstreamBundle {
	if c == nil || destAddr == "" {
		return upstreamBundle{failed: true}
	}
	key := destAddr + "|" + sni
	if proxy != nil && proxy.addr != "" {
		key = proxy.addr + "|" + key
	}
	now := c.now()

	c.mu.Lock()
	if cached := c.entries[key]; cached != nil {
		ttl := upstreamCacheTTL
		if cached.failed {
			ttl = upstreamNegativeTTL
		}
		if now.Sub(cached.fetchedAt) < ttl {
			res := *cached
			c.mu.Unlock()
			return res
		}
		delete(c.entries, key)
	}
	if call := c.inflight[key]; call != nil {
		c.mu.Unlock()
		select {
		case <-call.done:
			return call.bundle
		case <-ctx.Done():
			return upstreamBundle{failed: true}
		}
	}
	call := &upstreamProbeCall{done: make(chan struct{})}
	c.inflight[key] = call
	c.mu.Unlock()

	bundle := c.doProbe(ctx, destAddr, sni, allowQUIC, proxy)
	bundle.fetchedAt = c.now()

	c.mu.Lock()
	if len(c.entries) >= upstreamCacheMaxEntries {
		var oldestKey string
		var oldestTime time.Time
		for k, v := range c.entries {
			if oldestKey == "" || v.fetchedAt.Before(oldestTime) {
				oldestKey = k
				oldestTime = v.fetchedAt
			}
		}
		if oldestKey != "" {
			delete(c.entries, oldestKey)
		}
	}
	stored := bundle
	c.entries[key] = &stored
	call.bundle = bundle
	delete(c.inflight, key)
	close(call.done)
	c.mu.Unlock()

	return bundle
}

func (c *upstreamCertCache) doProbe(ctx context.Context, destAddr, sni string, allowQUIC bool, proxy *proxyUpstream) upstreamBundle {
	if proxy != nil && proxy.addr != "" {
		proxyProbe := c.tcpProxyFn
		if proxyProbe == nil {
			proxyProbe = probeUpstreamTCPViaProxy
		}
		if b, ok := proxyProbe(ctx, destAddr, sni, proxy); ok {
			return b
		}
		return upstreamBundle{failed: true}
	}
	tcpProbe := c.tcpFn
	if tcpProbe == nil {
		tcpProbe = probeUpstreamTCP
	}
	if b, ok := tcpProbe(ctx, destAddr, sni); ok {
		return b
	}
	if allowQUIC && ctx.Err() == nil {
		quicProbe := c.quicFn
		if quicProbe == nil {
			quicProbe = probeUpstreamQUIC
		}
		if b, ok := quicProbe(ctx, destAddr, sni); ok {
			return b
		}
	}
	return upstreamBundle{failed: true}
}

func captureConnectionState(cs tls.ConnectionState) (upstreamBundle, bool) {
	if len(cs.PeerCertificates) == 0 {
		return upstreamBundle{failed: true}, false
	}
	certs := make([][]byte, 0, len(cs.PeerCertificates))
	for _, cert := range cs.PeerCertificates {
		if len(cert.Raw) == 0 {
			continue
		}
		cp := make([]byte, len(cert.Raw))
		copy(cp, cert.Raw)
		certs = append(certs, cp)
	}
	if len(certs) == 0 {
		return upstreamBundle{failed: true}, false
	}
	var ocsp []byte
	if len(cs.OCSPResponse) > 0 && len(cs.OCSPResponse) <= axiomShadowMaxOCSPSize {
		ocsp = make([]byte, len(cs.OCSPResponse))
		copy(ocsp, cs.OCSPResponse)
	}
	return upstreamBundle{
		certs:   certs,
		sctList: packRFC6962SCTList(cs.SignedCertificateTimestamps),
		ocsp:    ocsp,
	}, true
}

func probeUpstreamTCP(ctx context.Context, destAddr, sni string) (upstreamBundle, bool) {
	probeCtx, cancel := context.WithTimeout(ctx, upstreamTCPProbeTimeout)
	defer cancel()

	var captured upstreamBundle
	var ok bool
	dialer := &tls.Dialer{
		NetDialer: &net.Dialer{Timeout: upstreamTCPProbeTimeout},
		Config: &tls.Config{
			ServerName:         sni,
			MinVersion:         tls.VersionTLS12,
			InsecureSkipVerify: true, // Probe-only: never sends HTTP data or credentials.
			NextProtos:         []string{"h2", "http/1.1"},
			VerifyConnection: func(cs tls.ConnectionState) error {
				captured, ok = captureConnectionState(cs)
				return errProbeCaptured
			},
		},
	}
	conn, err := dialer.DialContext(probeCtx, "tcp", destAddr)
	if conn != nil {
		if !ok {
			if tc, isTLS := conn.(*tls.Conn); isTLS {
				captured, ok = captureConnectionState(tc.ConnectionState())
			}
		}
		_ = conn.Close()
	}
	if ok {
		return captured, true
	}
	_ = err
	return upstreamBundle{failed: true}, false
}

func probeUpstreamTCPViaProxy(ctx context.Context, destAddr, sni string, proxy *proxyUpstream) (upstreamBundle, bool) {
	if proxy == nil || proxy.addr == "" {
		return probeUpstreamTCP(ctx, destAddr, sni)
	}
	probeCtx, cancel := context.WithTimeout(ctx, upstreamTCPProxyProbeTimeout)
	defer cancel()

	rawConn, err := dialViaHTTPProxy(probeCtx, proxy.addr, destAddr, proxy.auth, upstreamTCPProxyProbeTimeout)
	if err != nil {
		return upstreamBundle{failed: true}, false
	}
	defer rawConn.Close()

	var captured upstreamBundle
	var ok bool
	tlsConn := tls.Client(rawConn, &tls.Config{
		ServerName:         sni,
		MinVersion:         tls.VersionTLS12,
		InsecureSkipVerify: true, // Probe-only: never sends HTTP data or credentials.
		NextProtos:         []string{"h2", "http/1.1"},
		VerifyConnection: func(cs tls.ConnectionState) error {
			captured, ok = captureConnectionState(cs)
			return errProbeCaptured
		},
	})
	_ = tlsConn.HandshakeContext(probeCtx)
	if !ok {
		captured, ok = captureConnectionState(tlsConn.ConnectionState())
	}
	_ = tlsConn.Close()
	if ok {
		return captured, true
	}
	return upstreamBundle{failed: true}, false
}

func probeUpstreamQUIC(ctx context.Context, destAddr, sni string) (upstreamBundle, bool) {
	probeCtx, cancel := context.WithTimeout(ctx, upstreamQUICTimeout)
	defer cancel()

	var captured upstreamBundle
	var ok bool
	tlsCfg := &tls.Config{
		ServerName:         sni,
		MinVersion:         tls.VersionTLS13,
		InsecureSkipVerify: true, // Probe-only: never sends HTTP/3 data or credentials.
		NextProtos:         []string{http3.NextProtoH3},
		VerifyConnection: func(cs tls.ConnectionState) error {
			captured, ok = captureConnectionState(cs)
			return errProbeCaptured
		},
	}
	conn, err := quic.DialAddr(probeCtx, destAddr, tlsCfg, &quic.Config{
		HandshakeIdleTimeout: upstreamQUICTimeout,
	})
	if conn != nil {
		if !ok {
			captured, ok = captureConnectionState(conn.ConnectionState().TLS)
		}
		_ = conn.CloseWithError(0, "")
	}
	if ok {
		return captured, true
	}
	_ = err
	return upstreamBundle{failed: true}, false
}

// packRFC6962SCTList encodes individual SCTs into RFC 6962 SignedCertificateTimestampList:
// uint16_be(total_bytes) || repeat(uint16_be(len(sct)) || sct).
func packRFC6962SCTList(scts [][]byte) []byte {
	if len(scts) == 0 {
		return nil
	}
	total := 0
	valid := make([][]byte, 0, len(scts))
	for _, sct := range scts {
		if len(sct) == 0 || len(sct) > 0xFFFF {
			continue
		}
		if 2+total+2+len(sct) > axiomShadowMaxSCTListSize {
			break
		}
		total += 2 + len(sct)
		valid = append(valid, sct)
	}
	if len(valid) == 0 || total > 0xFFFF {
		return nil
	}
	out := make([]byte, 2+total)
	binary.BigEndian.PutUint16(out[0:2], uint16(total))
	off := 2
	for _, sct := range valid {
		binary.BigEndian.PutUint16(out[off:off+2], uint16(len(sct)))
		off += 2
		copy(out[off:off+len(sct)], sct)
		off += len(sct)
	}
	return out
}

func buildAxiomShadowExtension(
	macKey []byte,
	macGen uint64,
	leafSPKIRaw []byte,
	canonicalSNI string,
	notBeforeUnix int64,
	notAfterUnix int64,
	bundle upstreamBundle,
) (pkix.Extension, error) {
	return buildAxiomShadowExtensionWithFlags(
		macKey, macGen, leafSPKIRaw, canonicalSNI, false, notBeforeUnix, notAfterUnix, bundle,
	)
}

type upstreamDialPlan struct {
	destAddr       string
	serverName     string
	noSNIIP        string
	proxy          *proxyUpstream
	rawClientHello []byte
	mirror         bool
	alpnOffer      []string
	timeout        time.Duration
}

type upstreamDialResult struct {
	conn   net.Conn
	isUTLS bool
	alpn   string
	bundle upstreamBundle
}

func (e *Engine) dialRawUpstream(ctx context.Context, plan upstreamDialPlan) (net.Conn, error) {
	timeout := plan.timeout
	if timeout <= 0 {
		timeout = 12 * time.Second
	}
	if plan.proxy != nil && plan.proxy.addr != "" {
		return dialViaHTTPProxy(ctx, plan.proxy.addr, plan.destAddr, plan.proxy.auth, timeout)
	}
	d := net.Dialer{Timeout: timeout}
	return d.DialContext(ctx, "tcp", plan.destAddr)
}

// dialUpstreamTLS opens a single upstream TLS connection for both certificate bundle
// capture and actual request forwarding. When plan.mirror is enabled and rawClientHello
// is available, it mirrors the client's ClientHello using uTLS (strict extension whitelist)
// and automatically falls back to standard crypto/tls on handshake/spec failure.
func (e *Engine) dialUpstreamTLS(ctx context.Context, plan upstreamDialPlan) (upstreamDialResult, error) {
	timeout := plan.timeout
	if timeout <= 0 {
		timeout = 12 * time.Second
	}
	dialCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()

	skipVerify := plan.noSNIIP != ""
	sni := plan.serverName
	if skipVerify {
		sni = plan.noSNIIP
	}
	// Respect plan.alpnOffer verbatim so clients that omitted ALPN (e.g.
	// HTTP/1.1-only / WebSocket handshakes) do not negotiate h2 upstream.
	alpnOffer := plan.alpnOffer

	// Attempt uTLS ClientHello mirroring first when enabled.
	if plan.mirror && len(plan.rawClientHello) > 0 {
		if chBody, ok := extractClientHelloRecord(plan.rawClientHello); ok {
			if parsed, ok := parseClientHelloBytes(chBody); ok {
				spec, _, specErr := buildMirroredUTLSSpec(parsed, sni, skipVerify, plan.alpnOffer)
				if specErr == nil {
					res, err, fallback := e.dialUpstreamUTLS(dialCtx, plan, spec, sni, skipVerify)
					if err == nil {
						e.metrics.helloMirrorOK.Add(1)
						return res, nil
					}
					if !fallback {
						// Certificate verification error (e.g. private CA/self-signed) or
						// TCP dial failure: do not mask with a second handshake.
						e.metrics.upstreamHandshakeFailed.Add(1)
						return res, err
					}
					e.metrics.helloMirrorFallback.Add(1)
				} else {
					e.metrics.helloMirrorFallback.Add(1)
				}
			} else {
				e.metrics.helloMirrorFallback.Add(1)
			}
		} else {
			e.metrics.helloMirrorFallback.Add(1)
		}
	}

	rawConn, err := e.dialRawUpstream(dialCtx, plan)
	if err != nil {
		e.metrics.upstreamHandshakeFailed.Add(1)
		return upstreamDialResult{bundle: upstreamBundle{failed: true}}, err
	}

	var captured upstreamBundle
	var capturedOK bool
	tlsCfg := &tls.Config{
		ServerName:         sni,
		MinVersion:         tls.VersionTLS12,
		NextProtos:         alpnOffer,
		InsecureSkipVerify: true, // Always run VerifyConnection so bundle is captured first.
		VerifyConnection: func(cs tls.ConnectionState) error {
			captured, capturedOK = captureConnectionState(cs)
			if skipVerify {
				return nil
			}
			return verifyUpstreamCertificates(cs.PeerCertificates, sni, e.originRoots)
		},
	}
	tlsConn := tls.Client(rawConn, tlsCfg)
	if err := tlsConn.HandshakeContext(dialCtx); err != nil {
		_ = tlsConn.Close()
		e.metrics.upstreamHandshakeFailed.Add(1)
		if !capturedOK {
			captured = upstreamBundle{failed: true}
		}
		return upstreamDialResult{bundle: captured}, err
	}
	cs := tlsConn.ConnectionState()
	if !capturedOK {
		captured, capturedOK = captureConnectionState(cs)
		if !capturedOK {
			captured = upstreamBundle{failed: true}
		}
	}
	return upstreamDialResult{
		conn:   tlsConn,
		isUTLS: false,
		alpn:   cs.NegotiatedProtocol,
		bundle: captured,
	}, nil
}

func (e *Engine) dialUpstreamUTLS(
	ctx context.Context,
	plan upstreamDialPlan,
	spec *utls.ClientHelloSpec,
	sni string,
	skipVerify bool,
) (upstreamDialResult, error, bool) {
	rawConn, err := e.dialRawUpstream(ctx, plan)
	if err != nil {
		return upstreamDialResult{bundle: upstreamBundle{failed: true}}, err, false
	}

	var captured upstreamBundle
	var capturedOK bool
	uCfg := &utls.Config{
		ServerName:         sni,
		MinVersion:         utls.VersionTLS12,
		InsecureSkipVerify: true, // Always capture bundle first, then enforce originRoots below.
		VerifyConnection: func(cs utls.ConnectionState) error {
			captured, capturedOK = captureUTLSConnectionState(cs)
			if skipVerify {
				return nil
			}
			return verifyUpstreamCertificates(cs.PeerCertificates, sni, e.originRoots)
		},
	}
	uconn := utls.UClient(rawConn, uCfg, utls.HelloCustom)
	if err := uconn.ApplyPreset(spec); err != nil {
		_ = rawConn.Close()
		return upstreamDialResult{bundle: upstreamBundle{failed: true}}, err, true
	}
	if err := uconn.HandshakeContext(ctx); err != nil {
		_ = uconn.Close()
		if !capturedOK {
			captured = upstreamBundle{failed: true}
		}
		// Never retry with standard crypto/tls if the upstream certificate failed verification
		// (e.g. private CA / self-signed server) or the context was canceled.
		if isCertVerifyError(err) || ctx.Err() != nil {
			return upstreamDialResult{bundle: captured}, err, false
		}
		return upstreamDialResult{bundle: captured}, err, true
	}
	cs := uconn.ConnectionState()
	if !capturedOK {
		captured, capturedOK = captureUTLSConnectionState(cs)
		if !capturedOK {
			captured = upstreamBundle{failed: true}
		}
	}
	return upstreamDialResult{
		conn:   uconn,
		isUTLS: true,
		alpn:   cs.NegotiatedProtocol,
		bundle: captured,
	}, nil, false
}

func buildAxiomShadowExtensionWithFlags(
	macKey []byte,
	macGen uint64,
	leafSPKIRaw []byte,
	canonicalTarget string,
	ipTarget bool,
	notBeforeUnix int64,
	notAfterUnix int64,
	bundle upstreamBundle,
) (pkix.Extension, error) {
	if len(macKey) != 32 {
		return pkix.Extension{}, errors.New("invalid unpin mac key length")
	}
	canonicalTarget = strings.ToLower(strings.TrimSuffix(canonicalTarget, "."))

	flags, tail := packShadowBundleTail(bundle, ipTarget, axiomShadowMaxExtSize-axiomShadowHeaderSize)

	totalLen := axiomShadowHeaderSize + len(tail)
	extVal := make([]byte, totalLen)
	copy(extVal[0:4], axiomShadowExtMagic)
	extVal[4] = axiomShadowExtVersion
	extVal[5] = flags
	extVal[6] = 0
	extVal[7] = 0
	binary.LittleEndian.PutUint64(extVal[8:16], macGen)
	copy(extVal[axiomShadowHeaderSize:], tail)

	tag := computeAxiomShadowHMAC(macKey, leafSPKIRaw, canonicalTarget, notBeforeUnix, notAfterUnix, macGen, flags, tail)
	copy(extVal[16:48], tag[:])

	return pkix.Extension{
		Id:       oidAxiomShadowExt,
		Critical: false,
		Value:    extVal,
	}, nil
}

func packShadowBundleTail(bundle upstreamBundle, ipTarget bool, maxTailBytes int) (uint8, []byte) {
	// Select upstream certificates respecting count (<=6) and chain budget (<=12 KiB).
	var certs [][]byte
	if !bundle.failed && len(bundle.certs) > 0 {
		chainBytes := 0
		for _, der := range bundle.certs {
			if len(certs) >= axiomShadowMaxCertCount {
				break
			}
			if len(der) == 0 || len(der) > axiomShadowMaxChainBudget {
				break
			}
			if chainBytes+2+len(der) > axiomShadowMaxChainBudget {
				break
			}
			chainBytes += 2 + len(der)
			certs = append(certs, der)
		}
	}

	var sctList []byte
	if !bundle.failed && len(bundle.sctList) > 0 && len(bundle.sctList) <= axiomShadowMaxSCTListSize {
		sctList = bundle.sctList
	}
	var ocsp []byte
	if !bundle.failed && len(bundle.ocsp) > 0 && len(bundle.ocsp) <= axiomShadowMaxOCSPSize {
		ocsp = bundle.ocsp
	}

	tailSize := func() int {
		sz := 2 // chain_count + reserved2
		for _, der := range certs {
			sz += 2 + len(der)
		}
		sz += 2 + len(sctList)
		sz += 2 + len(ocsp)
		return sz
	}
	if tailSize() > maxTailBytes {
		ocsp = nil
	}
	if tailSize() > maxTailBytes {
		sctList = nil
	}
	for len(certs) > 0 && tailSize() > maxTailBytes {
		certs = certs[:len(certs)-1]
	}

	var flags uint8
	if len(certs) > 0 {
		flags |= axiomShadowFlagHasChain
	}
	if len(sctList) > 0 {
		flags |= axiomShadowFlagHasSCTs
	}
	if len(ocsp) > 0 {
		flags |= axiomShadowFlagHasOCSP
	}
	if ipTarget {
		flags |= axiomShadowFlagIPTarget
	}

	tail := make([]byte, tailSize())
	off := 0
	tail[off] = uint8(len(certs))
	tail[off+1] = 0 // reserved2
	off += 2
	for _, der := range certs {
		binary.LittleEndian.PutUint16(tail[off:off+2], uint16(len(der)))
		off += 2
		copy(tail[off:off+len(der)], der)
		off += len(der)
	}
	binary.LittleEndian.PutUint16(tail[off:off+2], uint16(len(sctList)))
	off += 2
	copy(tail[off:off+len(sctList)], sctList)
	off += len(sctList)
	binary.LittleEndian.PutUint16(tail[off:off+2], uint16(len(ocsp)))
	off += 2
	copy(tail[off:off+len(ocsp)], ocsp)
	return flags, tail
}

// generateCanonicalSerial16 produces a 16-byte CSPRNG serial number with
// b[0] = (b[0] & 0x3F) | 0x40 so Go big.Int.Bytes() and ASN.1 DER INTEGER
// content bytes are strictly identical 16-byte positive integers with no sign-padding ambiguity.
func generateCanonicalSerial16() ([16]byte, *big.Int, error) {
	var raw [16]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return raw, nil, err
	}
	raw[0] = (raw[0] & 0x3F) | 0x40
	return raw, new(big.Int).SetBytes(raw[:]), nil
}

func computeAxiomShadowHMACV2(
	macKey []byte,
	leafSPKIRaw []byte,
	canonicalTarget string,
	notBeforeUnix int64,
	notAfterUnix int64,
	macGen uint64,
	serial16 [16]byte,
	flags uint8,
	tail []byte,
) [sha256.Size]byte {
	mac := hmac.New(sha256.New, macKey)
	var u32 [4]byte
	var u64 [8]byte

	mac.Write([]byte(axiomShadowTranscriptPrefixV2))

	binary.LittleEndian.PutUint32(u32[:], uint32(len(leafSPKIRaw)))
	mac.Write(u32[:])
	mac.Write(leafSPKIRaw)

	binary.LittleEndian.PutUint32(u32[:], uint32(len(canonicalTarget)))
	mac.Write(u32[:])
	mac.Write([]byte(canonicalTarget))

	binary.LittleEndian.PutUint64(u64[:], uint64(notBeforeUnix))
	mac.Write(u64[:])
	binary.LittleEndian.PutUint64(u64[:], uint64(notAfterUnix))
	mac.Write(u64[:])

	binary.LittleEndian.PutUint64(u64[:], macGen)
	mac.Write(u64[:])

	mac.Write(serial16[:])
	mac.Write([]byte{flags})

	binary.LittleEndian.PutUint32(u32[:], uint32(len(tail)))
	mac.Write(u32[:])
	mac.Write(tail)

	var out [sha256.Size]byte
	mac.Sum(out[:0])
	return out
}

func validBundlePackageSegment(pkg string) bool {
	if pkg == "" || len(pkg) > 128 || strings.Contains(pkg, "/") || strings.Contains(pkg, "..") {
		return false
	}
	for i := 0; i < len(pkg); i++ {
		c := pkg[i]
		if !((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '_') {
			return false
		}
	}
	return strings.Contains(pkg, ".")
}

// writeBundleShmFile atomically writes an out-of-band v2 shadow bundle to
// <bundleDir>/<macGen>/<pkg>/<serial_hex>.bin for Companion pickup into BundleShm.
func writeBundleShmFile(
	bundleDir string,
	macGen uint64,
	pkgName string,
	serial16 [16]byte,
	flags uint8,
	hmacTag [sha256.Size]byte,
	tail []byte,
) error {
	if bundleDir == "" || macGen == 0 || !validBundlePackageSegment(pkgName) {
		return errors.New("invalid bundle shm write parameters")
	}
	if len(tail) > axiomShadowMaxBundleTailSize {
		return errors.New("bundle tail exceeds shm slot budget")
	}
	dir := filepath.Join(bundleDir, strconv.FormatUint(macGen, 10), pkgName)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	buf := make([]byte, axiomBundleFileHeaderSize+len(tail))
	copy(buf[0:4], axiomBundleFileMagic)
	buf[4] = axiomBundleFileVersion
	buf[5] = flags
	buf[6] = 0
	buf[7] = 0
	binary.LittleEndian.PutUint64(buf[8:16], macGen)
	copy(buf[16:32], serial16[:])
	copy(buf[32:64], hmacTag[:])
	binary.LittleEndian.PutUint32(buf[64:68], uint32(len(tail)))
	copy(buf[68:], tail)

	serialHex := hex.EncodeToString(serial16[:])
	finalPath := filepath.Join(dir, serialHex+".bin")
	tmpFile, err := os.CreateTemp(dir, ".tmp-"+serialHex+"-*")
	if err != nil {
		return err
	}
	tmpPath := tmpFile.Name()
	if err := tmpFile.Chmod(0600); err != nil {
		_ = tmpFile.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if _, err := tmpFile.Write(buf); err != nil {
		_ = tmpFile.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if err := tmpFile.Close(); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}
	if err := os.Rename(tmpPath, finalPath); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}
	return nil
}

func cleanupOldBundleDirs(bundleDir string, keepGen uint64) {
	if bundleDir == "" {
		return
	}
	entries, err := os.ReadDir(bundleDir)
	if err != nil {
		return
	}
	keepName := ""
	if keepGen > 0 {
		keepName = strconv.FormatUint(keepGen, 10)
	}
	for _, entry := range entries {
		if !entry.IsDir() {
			continue
		}
		if keepName != "" && entry.Name() == keepName {
			continue
		}
		_ = os.RemoveAll(filepath.Join(bundleDir, entry.Name()))
	}
}

func computeAxiomShadowHMAC(
	macKey []byte,
	leafSPKIRaw []byte,
	canonicalSNI string,
	notBeforeUnix int64,
	notAfterUnix int64,
	macGen uint64,
	flags uint8,
	tail []byte,
) [sha256.Size]byte {
	mac := hmac.New(sha256.New, macKey)
	var u32 [4]byte
	var u64 [8]byte

	mac.Write([]byte(axiomShadowTranscriptPrefix))

	binary.LittleEndian.PutUint32(u32[:], uint32(len(leafSPKIRaw)))
	mac.Write(u32[:])
	mac.Write(leafSPKIRaw)

	binary.LittleEndian.PutUint32(u32[:], uint32(len(canonicalSNI)))
	mac.Write(u32[:])
	mac.Write([]byte(canonicalSNI))

	binary.LittleEndian.PutUint64(u64[:], uint64(notBeforeUnix))
	mac.Write(u64[:])
	binary.LittleEndian.PutUint64(u64[:], uint64(notAfterUnix))
	mac.Write(u64[:])

	binary.LittleEndian.PutUint64(u64[:], macGen)
	mac.Write(u64[:])

	mac.Write([]byte{flags})

	binary.LittleEndian.PutUint32(u32[:], uint32(len(tail)))
	mac.Write(u32[:])
	mac.Write(tail)

	var out [sha256.Size]byte
	mac.Sum(out[:0])
	return out
}

package main

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509/pkix"
	"encoding/asn1"
	"encoding/binary"
	"errors"
	"net"
	"strings"
	"sync"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
)

const (
	axiomShadowExtMagic         = "AXSH"
	axiomShadowExtVersion       = 1
	axiomShadowFlagHasChain     = 1 << 0
	axiomShadowFlagHasSCTs      = 1 << 1
	axiomShadowFlagHasOCSP      = 1 << 2
	axiomShadowFlagIPTarget     = 1 << 3
	axiomShadowHeaderSize       = 48
	axiomShadowMaxExtSize       = 16384
	axiomShadowMaxChainBudget   = 12288
	axiomShadowMaxCertCount     = 6
	axiomShadowMaxSCTListSize   = 4096
	axiomShadowMaxOCSPSize      = 8192
	axiomShadowTranscriptPrefix = "axiomcap-shadow-v1\x00"

	upstreamCacheMaxEntries = 256
	upstreamCacheTTL        = 15 * time.Minute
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

	// Select upstream certificates respecting count (<=6) and chain budget (<=12 KiB).
	var certs [][]byte
	if !bundle.failed && len(bundle.certs) > 0 {
		chainBytes := 0
		for _, der := range bundle.certs {
			if len(certs) >= axiomShadowMaxCertCount {
				break
			}
			if len(der) == 0 || len(der) > axiomShadowMaxChainBudget {
				if len(certs) == 0 {
					// Even leaf exceeds 12 KiB: skip embedding upstream chain.
					break
				}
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

	// Enforce hard 16 KiB cap on total extnValue size.
	tailSize := func() int {
		sz := 2 // chain_count + reserved2
		for _, der := range certs {
			sz += 2 + len(der)
		}
		sz += 2 + len(sctList)
		sz += 2 + len(ocsp)
		return sz
	}
	if axiomShadowHeaderSize+tailSize() > axiomShadowMaxExtSize {
		ocsp = nil
	}
	if axiomShadowHeaderSize+tailSize() > axiomShadowMaxExtSize {
		sctList = nil
	}
	for len(certs) > 0 && axiomShadowHeaderSize+tailSize() > axiomShadowMaxExtSize {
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

	totalLen := axiomShadowHeaderSize + tailSize()
	extVal := make([]byte, totalLen)
	copy(extVal[0:4], axiomShadowExtMagic)
	extVal[4] = axiomShadowExtVersion
	extVal[5] = flags
	extVal[6] = 0
	extVal[7] = 0
	binary.LittleEndian.PutUint64(extVal[8:16], macGen)

	off := axiomShadowHeaderSize
	extVal[off] = uint8(len(certs))
	extVal[off+1] = 0 // reserved2
	off += 2
	for _, der := range certs {
		binary.LittleEndian.PutUint16(extVal[off:off+2], uint16(len(der)))
		off += 2
		copy(extVal[off:off+len(der)], der)
		off += len(der)
	}
	binary.LittleEndian.PutUint16(extVal[off:off+2], uint16(len(sctList)))
	off += 2
	copy(extVal[off:off+len(sctList)], sctList)
	off += len(sctList)
	binary.LittleEndian.PutUint16(extVal[off:off+2], uint16(len(ocsp)))
	off += 2
	copy(extVal[off:off+len(ocsp)], ocsp)
	off += len(ocsp)

	tail := extVal[axiomShadowHeaderSize:off]
	tag := computeAxiomShadowHMAC(macKey, leafSPKIRaw, canonicalTarget, notBeforeUnix, notAfterUnix, macGen, flags, tail)
	copy(extVal[16:48], tag[:])

	return pkix.Extension{
		Id:       oidAxiomShadowExt,
		Critical: false,
		Value:    extVal,
	}, nil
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

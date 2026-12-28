package main

import (
	"context"
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"errors"
	"io"
	"math/big"
	"net"
	"strings"
	"sync"
	"time"
)

// The signing key stays in Android Keystore. Only the public key (and its
// SHA-256 SPKI hash) and SHA-256 digests of certificates cross the bridge.
type caSigner struct {
	key     crypto.PublicKey
	keyHash [sha256.Size]byte
	sign    func(keyHash, digest []byte) ([]byte, error)
}

func (s caSigner) Public() crypto.PublicKey { return s.key }
func (s caSigner) Sign(_ io.Reader, digest []byte, opts crypto.SignerOpts) ([]byte, error) {
	if opts.HashFunc() != crypto.SHA256 || len(digest) != crypto.SHA256.Size() || s.sign == nil {
		return nil, errors.New("HTTPS 抓包证书签名不可用")
	}
	return s.sign(s.keyHash[:], digest)
}

func (e *Engine) issueCA(public []byte) ([]byte, error) {
	key, err := x509.ParsePKIXPublicKey(public)
	if err != nil {
		return nil, err
	}
	now := time.Now()
	root := &x509.Certificate{
		SerialNumber: big.NewInt(now.UnixNano()), Subject: pkix.Name{CommonName: "AxiomCapCa"},
		NotBefore: now.Add(-time.Hour), NotAfter: now.AddDate(99, 0, 0),
		IsCA: true, BasicConstraintsValid: true, MaxPathLenZero: true, KeyUsage: x509.KeyUsageCertSign,
	}
	return x509.CreateCertificate(rand.Reader, root, root, key, caSigner{key, sha256.Sum256(public), e.signDigest})
}

type cachedLeaf struct {
	cert      *tls.Certificate
	expiresAt time.Time
	degraded  bool
}

// Each capture owns a bounded cache. Leaf keys never outlive the session.
type axiomCapCA struct {
	root     *x509.Certificate
	signer   caSigner
	macKey   []byte
	macGen   uint64
	upstream *upstreamCertCache
	epoch    uint64
	mu       sync.Mutex
	leaves   map[string]cachedLeaf
}

func (ca *axiomCapCA) now() time.Time {
	if ca != nil && ca.upstream != nil && ca.upstream.nowFn != nil {
		return ca.upstream.nowFn()
	}
	return time.Now()
}

func (ca *axiomCapCA) hasShadowMac() bool {
	if ca == nil {
		return false
	}
	ca.mu.Lock()
	defer ca.mu.Unlock()
	return len(ca.macKey) == 32
}

// setShadowMac updates or clears the active session MAC key for an in-progress
// capture and invalidates cached MITM leaves so subsequent handshakes immediately
// pick up the new AxiomShadowExt state.
func (ca *axiomCapCA) setShadowMac(macKey []byte, macGen uint64) {
	if ca == nil {
		return
	}
	ca.mu.Lock()
	defer ca.mu.Unlock()
	for i := range ca.macKey {
		ca.macKey[i] = 0
	}
	if len(macKey) == 32 {
		ca.macKey = append([]byte(nil), macKey...)
		ca.macGen = macGen
		if ca.upstream == nil {
			ca.upstream = newUpstreamCertCache()
		}
	} else {
		ca.macKey = nil
		ca.macGen = 0
	}
	ca.epoch++
	clear(ca.leaves)
}

func (e *Engine) captureCA(c Config, der []byte) (*axiomCapCA, error) {
	if !c.HTTPS || c.Mode != "debug" {
		return nil, nil
	}
	root, err := x509.ParseCertificate(der)
	if err != nil || !root.IsCA || root.CheckSignatureFrom(root) != nil {
		return nil, errors.New("请先导出并信任 AxiomCap HTTPS 抓包证书")
	}
	now := time.Now()
	if now.Before(root.NotBefore) || !now.Before(root.NotAfter) {
		return nil, errors.New("HTTPS 抓包证书不在有效期内，请检查时间或重新导出并安装")
	}
	ca := &axiomCapCA{
		root:   root,
		signer: caSigner{root.PublicKey, sha256.Sum256(root.RawSubjectPublicKeyInfo), e.signDigest},
		leaves: make(map[string]cachedLeaf),
	}
	if len(c.UnpinMacKey) == 32 {
		ca.macKey = append([]byte(nil), c.UnpinMacKey...)
		ca.macGen = c.UnpinMacGen
		ca.upstream = newUpstreamCertCache()
	}
	return ca, nil
}

func validServerName(host string) bool {
	if len(host) == 0 || len(host) > 253 || net.ParseIP(host) != nil {
		return false
	}
	for _, label := range strings.Split(host, ".") {
		if len(label) == 0 || len(label) > 63 || label[0] == '-' || label[len(label)-1] == '-' {
			return false
		}
		for _, ch := range label {
			if !(ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '-') {
				return false
			}
		}
	}
	return true
}

func copyUpstreamSANs(bundle upstreamBundle, primaryIP, extraIP net.IP) (ips []net.IP, dnsNames []string) {
	const (
		maxIPs = 16
		maxDNS = 32
	)
	ips = []net.IP{primaryIP}
	seenIP := map[string]bool{primaryIP.String(): true}
	addIP := func(raw net.IP) {
		if len(ips) >= maxIPs {
			return
		}
		ip := canonicalIP(raw.String())
		if ip == nil {
			return
		}
		s := ip.String()
		if seenIP[s] {
			return
		}
		seenIP[s] = true
		ips = append(ips, ip)
	}
	if extraIP != nil {
		addIP(extraIP)
	}
	if bundle.failed || len(bundle.certs) == 0 {
		return ips, nil
	}
	leaf, err := x509.ParseCertificate(bundle.certs[0])
	if err != nil {
		return ips, nil
	}
	for _, rawIP := range leaf.IPAddresses {
		addIP(rawIP)
	}
	seenDNS := map[string]bool{}
	addDNS := func(rawName string) {
		if len(dnsNames) >= maxDNS {
			return
		}
		name := domain(rawName)
		if name == "" || seenDNS[name] {
			return
		}
		valid := validServerName(name)
		if !valid && strings.HasPrefix(name, "*.") {
			rest := strings.TrimPrefix(name, "*.")
			valid = validServerName(rest) && strings.Contains(rest, ".")
		}
		if !valid {
			return
		}
		seenDNS[name] = true
		dnsNames = append(dnsNames, name)
	}
	for _, rawName := range leaf.DNSNames {
		addDNS(rawName)
	}
	if len(dnsNames) == 0 {
		if cn := domain(leaf.Subject.CommonName); validServerName(cn) && strings.Contains(cn, ".") {
			addDNS(cn)
		}
	}
	return ips, dnsNames
}

func (ca *axiomCapCA) certificateForFlow(ctx context.Context, destAddr string, hello *tls.ClientHelloInfo, allowQUIC bool) (*tls.Certificate, error) {
	return ca.certificateForFlowViaProxy(ctx, destAddr, hello, allowQUIC, nil)
}

func (ca *axiomCapCA) certificateForFlowViaProxy(ctx context.Context, destAddr string, hello *tls.ClientHelloInfo, allowQUIC bool, proxy *proxyUpstream) (*tls.Certificate, error) {
	rawHost := domain(hello.ServerName)
	isIPTarget := false
	var destIP, sniIP net.IP
	target := rawHost
	cacheKey := ""
	if validServerName(rawHost) {
		cacheKey = destAddr + "|" + rawHost
	} else if rawHost == "" || canonicalIP(rawHost) != nil {
		sniIP = canonicalIP(rawHost)
		if destHost, _, err := net.SplitHostPort(destAddr); err == nil {
			destIP = canonicalIP(destHost)
		}
		if destIP == nil {
			destIP = sniIP
		}
		if destIP == nil {
			return nil, errors.New("无效的 TLS 服务器名称")
		}
		isIPTarget = true
		target = destIP.String()
		cacheKey = destAddr + "|ip|" + target
		if sniIP != nil && !sniIP.Equal(destIP) {
			cacheKey += "|" + sniIP.String()
		}
	} else {
		return nil, errors.New("无效的 TLS 服务器名称")
	}
	if proxy != nil && proxy.addr != "" {
		cacheKey = proxy.addr + "|" + cacheKey
	}

	ca.mu.Lock()
	now := ca.now()
	if now.Before(ca.root.NotBefore) || !now.Before(ca.root.NotAfter) {
		ca.mu.Unlock()
		return nil, errors.New("HTTPS 抓包证书不在有效期内")
	}
	if cached, ok := ca.leaves[cacheKey]; ok && cached.cert != nil &&
		!now.Before(cached.cert.Leaf.NotBefore) && now.Before(cached.cert.Leaf.NotAfter) &&
		now.Before(cached.expiresAt) {
		ca.mu.Unlock()
		return cached.cert, nil
	}
	epoch := ca.epoch
	var macKey []byte
	if len(ca.macKey) == 32 {
		macKey = append([]byte(nil), ca.macKey...)
	}
	macGen := ca.macGen
	if isIPTarget && ca.upstream == nil {
		ca.upstream = newUpstreamCertCache()
	}
	upstream := ca.upstream
	ca.mu.Unlock()

	var bundle upstreamBundle
	degraded := false
	if len(macKey) == 32 || isIPTarget {
		if destAddr != "" && upstream != nil {
			probeSNI := target
			if isIPTarget {
				probeSNI = ""
			}
			bundle = upstream.lookupViaProxy(ctx, destAddr, probeSNI, allowQUIC, proxy)
		} else {
			bundle = upstreamBundle{failed: true}
		}
		degraded = bundle.failed
	}

	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	notBefore := now.Add(-time.Minute).UTC().Truncate(time.Second)
	notAfter := now.Add(24 * time.Hour).UTC().Truncate(time.Second)
	if notAfter.After(ca.root.NotAfter) {
		notAfter = ca.root.NotAfter.UTC().Truncate(time.Second)
	}
	var dnsNames []string
	var ipAddrs []net.IP
	if isIPTarget {
		ipAddrs, dnsNames = copyUpstreamSANs(bundle, destIP, sniIP)
	} else {
		dnsNames = []string{target}
	}
	leaf := &x509.Certificate{
		SerialNumber: big.NewInt(now.UnixNano()), DNSNames: dnsNames, IPAddresses: ipAddrs,
		NotBefore: notBefore, NotAfter: notAfter,
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	if len(macKey) == 32 {
		spkiRaw, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
		if err != nil {
			return nil, err
		}
		ext, err := buildAxiomShadowExtensionWithFlags(
			macKey,
			macGen,
			spkiRaw,
			target,
			isIPTarget,
			notBefore.Unix(),
			notAfter.Unix(),
			bundle,
		)
		if err != nil {
			return nil, err
		}
		leaf.ExtraExtensions = append(leaf.ExtraExtensions, ext)
	}
	der, err := x509.CreateCertificate(rand.Reader, leaf, ca.root, &key.PublicKey, ca.signer)
	if err != nil {
		return nil, err
	}
	parsed, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, err
	}
	cert := &tls.Certificate{Certificate: [][]byte{der, ca.root.Raw}, PrivateKey: key, Leaf: parsed}

	expiresAt := parsed.NotAfter
	if degraded {
		baseTime := bundle.fetchedAt
		if baseTime.IsZero() {
			baseTime = ca.now()
		}
		shortExpiry := baseTime.Add(upstreamNegativeTTL)
		if shortExpiry.Before(expiresAt) {
			expiresAt = shortExpiry
		}
	}

	ca.mu.Lock()
	defer ca.mu.Unlock()
	if ca.epoch != epoch {
		return cert, nil
	}
	now = ca.now()
	if existing, ok := ca.leaves[cacheKey]; ok && existing.cert != nil &&
		!now.Before(existing.cert.Leaf.NotBefore) && now.Before(existing.cert.Leaf.NotAfter) &&
		now.Before(existing.expiresAt) {
		if !existing.degraded || degraded {
			return existing.cert, nil
		}
	}
	if now.Before(expiresAt) {
		if len(ca.leaves) >= 128 {
			for name := range ca.leaves {
				delete(ca.leaves, name)
				break
			}
		}
		ca.leaves[cacheKey] = cachedLeaf{
			cert:      cert,
			expiresAt: expiresAt,
			degraded:  degraded,
		}
	}
	return cert, nil
}

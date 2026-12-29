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
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"
	"math/big"
	"net"
	"strconv"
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
	shmSerial [16]byte
	shmFlags  uint8
	shmTag    [sha256.Size]byte
	shmTail   []byte
}

type inflightLeaf struct {
	done      chan struct{}
	leaderPkg string
	entry     *cachedLeaf
	cert      *tls.Certificate
	err       error
}

// Each capture owns a bounded cache. Leaf keys never outlive the session.
type axiomCapCA struct {
	root            *x509.Certificate
	signer          caSigner
	macKey          []byte
	macGen          uint64
	bundleTransport string
	bundleDir       string
	upstream        *upstreamCertCache
	onKeystoreSign  func()
	epoch           uint64
	mu              sync.Mutex
	leaves          map[string]*cachedLeaf
	inflight        map[string]*inflightLeaf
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

func (ca *axiomCapCA) setBundleTransport(transport, dir string) {
	if ca == nil {
		return
	}
	ca.mu.Lock()
	defer ca.mu.Unlock()
	if transport == "shm" && dir != "" {
		ca.bundleTransport = "shm"
		ca.bundleDir = dir
	} else {
		ca.bundleTransport = "ext"
		ca.bundleDir = dir
	}
}

// setShadowMac updates or clears the active session MAC key for an in-progress
// capture and invalidates cached MITM leaves so subsequent handshakes immediately
// pick up the new shadow state.
func (ca *axiomCapCA) setShadowMac(macKey []byte, macGen uint64) {
	if ca == nil {
		return
	}
	ca.mu.Lock()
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
	clear(ca.inflight)
	dir := ca.bundleDir
	keepGen := ca.macGen
	ca.mu.Unlock()
	if dir != "" {
		cleanupOldBundleDirs(dir, keepGen)
	}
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
		root:            root,
		signer:          caSigner{root.PublicKey, sha256.Sum256(root.RawSubjectPublicKeyInfo), e.signDigest},
		bundleTransport: c.bundleTransportMode(),
		bundleDir:       c.BundleDir,
		onKeystoreSign:  func() { e.metrics.leafKeystoreSignCount.Add(1) },
		leaves:          make(map[string]*cachedLeaf),
		inflight:        make(map[string]*inflightLeaf),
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

func hashUpstreamBundle(bundle upstreamBundle) string {
	h := sha256.New()
	var u32 [4]byte
	if bundle.failed {
		h.Write([]byte{1})
	} else {
		h.Write([]byte{0})
	}
	binary.LittleEndian.PutUint32(u32[:], uint32(len(bundle.certs)))
	h.Write(u32[:])
	for _, c := range bundle.certs {
		binary.LittleEndian.PutUint32(u32[:], uint32(len(c)))
		h.Write(u32[:])
		h.Write(c)
	}
	binary.LittleEndian.PutUint32(u32[:], uint32(len(bundle.sctList)))
	h.Write(u32[:])
	h.Write(bundle.sctList)
	binary.LittleEndian.PutUint32(u32[:], uint32(len(bundle.ocsp)))
	h.Write(u32[:])
	h.Write(bundle.ocsp)
	sum := h.Sum(nil)
	return hex.EncodeToString(sum[:16])
}

type leafTargetInfo struct {
	target     string
	isIPTarget bool
	destIP     net.IP
	sniIP      net.IP
	baseKey    string
}

func resolveLeafTarget(destAddr string, serverName string, proxy *proxyUpstream) (leafTargetInfo, error) {
	rawHost := domain(serverName)
	var info leafTargetInfo
	if validServerName(rawHost) {
		info.target = rawHost
		info.baseKey = destAddr + "|" + rawHost
	} else if rawHost == "" || canonicalIP(rawHost) != nil {
		info.sniIP = canonicalIP(rawHost)
		if destHost, _, err := net.SplitHostPort(destAddr); err == nil {
			info.destIP = canonicalIP(destHost)
		}
		if info.destIP == nil {
			info.destIP = info.sniIP
		}
		if info.destIP == nil {
			return leafTargetInfo{}, errors.New("无效的 TLS 服务器名称")
		}
		info.isIPTarget = true
		info.target = info.destIP.String()
		info.baseKey = destAddr + "|ip|" + info.target
		if info.sniIP != nil && !info.sniIP.Equal(info.destIP) {
			info.baseKey += "|" + info.sniIP.String()
		}
	} else {
		return leafTargetInfo{}, errors.New("无效的 TLS 服务器名称")
	}
	if proxy != nil && proxy.addr != "" {
		info.baseKey = proxy.addr + "|" + info.baseKey
	}
	return info, nil
}

func (ca *axiomCapCA) certificateForFlow(ctx context.Context, destAddr string, hello *tls.ClientHelloInfo, allowQUIC bool) (*tls.Certificate, error) {
	return ca.certificateForFlowViaProxy(ctx, destAddr, hello, allowQUIC, nil)
}

func (ca *axiomCapCA) certificateForFlowViaProxy(ctx context.Context, destAddr string, hello *tls.ClientHelloInfo, allowQUIC bool, proxy *proxyUpstream) (*tls.Certificate, error) {
	info, err := resolveLeafTarget(destAddr, hello.ServerName, proxy)
	if err != nil {
		return nil, err
	}

	ca.mu.Lock()
	now := ca.now()
	if now.Before(ca.root.NotBefore) || !now.Before(ca.root.NotAfter) {
		ca.mu.Unlock()
		return nil, errors.New("HTTPS 抓包证书不在有效期内")
	}
	// Legacy probe path fast cache (keyed by baseKey when not bound to a fresh preconnect bundle).
	if cached, ok := ca.leaves[info.baseKey]; ok && cached != nil && cached.cert != nil &&
		!now.Before(cached.cert.Leaf.NotBefore) && now.Before(cached.cert.Leaf.NotAfter) &&
		now.Before(cached.expiresAt) {
		ca.mu.Unlock()
		return cached.cert, nil
	}
	hasMac := len(ca.macKey) == 32
	if info.isIPTarget && ca.upstream == nil {
		ca.upstream = newUpstreamCertCache()
	}
	upstream := ca.upstream
	ca.mu.Unlock()

	var bundle upstreamBundle
	if hasMac || info.isIPTarget {
		if destAddr != "" && upstream != nil {
			probeSNI := info.target
			if info.isIPTarget {
				probeSNI = ""
			}
			bundle = upstream.lookupViaProxy(ctx, destAddr, probeSNI, allowQUIC, proxy)
		} else {
			bundle = upstreamBundle{failed: true}
		}
	}

	cert, err := ca.issueLeafWithBundle(info, bundle, "", true)
	if err != nil {
		return nil, err
	}
	return cert, nil
}

// issueLeafForPreconnect issues or reuses a cached MITM leaf bound to the exact
// upstreamBundle captured on this connection's preconnect handshake (§6.3).
// Reusing by (baseKey, macGen, bundleHash) avoids redundant Android Keystore TEE
// signatures while guaranteeing 100% consistency when upstream rotates certificates.
func (ca *axiomCapCA) issueLeafForPreconnect(
	destAddr string,
	serverName string,
	proxy *proxyUpstream,
	bundle upstreamBundle,
	pkgName string,
) (*tls.Certificate, error) {
	info, err := resolveLeafTarget(destAddr, serverName, proxy)
	if err != nil {
		return nil, err
	}
	return ca.issueLeafWithBundle(info, bundle, pkgName, false)
}

func (ca *axiomCapCA) issueLeafWithBundle(
	info leafTargetInfo,
	bundle upstreamBundle,
	pkgName string,
	storeUnderBaseKey bool,
) (*tls.Certificate, error) {
	ca.mu.Lock()
	now := ca.now()
	if now.Before(ca.root.NotBefore) || !now.Before(ca.root.NotAfter) {
		ca.mu.Unlock()
		return nil, errors.New("HTTPS 抓包证书不在有效期内")
	}
	epoch := ca.epoch
	var macKey []byte
	if len(ca.macKey) == 32 {
		macKey = append([]byte(nil), ca.macKey...)
	}
	macGen := ca.macGen
	transport := ca.bundleTransport
	bundleDir := ca.bundleDir
	useShm := len(macKey) == 32 && transport == "shm" && bundleDir != "" && validBundlePackageSegment(pkgName)
	modeTag := "ext"
	if useShm {
		modeTag = "shm"
	}
	degraded := (len(macKey) == 32 || info.isIPTarget) && bundle.failed
	cacheKey := info.baseKey
	if !storeUnderBaseKey {
		cacheKey = info.baseKey + "|" + strconv.FormatUint(macGen, 10) + "|" + modeTag + "|" + hashUpstreamBundle(bundle)
	}
	if cached, ok := ca.leaves[cacheKey]; ok && cached != nil && cached.cert != nil &&
		!now.Before(cached.cert.Leaf.NotBefore) && now.Before(cached.cert.Leaf.NotAfter) &&
		now.Before(cached.expiresAt) && (!cached.degraded || degraded) {
		needShmWrite := useShm && len(cached.shmTail) > 0
		serial16 := cached.shmSerial
		shmFlags := cached.shmFlags
		shmTag := cached.shmTag
		shmTail := cached.shmTail
		cert := cached.cert
		ca.mu.Unlock()
		if needShmWrite {
			// Always re-spool on SHM cache hit so restarted processes, late-attached
			// multi-process workers, and evicted 32-slot ring entries receive the bundle.
			_ = writeBundleShmFile(bundleDir, macGen, pkgName, serial16, shmFlags, shmTag, shmTail)
		}
		return cert, nil
	}
	if ca.inflight == nil {
		ca.inflight = make(map[string]*inflightLeaf)
	}
	if flight, ok := ca.inflight[cacheKey]; ok {
		ca.mu.Unlock()
		<-flight.done
		if flight.err != nil {
			return nil, flight.err
		}
		if useShm && flight.entry != nil && len(flight.entry.shmTail) > 0 && pkgName != flight.leaderPkg {
			_ = writeBundleShmFile(
				bundleDir, macGen, pkgName,
				flight.entry.shmSerial, flight.entry.shmFlags, flight.entry.shmTag, flight.entry.shmTail,
			)
		}
		return flight.cert, nil
	}
	flight := &inflightLeaf{
		done:      make(chan struct{}),
		leaderPkg: pkgName,
	}
	ca.inflight[cacheKey] = flight
	ca.mu.Unlock()

	completed := false
	defer func() {
		if completed {
			return
		}
		ca.mu.Lock()
		if ca.inflight[cacheKey] == flight {
			delete(ca.inflight, cacheKey)
		}
		ca.mu.Unlock()
		close(flight.done)
	}()

	entry, cert, err := ca.signLeafWithBundle(
		info, bundle, now, macKey, macGen, useShm, bundleDir, pkgName, degraded,
	)

	ca.mu.Lock()
	if err == nil && ca.epoch == epoch {
		now = ca.now()
		if existing, ok := ca.leaves[cacheKey]; ok && existing != nil && existing.cert != nil &&
			!now.Before(existing.cert.Leaf.NotBefore) && now.Before(existing.cert.Leaf.NotAfter) &&
			now.Before(existing.expiresAt) && (!existing.degraded || degraded) {
			entry = existing
			cert = existing.cert
		} else if now.Before(entry.expiresAt) {
			if len(ca.leaves) >= 128 {
				for name := range ca.leaves {
					delete(ca.leaves, name)
					break
				}
			}
			ca.leaves[cacheKey] = entry
		}
	}
	flight.entry = entry
	flight.cert = cert
	flight.err = err
	if ca.inflight[cacheKey] == flight {
		delete(ca.inflight, cacheKey)
	}
	completed = true
	ca.mu.Unlock()
	close(flight.done)
	return cert, err
}

func (ca *axiomCapCA) signLeafWithBundle(
	info leafTargetInfo,
	bundle upstreamBundle,
	now time.Time,
	macKey []byte,
	macGen uint64,
	useShm bool,
	bundleDir string,
	pkgName string,
	degraded bool,
) (*cachedLeaf, *tls.Certificate, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, nil, err
	}
	serial16, serialBig, err := generateCanonicalSerial16()
	if err != nil {
		return nil, nil, err
	}
	notBefore := now.Add(-time.Minute).UTC().Truncate(time.Second)
	notAfter := now.Add(24 * time.Hour).UTC().Truncate(time.Second)
	if notAfter.After(ca.root.NotAfter) {
		notAfter = ca.root.NotAfter.UTC().Truncate(time.Second)
	}
	var dnsNames []string
	var ipAddrs []net.IP
	if info.isIPTarget {
		ipAddrs, dnsNames = copyUpstreamSANs(bundle, info.destIP, info.sniIP)
	} else {
		dnsNames = []string{info.target}
	}
	leaf := &x509.Certificate{
		SerialNumber: serialBig, DNSNames: dnsNames, IPAddresses: ipAddrs,
		NotBefore: notBefore, NotAfter: notAfter,
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}

	var shmFlags uint8
	var shmTag [sha256.Size]byte
	var shmTail []byte
	wroteShm := false

	if len(macKey) == 32 {
		spkiRaw, err := x509.MarshalPKIXPublicKey(&key.PublicKey)
		if err != nil {
			return nil, nil, err
		}
		if useShm {
			shmFlags, shmTail = packShadowBundleTail(bundle, info.isIPTarget, axiomShadowMaxBundleTailSize)
			shmTag = computeAxiomShadowHMACV2(
				macKey,
				spkiRaw,
				info.target,
				notBefore.Unix(),
				notAfter.Unix(),
				macGen,
				serial16,
				shmFlags,
				shmTail,
			)
			if err := writeBundleShmFile(bundleDir, macGen, pkgName, serial16, shmFlags, shmTag, shmTail); err == nil {
				wroteShm = true
			} else {
				// Graceful fallback to embedded extension if disk write fails.
				shmTail = nil
				ext, extErr := buildAxiomShadowExtensionWithFlags(
					macKey, macGen, spkiRaw, info.target, info.isIPTarget,
					notBefore.Unix(), notAfter.Unix(), bundle,
				)
				if extErr != nil {
					return nil, nil, extErr
				}
				leaf.ExtraExtensions = append(leaf.ExtraExtensions, ext)
			}
		} else {
			ext, err := buildAxiomShadowExtensionWithFlags(
				macKey,
				macGen,
				spkiRaw,
				info.target,
				info.isIPTarget,
				notBefore.Unix(),
				notAfter.Unix(),
				bundle,
			)
			if err != nil {
				return nil, nil, err
			}
			leaf.ExtraExtensions = append(leaf.ExtraExtensions, ext)
		}
	}

	if ca.onKeystoreSign != nil {
		ca.onKeystoreSign()
	}
	der, err := x509.CreateCertificate(rand.Reader, leaf, ca.root, &key.PublicKey, ca.signer)
	if err != nil {
		return nil, nil, err
	}
	parsed, err := x509.ParseCertificate(der)
	if err != nil {
		return nil, nil, err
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

	entry := &cachedLeaf{
		cert:      cert,
		expiresAt: expiresAt,
		degraded:  degraded,
	}
	if wroteShm {
		entry.shmSerial = serial16
		entry.shmFlags = shmFlags
		entry.shmTag = shmTag
		entry.shmTail = shmTail
	}
	return entry, cert, nil
}

package main

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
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

// The signing key stays in Android Keystore. Only the public key and
// SHA-256 digests of certificates cross the bridge.
type caSigner struct {
	key  crypto.PublicKey
	sign func([]byte) ([]byte, error)
}

func (s caSigner) Public() crypto.PublicKey { return s.key }
func (s caSigner) Sign(_ io.Reader, digest []byte, opts crypto.SignerOpts) ([]byte, error) {
	if opts.HashFunc() != crypto.SHA256 || len(digest) != crypto.SHA256.Size() || s.sign == nil {
		return nil, errors.New("HTTPS 抓包证书签名不可用")
	}
	return s.sign(digest)
}

func (e *Engine) issueCA(public []byte) ([]byte, error) {
	key, err := x509.ParsePKIXPublicKey(public)
	if err != nil {
		return nil, err
	}
	now := time.Now()
	root := &x509.Certificate{
		SerialNumber: big.NewInt(now.UnixNano()), Subject: pkix.Name{CommonName: "AxiomCap Debug CA"},
		NotBefore: now.Add(-time.Hour), NotAfter: now.Add(30 * 24 * time.Hour),
		IsCA: true, BasicConstraintsValid: true, MaxPathLenZero: true, KeyUsage: x509.KeyUsageCertSign,
	}
	return x509.CreateCertificate(rand.Reader, root, root, key, caSigner{key, e.signDigest})
}

// Each capture owns a bounded cache. No leaf key is persisted or shared
// with the next target application.
type debugCA struct {
	root   *x509.Certificate
	signer caSigner
	mu     sync.Mutex
	leaves map[string]*tls.Certificate
}

func (e *Engine) captureCA(c Config, der []byte) (*debugCA, error) {
	if !c.HTTPS || c.Mode != "debug" {
		return nil, nil
	}
	if c.Target == "" {
		return nil, errors.New("HTTPS 抓包需要指定应用")
	}
	root, err := x509.ParseCertificate(der)
	if err != nil || !root.IsCA || root.CheckSignatureFrom(root) != nil {
		return nil, errors.New("请先导出并信任 AxiomCap HTTPS 抓包证书")
	}
	now := time.Now()
	if now.Before(root.NotBefore) || !now.Before(root.NotAfter) {
		return nil, errors.New("HTTPS 抓包证书不在有效期内，请检查时间或重新导出并安装")
	}
	return &debugCA{root: root, signer: caSigner{root.PublicKey, e.signDigest}, leaves: make(map[string]*tls.Certificate)}, nil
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

func (ca *debugCA) certificate(hello *tls.ClientHelloInfo) (*tls.Certificate, error) {
	host := domain(hello.ServerName)
	if !validServerName(host) {
		return nil, errors.New("无效的 TLS 服务器名称")
	}
	ca.mu.Lock()
	defer ca.mu.Unlock()
	now := time.Now()
	if now.Before(ca.root.NotBefore) || !now.Before(ca.root.NotAfter) {
		return nil, errors.New("HTTPS 抓包证书不在有效期内")
	}
	if cached := ca.leaves[host]; cached != nil && !now.Before(cached.Leaf.NotBefore) && now.Before(cached.Leaf.NotAfter) {
		return cached, nil
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, err
	}
	leaf := &x509.Certificate{
		SerialNumber: big.NewInt(now.UnixNano()), DNSNames: []string{host},
		NotBefore: now.Add(-time.Minute), NotAfter: now.Add(24 * time.Hour),
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	if leaf.NotAfter.After(ca.root.NotAfter) {
		leaf.NotAfter = ca.root.NotAfter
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
	if len(ca.leaves) >= 128 {
		for name := range ca.leaves {
			delete(ca.leaves, name)
			break
		}
	}
	ca.leaves[host] = cert
	return cert, nil
}

package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"fmt"
	"math/big"
	"os"
	"path/filepath"
	"strings"
	"time"
)

// Issue one leaf for one development hostname. Only the leaf key is retained.
// The CA key is never written to disk or exposed to Android clients.
func certificate(dir, host string, generate bool) (*tls.Certificate, string, error) {
	host = domain(host)
	if dir == "" || !strings.Contains(host, ".") || strings.ContainsAny(host, "* /:@") || len(host) > 253 {
		return nil, "", fmt.Errorf("需要单个测试域名")
	}
	path := filepath.Join(dir, fmt.Sprintf("%x.pem", sha256.Sum256([]byte(host))))
	if blob, err := os.ReadFile(path); err == nil {
		pair, err := tls.X509KeyPair(blob, blob)
		if err == nil && len(pair.Certificate) == 2 && pair.Leaf != nil && time.Now().Before(pair.Leaf.NotAfter) && pair.Leaf.VerifyHostname(host) == nil {
			ca := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: pair.Certificate[1]})
			return &pair, string(ca), nil
		}
	}
	if !generate {
		return nil, "", fmt.Errorf("请先导出并在测试应用内信任该域名的调试证书")
	}
	now := time.Now()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, "", err
	}
	root := &x509.Certificate{SerialNumber: big.NewInt(now.UnixNano()), Subject: pkix.Name{CommonName: "AxiomCap Test · " + host},
		NotBefore: now.Add(-time.Hour), NotAfter: now.Add(30 * 24 * time.Hour), IsCA: true, BasicConstraintsValid: true,
		MaxPathLenZero: true, KeyUsage: x509.KeyUsageCertSign | x509.KeyUsageDigitalSignature,
		PermittedDNSDomainsCritical: true, PermittedDNSDomains: []string{host}}
	ca, err := x509.CreateCertificate(rand.Reader, root, root, &key.PublicKey, key)
	if err != nil {
		return nil, "", err
	}
	priv, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, "", err
	}
	leaf := &x509.Certificate{SerialNumber: big.NewInt(now.UnixNano() + 1), Subject: pkix.Name{CommonName: host},
		NotBefore: root.NotBefore, NotAfter: root.NotAfter, DNSNames: []string{host}, KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}}
	der, err := x509.CreateCertificate(rand.Reader, leaf, root, &priv.PublicKey, key)
	if err != nil {
		return nil, "", err
	}
	sk, err := x509.MarshalECPrivateKey(priv)
	if err != nil {
		return nil, "", err
	}
	blob := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	blob = append(blob, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: ca})...)
	blob = append(blob, pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: sk})...)
	if err := os.WriteFile(path, blob, 0600); err != nil {
		return nil, "", err
	}
	return certificate(dir, host, false)
}

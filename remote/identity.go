// Package remote implements the wire conventions shared by the Android host
// and the desktop connector. Identities are SHA-256 hashes of the public key,
// independent of certificate renewal, network address and display name.
package remote

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"errors"
	"time"
)

const Port = 9527
const Service = "_axiomcap._tcp"

var ErrIdentity = errors.New("device_identity_mismatch")

func ID(leaf *x509.Certificate) string {
	hash := sha256.Sum256(leaf.RawSubjectPublicKeyInfo)
	return hex.EncodeToString(hash[:])
}

func ValidID(id string) bool {
	raw, err := hex.DecodeString(id)
	return err == nil && len(raw) == sha256.Size && hex.EncodeToString(raw) == id
}

// Each side uses a dedicated signing key. No IP address, host name, system
// trust roots, capture CA or permanently valid leaf certificate is needed.
func Certificate(key crypto.Signer, usage x509.ExtKeyUsage) (tls.Certificate, error) {
	now := time.Now()
	template := &x509.Certificate{
		NotBefore: now.Add(-24 * time.Hour), NotAfter: now.AddDate(1, 0, 0),
		KeyUsage:    x509.KeyUsageDigitalSignature,
		ExtKeyUsage: []x509.ExtKeyUsage{usage},
	}
	der, err := x509.CreateCertificate(rand.Reader, template, template, key.Public(), key)
	if err != nil {
		return tls.Certificate{}, err
	}
	leaf, err := x509.ParseCertificate(der)
	if err != nil {
		return tls.Certificate{}, err
	}
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key, Leaf: leaf}, nil
}

// TLS checks CertificateVerify (possession of the private key). We additionally
// require a single self-signed leaf, the proper role and the paired public key.
// An empty pin is permitted only at the boundary where pairing is initiated.
func Verify(cs tls.ConnectionState, usage x509.ExtKeyUsage, pin string) error {
	if cs.Version != tls.VersionTLS13 || len(cs.PeerCertificates) != 1 {
		return ErrIdentity
	}
	leaf := cs.PeerCertificates[0]
	key, ok := leaf.PublicKey.(*ecdsa.PublicKey)
	if !ok || key.Curve != elliptic.P256() || leaf.IsCA || leaf.KeyUsage != x509.KeyUsageDigitalSignature ||
		len(leaf.ExtKeyUsage) != 1 || leaf.ExtKeyUsage[0] != usage || len(leaf.UnhandledCriticalExtensions) != 0 ||
		leaf.SignatureAlgorithm != x509.ECDSAWithSHA256 || time.Now().Before(leaf.NotBefore) || time.Now().After(leaf.NotAfter) ||
		pin != "" && ID(leaf) != pin ||
		leaf.CheckSignature(leaf.SignatureAlgorithm, leaf.RawTBSCertificate, leaf.Signature) != nil {
		return ErrIdentity
	}
	return nil
}

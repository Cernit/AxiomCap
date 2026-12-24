package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"errors"
	"net"
	"net/netip"
	"time"
)

// The Android host selects a physical link, never a host name or a wildcard.
// A malformed LAN request must not fall back to cleartext.
func remoteLANPrefix(link string) (netip.Prefix, error) {
	p, err := netip.ParsePrefix(link)
	if err != nil || !p.Addr().Is4() || !p.Addr().IsPrivate() ||
		!p.Masked().Addr().IsPrivate() || p.Bits() == 32 {
		return netip.Prefix{}, errors.New("请选择有私有 IPv4 地址的局域网")
	}
	return p, nil
}

// A fresh self-signed server leaf is pinned out of band for just this
// window. No capture CA, Android signing key or persistent key material.
func remoteIdentity(ip netip.Addr, expires time.Time) (*tls.Config, string, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return nil, "", err
	}
	leaf := &x509.Certificate{
		NotBefore: time.Now().Add(-time.Minute), NotAfter: expires,
		IPAddresses: []net.IP{ip.AsSlice()},
		KeyUsage:    x509.KeyUsageDigitalSignature,
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
	}
	der, err := x509.CreateCertificate(rand.Reader, leaf, leaf, &key.PublicKey, key)
	if err != nil {
		return nil, "", err
	}
	sum := sha256.Sum256(der)
	return &tls.Config{
		MinVersion: tls.VersionTLS13, SessionTicketsDisabled: true,
		Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: key}},
	}, hex.EncodeToString(sum[:]), nil
}

// Filter before TLS. Binding the local IP alone does not limit routed peers.
type subnetListener struct {
	net.Listener
	prefix netip.Prefix
}

func (l subnetListener) Accept() (net.Conn, error) {
	for {
		conn, err := l.Listener.Accept()
		if err != nil {
			return nil, err
		}
		addr := conn.RemoteAddr().(*net.TCPAddr).AddrPort().Addr().Unmap()
		if l.prefix.Contains(addr) {
			return conn, nil
		}
		_ = conn.Close()
	}
}

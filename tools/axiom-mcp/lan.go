package main

import (
	"bytes"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"errors"
	"net/http"
	"net/netip"
	"time"
)

var errIdentity = errors.New("device_identity_mismatch")

// The endpoint and fingerprint come exclusively from launch arguments, not
// tool calls, browser input, system proxies, redirects or name resolution.
func lanPhone(address, pin string) (*phone, error) {
	addr, err := netip.ParseAddrPort(address)
	if err != nil || !addr.Addr().Is4() || !addr.Addr().IsPrivate() || addr.Port() == 0 {
		return nil, errors.New("expected private IPv4:port")
	}
	fingerprint, err := hex.DecodeString(pin)
	if err != nil || len(fingerprint) != sha256.Size {
		return nil, errors.New("expected full SHA-256 fingerprint")
	}
	return &phone{
		origin: "https://" + addr.String(),
		client: phoneClient(pinnedTLS(addr.Addr().String(), fingerprint)),
	}, nil
}

func pinnedTLS(ip string, fingerprint []byte) *tls.Config {
	return &tls.Config{
		MinVersion: tls.VersionTLS13,
		// Replace public roots with exactly the leaf shown on the phone.
		// VerifyConnection runs during every handshake, before sending HTTP.
		InsecureSkipVerify: true,
		VerifyConnection: func(cs tls.ConnectionState) error {
			if len(cs.PeerCertificates) != 1 {
				return errIdentity
			}
			leaf := cs.PeerCertificates[0]
			sum := sha256.Sum256(leaf.Raw)
			if !bytes.Equal(sum[:], fingerprint) {
				return errIdentity
			}
			roots := x509.NewCertPool()
			roots.AddCert(leaf)
			if _, err := leaf.Verify(x509.VerifyOptions{DNSName: ip, Roots: roots}); err != nil {
				return errIdentity
			}
			return nil
		},
	}
}

func phoneClient(config *tls.Config) http.Client {
	return http.Client{
		Timeout:       10 * time.Second,
		Transport:     &http.Transport{TLSClientConfig: config, DisableCompression: true, DisableKeepAlives: true, MaxConnsPerHost: 12},
		CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
	}
}

//go:build !windows && !darwin

package main

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"errors"
	"os"
	"path/filepath"

	"dev.axiomcap/remote"
)

// On Unix without a platform key provider, keep the signing key separate
// from the public device list and reject symlinks or overly broad modes.
func platformSigner(dir, label string, create bool) (crypto.Signer, error) {
	path := filepath.Join(dir, label+".key")
	if create {
		key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			return nil, err
		}
		raw, err := x509.MarshalECPrivateKey(key)
		if err != nil {
			return nil, err
		}
		if err = remote.Save(path, raw); err != nil {
			return nil, err
		}
		return key, nil
	}
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Mode().Perm()&0077 != 0 {
		return nil, errors.New("电脑密钥不存在或权限过宽，需要仅当前用户可读")
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	return x509.ParseECPrivateKey(raw)
}

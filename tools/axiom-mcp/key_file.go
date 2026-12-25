package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/x509"
	"errors"
	"os"
	"path/filepath"
	"runtime"

	"dev.axiomcap/remote"
)

// Keep the original Linux file format on every desktop. Older macOS and
// Windows profiles have a label but no file. Only an explicit pairing may
// create a new key, under the same profile lock as the label.
func fileKey(dir, label string, allowCreate bool) (*ecdsa.PrivateKey, error) {
	path := filepath.Join(dir, label+".key")
	info, err := os.Lstat(path)
	if errors.Is(err, os.ErrNotExist) {
		if !allowCreate {
			return nil, errPair
		}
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
	if err != nil || !info.Mode().IsRegular() {
		return nil, errors.New("无法打开电脑私钥文件，需要普通文件")
	}
	// Windows uses inherited ACLs. Its synthetic mode bits do not describe
	// which accounts can read the file.
	if runtime.GOOS != "windows" && info.Mode().Perm()&0077 != 0 {
		return nil, errors.New("电脑私钥文件权限过宽，需要仅当前用户可读写")
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, errors.New("无法读取电脑私钥文件")
	}
	key, err := x509.ParseECPrivateKey(raw)
	if err != nil || key.Curve != elliptic.P256() {
		return nil, errors.New("电脑私钥文件无效，请恢复原文件")
	}
	return key, nil
}

//go:build darwin && cgo

package main

/*
#cgo CFLAGS: -fobjc-arc
#cgo LDFLAGS: -framework Foundation -framework Security -framework CoreFoundation
#include <stdlib.h>
#include <Security/Security.h>
SecKeyRef axiomKey(const char *, int, unsigned char *);
int axiomSign(SecKeyRef, const unsigned char *, unsigned char *);
*/
import "C"

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"errors"
	"io"
	"runtime"
	"unsafe"
)

type keychainSigner struct {
	public *ecdsa.PublicKey
	key    C.SecKeyRef
}

func platformSigner(_ string, label string, create bool) (crypto.Signer, error) {
	tag := C.CString("dev.axiomcap.pc." + label)
	defer C.free(unsafe.Pointer(tag))
	var raw [65]byte
	var generate C.int
	if create {
		generate = 1
	}
	key := C.axiomKey(tag, generate, (*C.uchar)(&raw[0]))
	if key == 0 {
		return nil, errors.New("无法打开 AxiomCap 的 macOS 钥匙串密钥，请检查钥匙串是否已解锁")
	}
	x, y := elliptic.Unmarshal(elliptic.P256(), raw[:])
	if x == nil {
		C.CFRelease(C.CFTypeRef(key))
		return nil, errIdentity
	}
	signer := &keychainSigner{public: &ecdsa.PublicKey{Curve: elliptic.P256(), X: x, Y: y}, key: key}
	runtime.AddCleanup(signer, func(k C.SecKeyRef) { C.CFRelease(C.CFTypeRef(k)) }, key)
	return signer, nil
}

func (k *keychainSigner) Public() crypto.PublicKey { return k.public }

func (k *keychainSigner) Sign(_ io.Reader, digest []byte, opts crypto.SignerOpts) ([]byte, error) {
	if opts.HashFunc() != crypto.SHA256 || len(digest) != 32 {
		return nil, errIdentity
	}
	var sig [72]byte
	n := C.axiomSign(k.key, (*C.uchar)(&digest[0]), (*C.uchar)(&sig[0]))
	runtime.KeepAlive(k)
	if n == 0 {
		return nil, errors.New("macOS 钥匙串签名失败")
	}
	return sig[:n], nil
}

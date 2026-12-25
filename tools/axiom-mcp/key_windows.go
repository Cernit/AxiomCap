package main

import (
	"crypto"
	"crypto/ecdsa"
	"crypto/elliptic"
	"encoding/asn1"
	"encoding/binary"
	"errors"
	"io"
	"math/big"
	"runtime"
	"unsafe"

	"golang.org/x/sys/windows"
)

var (
	ncrypt       = windows.NewLazySystemDLL("ncrypt.dll")
	openProvider = ncrypt.NewProc("NCryptOpenStorageProvider")
	openKey      = ncrypt.NewProc("NCryptOpenKey")
	createKey    = ncrypt.NewProc("NCryptCreatePersistedKey")
	finalizeKey  = ncrypt.NewProc("NCryptFinalizeKey")
	exportKey    = ncrypt.NewProc("NCryptExportKey")
	signHash     = ncrypt.NewProc("NCryptSignHash")
	freeObject   = ncrypt.NewProc("NCryptFreeObject")
)

type windowsSigner struct {
	public *ecdsa.PublicKey
	handle uintptr
}

func releaseCNG(h uintptr) { freeObject.Call(h) }

// CNG keys are per user, persisted by the provider and non-exportable by
// default. Prefer the TPM. Never create a replacement on an open failure.
func platformSigner(_ string, label string, create bool) (crypto.Signer, error) {
	for _, provider := range []string{"Microsoft Platform Crypto Provider", "Microsoft Software Key Storage Provider"} {
		if k := openCNG(provider, "AxiomCap-"+label, create); k != nil {
			return k, nil
		}
	}
	return nil, errors.New("无法打开 Windows 密钥存储中的 AxiomCap 密钥")
}

func openCNG(provider, label string, create bool) *windowsSigner {
	name, _ := windows.UTF16PtrFromString(provider)
	var h, key uintptr
	status, _, _ := openProvider.Call(uintptr(unsafe.Pointer(&h)), uintptr(unsafe.Pointer(name)), 0)
	if status != 0 {
		return nil
	}
	defer releaseCNG(h)
	id, _ := windows.UTF16PtrFromString(label)
	if create {
		alg, _ := windows.UTF16PtrFromString("ECDSA_P256")
		status, _, _ = createKey.Call(h, uintptr(unsafe.Pointer(&key)), uintptr(unsafe.Pointer(alg)), uintptr(unsafe.Pointer(id)), 0, 0)
		if status != 0 {
			return nil
		}
		status, _, _ = finalizeKey.Call(key, 0)
		if status != 0 {
			releaseCNG(key)
			return nil
		}
	} else {
		status, _, _ = openKey.Call(h, uintptr(unsafe.Pointer(&key)), uintptr(unsafe.Pointer(id)), 0, 0)
		if status != 0 {
			return nil
		}
	}
	var buf [72]byte
	var size uint32
	format, _ := windows.UTF16PtrFromString("ECCPUBLICBLOB")
	status, _, _ = exportKey.Call(key, 0, uintptr(unsafe.Pointer(format)), 0, uintptr(unsafe.Pointer(&buf[0])), uintptr(len(buf)), uintptr(unsafe.Pointer(&size)), 0)
	if status != 0 || size != 72 || string(buf[:4]) != "ECS1" || binary.LittleEndian.Uint32(buf[4:]) != 32 {
		releaseCNG(key)
		return nil
	}
	pub := &ecdsa.PublicKey{Curve: elliptic.P256(), X: new(big.Int).SetBytes(buf[8:40]), Y: new(big.Int).SetBytes(buf[40:])}
	if !pub.Curve.IsOnCurve(pub.X, pub.Y) {
		releaseCNG(key)
		return nil
	}
	k := &windowsSigner{public: pub, handle: key}
	runtime.AddCleanup(k, releaseCNG, key)
	return k
}

func (k *windowsSigner) Public() crypto.PublicKey { return k.public }
func (k *windowsSigner) Sign(_ io.Reader, digest []byte, opts crypto.SignerOpts) ([]byte, error) {
	if opts.HashFunc() != crypto.SHA256 || len(digest) != 32 {
		return nil, errIdentity
	}
	var buf [64]byte
	var n uint32
	status, _, _ := signHash.Call(k.handle, 0, uintptr(unsafe.Pointer(&digest[0])), 32, uintptr(unsafe.Pointer(&buf[0])), 64, uintptr(unsafe.Pointer(&n)), 0)
	runtime.KeepAlive(k)
	if status != 0 || n != 64 {
		return nil, errors.New("Windows 密钥签名失败")
	}
	return asn1.Marshal(struct{ R, S *big.Int }{new(big.Int).SetBytes(buf[:32]), new(big.Int).SetBytes(buf[32:])})
}

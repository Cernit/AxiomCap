package main

/*
#include <stdlib.h>
void controlReady(void);
void remoteChanged(void);
int openExport(const char *);
char *lookup(int, char *, int, char *, int);
int signDigest(int, const void *, const void *, void *, int);
*/
import "C"
import (
	"errors"
	"unsafe"
)

func init() {
	runtimeEngine.control.wake = func() { C.controlReady() }
	runtimeEngine.remote.changed = func() { C.remoteChanged() }
	runtimeEngine.openExport = func(operation string) int {
		id := C.CString(operation)
		defer C.free(unsafe.Pointer(id))
		return int(C.openExport(id))
	}
	runtimeEngine.signDigest = androidSigner(0)
	runtimeEngine.remote.sign = androidSigner(1)
}

func androidSigner(remote C.int) func([]byte, []byte) ([]byte, error) {
	return func(keyHash, digest []byte) ([]byte, error) {
		if len(keyHash) != 32 || len(digest) != 32 {
			return nil, errors.New("证书签名不可用")
		}
		var signature [72]byte // DER-encoded P-256 ECDSA signature
		n := C.signDigest(remote,
			unsafe.Pointer(&keyHash[0]),
			unsafe.Pointer(&digest[0]),
			unsafe.Pointer(&signature[0]),
			C.int(len(signature)),
		)
		if n == 0 {
			return nil, errors.New("Android Keystore 签名失败")
		}
		return signature[:n], nil
	}
}

func owner(proto int, local string, lp int, remote string, rp int) string {
	a, b := C.CString(local), C.CString(remote)
	defer C.free(unsafe.Pointer(a))
	defer C.free(unsafe.Pointer(b))
	res := C.lookup(C.int(proto), a, C.int(lp), b, C.int(rp))
	if res == nil {
		return ""
	}
	defer C.free(unsafe.Pointer(res))
	return C.GoString(res)
}

//export dispatch
func dispatch(p unsafe.Pointer, n C.int, length *C.int) unsafe.Pointer {
	data := handle(C.GoBytes(p, n), owner)
	*length = C.int(len(data))
	return C.CBytes(data)
}
func main() {}

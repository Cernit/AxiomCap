package main

/*
#include <stdlib.h>
char *lookup(int, char *, int, char *, int);
*/
import "C"
import "unsafe"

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

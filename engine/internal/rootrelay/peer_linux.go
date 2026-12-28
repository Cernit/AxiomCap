package rootrelay

import (
	"net"

	"golang.org/x/sys/unix"
)

// Both ends check the kernel credentials, not a UID supplied on the wire.
func Peer(c *net.UnixConn, uid uint32) bool {
	raw, err := c.SyscallConn()
	if err != nil {
		return false
	}
	var matched bool
	err = raw.Control(func(fd uintptr) {
		// GetsockoptUcred can return a zero-valued struct on failure.
		// In particular, never interpret that zero as a Root peer.
		cred, err := unix.GetsockoptUcred(int(fd), unix.SOL_SOCKET, unix.SO_PEERCRED)
		matched = err == nil && cred != nil && cred.Uid == uid
	})
	return err == nil && matched
}

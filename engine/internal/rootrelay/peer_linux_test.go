package rootrelay

import (
	"fmt"
	"net"
	"os"
	"testing"
)

func TestUnixPeerCredentials(t *testing.T) {
	addr := &net.UnixAddr{Name: fmt.Sprintf("@%stest-%d", Prefix, os.Getpid()), Net: "unix"}
	ln, err := net.ListenUnix("unix", addr)
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	client, err := net.DialUnix("unix", nil, addr)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	server, err := ln.AcceptUnix()
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	uid := uint32(os.Geteuid())
	for _, c := range []*net.UnixConn{client, server} {
		if !Peer(c, uid) || Peer(c, uid+1) {
			t.Fatalf("unexpected peer credentials, want %d", uid)
		}
		_ = c.Close()
		if Peer(c, 0) || Peer(c, uid) {
			t.Fatal("closed socket authenticated")
		}
	}
}

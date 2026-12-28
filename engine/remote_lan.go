package main

import (
	"errors"
	"net"
	"net/netip"
)

// Prefer the documented port, but report the actual address if it is busy.
func listenRemote(ip netip.Addr, port uint16) (net.Listener, error) {
	ln, err := net.Listen("tcp4", netip.AddrPortFrom(ip, port).String())
	if err != nil {
		return net.Listen("tcp4", netip.AddrPortFrom(ip, 0).String())
	}
	return ln, nil
}

// The Android host selects a physical link, never a host name or a wildcard.
// A malformed LAN request must not fall back to cleartext.
func remoteLANPrefix(link string) (netip.Prefix, error) {
	p, err := netip.ParsePrefix(link)
	if err != nil || p.Bits() == 32 || !privateSubnet(p) {
		return netip.Prefix{}, errors.New("请选择有私有 IPv4 地址的局域网")
	}
	return p, nil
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

// A broad prefix may start in a private range and include public addresses.
func privateSubnet(p netip.Prefix) bool {
	for _, block := range []string{"10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16"} {
		network := netip.MustParsePrefix(block)
		if p.Bits() >= network.Bits() && network.Contains(p.Addr()) {
			return true
		}
	}
	return false
}

// Package rootrelay defines the private, local Root transport handoff.
// The header selects a TCP stream or a sequence of UDP datagrams.
package rootrelay

import (
	"encoding/binary"
	"errors"
	"io"
	"net/netip"
)

const Prefix = "axiomcap-tcp-"

type Endpoints struct {
	Client, Target netip.AddrPort
	UDP            bool
}

func (p Endpoints) Valid() bool {
	// Mirror the loopback and link-local exclusions in root_proxy.sh.
	// IPv4 link-local unicast does not require an interface scope.
	unicast := func(ip netip.Addr) bool {
		return ip.Zone() == "" && (ip.IsGlobalUnicast() || ip.Is4() && ip.IsLinkLocalUnicast())
	}
	a, b := p.Client.Addr().Unmap(), p.Target.Addr().Unmap()
	return p.Client.Port() != 0 && p.Target.Port() != 0 && a.BitLen() == b.BitLen() && unicast(a) && unicast(b)
}

// A header without addresses is reserved for the isolated startup check.
func (p Endpoints) Write(w io.Writer) error {
	var buf [37]byte
	if p.UDP {
		buf[36] = 17
	} else {
		buf[36] = 6
	}
	if p.Client != (netip.AddrPort{}) || p.Target != (netip.AddrPort{}) {
		if !p.Valid() {
			return errors.New("invalid relay endpoints")
		}
		for i, endpoint := range []netip.AddrPort{p.Client, p.Target} {
			ip := endpoint.Addr().As16()
			copy(buf[i*18:], ip[:])
			binary.BigEndian.PutUint16(buf[i*18+16:], endpoint.Port())
		}
	}
	_, err := w.Write(buf[:])
	return err
}

func Read(r io.Reader) (Endpoints, error) {
	var buf [37]byte
	if _, err := io.ReadFull(r, buf[:]); err != nil {
		return Endpoints{}, err
	}
	if buf[36] != 6 && buf[36] != 17 {
		return Endpoints{}, errors.New("invalid relay protocol")
	}
	if [36]byte(buf[:36]) == [36]byte{} {
		return Endpoints{UDP: buf[36] == 17}, nil
	}
	decode := func(b []byte) netip.AddrPort {
		return netip.AddrPortFrom(netip.AddrFrom16([16]byte(b)).Unmap(), binary.BigEndian.Uint16(b[16:]))
	}
	p := Endpoints{decode(buf[:18]), decode(buf[18:]), buf[36] == 17}
	if !p.Valid() {
		return Endpoints{}, errors.New("invalid relay endpoints")
	}
	return p, nil
}

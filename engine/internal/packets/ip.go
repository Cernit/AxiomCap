package packets

import (
	"encoding/binary"
	"net/netip"
)

var be = binary.BigEndian

const (
	tcp = 6
	udp = 17
)

type key struct {
	Local, Peer              [16]byte
	Port, RemotePort         uint16
	Proto, Version, Fragment uint8
}

func (k key) endpoints() (string, string) {
	endpoint := func(b [16]byte, port uint16) string {
		addr := netip.AddrFrom16(b)
		if k.Version == 4 {
			addr = netip.AddrFrom4([4]byte(b[:]))
		}
		if k.Fragment != 0 {
			return addr.String()
		}
		return netip.AddrPortFrom(addr, port).String()
	}
	return endpoint(k.Local, k.Port), endpoint(k.Peer, k.RemotePort)
}

type datagram struct {
	key
	offset, end int
	seq         uint32
	flags       byte
}

// Preserve all fragments but keep them out of transport decoders. In
// particular, never interpret the first bytes of a later fragment as ports.
func parse(p []byte, up bool) (d datagram, ok bool) {
	if len(p) < 20 {
		return
	}
	d.Version, d.end = p[0]>>4, len(p)
	switch d.Version {
	case 4:
		d.offset = int(p[0]&15) * 4
		if d.offset < 20 || d.offset > len(p) || int(be.Uint16(p[2:])) != len(p) {
			return
		}
		copy(d.Local[:], p[12:16])
		copy(d.Peer[:], p[16:20])
		d.Proto = p[9]
		if be.Uint16(p[6:])&0x3fff != 0 {
			d.Fragment = 1
		}
	case 6:
		if len(p) < 40 || int(be.Uint16(p[4:]))+40 != len(p) {
			return
		}
		copy(d.Local[:], p[8:24])
		copy(d.Peer[:], p[24:40])
		d.Proto, d.offset = p[6], 40
		for n := 0; d.Proto != udp && d.Proto != tcp; n++ {
			if n >= 12 || d.offset+8 > len(p) {
				return
			}
			h := p[d.offset:]
			switch d.Proto {
			case 0, 43, 60:
				d.offset += (int(h[1]) + 1) * 8
			case 51:
				d.offset += (int(h[1]) + 2) * 4
			case 44:
				d.offset += 8
				if be.Uint16(h[2:])&0xfff9 != 0 {
					d.Fragment = 1
				}
			default:
				return
			}
			if d.offset > len(p) {
				return
			}
			d.Proto = h[0]
			if d.Fragment != 0 {
				break
			}
		}
	default:
		return
	}
	if d.Proto != tcp && d.Proto != udp {
		return
	}
	if d.Fragment != 0 {
		d.offset = d.end
	} else {
		t := p[d.offset:]
		if len(t) < 8 {
			return
		}
		d.Port, d.RemotePort = be.Uint16(t), be.Uint16(t[2:])
		if d.Proto == udp {
			length := int(be.Uint16(t[4:]))
			if length < 8 || length > len(t) {
				return
			}
			d.end = d.offset + length
			d.offset += 8
		} else {
			if len(t) < 20 {
				return
			}
			size := int(t[12]>>4) * 4
			if size < 20 || size > len(t) {
				return
			}
			d.seq, d.flags = be.Uint32(t[4:]), t[13]
			d.offset += size
		}
	}
	if !up {
		d.Peer, d.Local = d.Local, d.Peer
		d.Port, d.RemotePort = d.RemotePort, d.Port
	}
	return d, true
}

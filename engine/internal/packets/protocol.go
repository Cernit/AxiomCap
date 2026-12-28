package packets

import (
	"bytes"
	"fmt"
)

// Hints are local annotations. Never use them for routing, blocking, or
// asserting network loss. A port or a single RTP version field isn't proof.
func identify(b []byte) string {
	switch {
	case kcp(b) > 0:
		return "KCP"
	case raknet(b):
		return "RakNet"
	case enet(b) > 0:
		return "ENet"
	case stun(b):
		switch stunMethod(b) {
		case 3, 4, 6, 7, 8, 9, 10, 11, 12:
			return "TURN"
		}
		return "STUN"
	case channelData(b):
		return "TURN"
	case rtcp(b):
		return "RTCP"
	}
	return ""
}

func kcp(b []byte) int {
	if len(b) < 24 {
		return 0
	}
	conv, n := le.Uint32(b), 0
	for len(b) > 0 {
		if len(b) < 24 || le.Uint32(b) != conv || b[4] < 81 || b[4] > 84 {
			return 0
		}
		size := le.Uint32(b[20:])
		if size > uint32(len(b)-24) || b[4] != 81 && (size != 0 || b[5] != 0) {
			return 0
		}
		b = b[24+size:]
		n++
	}
	return n
}

var rakMagic = []byte{0, 255, 255, 0, 254, 254, 254, 254, 253, 253, 253, 253, 18, 52, 86, 120}

func raknet(b []byte) bool {
	if len(b) < 17 {
		return false
	}
	has := func(at int) bool { return len(b) >= at+16 && bytes.Equal(b[at:at+16], rakMagic) }
	switch b[0] {
	case 1, 2:
		return has(5) || has(9)
	case 5:
		return len(b) >= 18 && has(1)
	case 6, 7, 8:
		return len(b) >= 25 && has(1)
	case 0x19:
		return len(b) >= 26 && has(2)
	case 0x1c:
		return has(13) || has(17)
	}
	return false
}

// ENet's default (uncompressed, no user checksum) framing. Validate every
// command boundary, flag and variable payload before suggesting a match.
func enet(b []byte) int {
	if len(b) < 6 || b[0]&0x40 != 0 {
		return 0
	}
	timeSent := b[0]&0x80 != 0
	b = b[2:]
	if timeSent {
		b = b[2:]
	}
	n := 0
	for len(b) > 0 {
		if len(b) < 4 || n >= 32 || b[0]&0x30 != 0 {
			return 0
		}
		cmd, flags := b[0]&15, b[0]&0xc0
		if cmd == 0 || cmd > 12 {
			return 0
		}
		size := [...]int{0, 8, 48, 44, 8, 4, 6, 8, 24, 8, 12, 16, 24}[cmd]
		if len(b) < size {
			return 0
		}
		switch cmd {
		case 1, 7, 12:
			if flags != 0 {
				return 0
			}
		case 9:
			if flags != 0x40 {
				return 0
			}
		case 4:
			if flags != 0x80 && flags != 0x40 {
				return 0
			}
		default:
			if flags != 0x80 {
				return 0
			}
		}
		if flags == 0x80 && !timeSent {
			return 0
		}
		switch cmd {
		case 2, 3, 4, 5, 10, 11:
			if b[1] != 255 {
				return 0
			}
		case 6:
			size += int(be.Uint16(b[4:]))
		case 7, 8, 9, 12:
			size += int(be.Uint16(b[6:]))
		}
		if size > len(b) {
			return 0
		}
		n++
		b = b[size:]
	}
	return n
}

func stunMethod(b []byte) int {
	return int(b[1]&15) | int(b[1]&0xe0)>>1 | int(b[0]&0x3e)<<6
}

func stun(b []byte) bool {
	if len(b) < 20 || b[0]&0xc0 != 0 || be.Uint32(b[4:]) != 0x2112a442 ||
		int(be.Uint16(b[2:])) != len(b)-20 || len(b)%4 != 0 || stunMethod(b) == 0 {
		return false
	}
	for b = b[20:]; len(b) > 0; {
		size := 4 + (int(be.Uint16(b[2:]))+3)&^3
		if size > len(b) {
			return false
		}
		b = b[size:]
	}
	return true
}

func channelData(b []byte) bool {
	if len(b) < 4 || b[0]&0xf0 != 0x40 {
		return false
	}
	n := int(be.Uint16(b[2:]))
	return n == len(b)-4 || (n+3)&^3 == len(b)-4
}

func rtcp(b []byte) bool {
	if len(b) < 8 {
		return false
	}
	for len(b) > 0 {
		if len(b) < 4 || b[0]>>6 != 2 || b[1] < 200 || b[1] > 207 {
			return false
		}
		size := (int(be.Uint16(b[2:])) + 1) * 4
		if size > len(b) || size < 8 {
			return false
		}
		count := int(b[0] & 31)
		if b[1] == 200 && size < 28+24*count || b[1] == 201 && size < 8+24*count {
			return false
		}
		if b[0]&32 != 0 && (size != len(b) || b[size-1] == 0 || int(b[size-1]) > size-4) {
			return false
		}
		b = b[size:]
	}
	return true
}

func rtp(b []byte) bool {
	if len(b) < 12 || b[0]>>6 != 2 || b[1] >= 192 && b[1] <= 223 {
		return false
	}
	size := 12 + 4*int(b[0]&15)
	if b[0]&0x10 != 0 {
		if size+4 > len(b) {
			return false
		}
		size += 4 + int(be.Uint16(b[size+2:]))*4
	}
	if b[0]&0x20 != 0 {
		pad := int(b[len(b)-1])
		if pad == 0 {
			return false
		}
		size += pad
	}
	return size <= len(b)
}

type rtpSample struct {
	ssrc uint32
	seq  uint16
	kind byte
	set  bool
}

func (f *activeFlow) observe(b []byte, up bool) {
	if f.Label[0] != 0 {
		return
	}
	if hint := identify(b); hint != "" {
		copy(f.Label[:], hint)
	} else if rtp(b) {
		i := 0
		if up {
			i = 1
		}
		prev := f.rtp[i]
		next := rtpSample{be.Uint32(b[8:]), be.Uint16(b[2:]), b[1] & 127, true}
		if prev.set && prev.ssrc == next.ssrc && prev.kind == next.kind && next.seq-prev.seq == 1 {
			copy(f.Label[:], "RTP")
		}
		f.rtp[i] = next
	}
}

func describe(b []byte, flowHint string) (string, string) {
	hint := identify(b)
	switch hint {
	case "KCP":
		return hint, fmt.Sprintf("%d 段 · 首段 %s · conv %d · sn %d · una %d · frg %d · wnd %d · %d B",
			kcp(b), [...]string{"PUSH", "ACK", "WASK", "WINS"}[b[4]-81], le.Uint32(b), le.Uint32(b[12:]), le.Uint32(b[16:]), b[5], le.Uint16(b[6:]), le.Uint32(b[20:]))
	case "ENet":
		start := 2
		if b[0]&128 != 0 {
			start = 4
		}
		cmd := [...]string{"", "ACK", "CONNECT", "VERIFY_CONNECT", "DISCONNECT", "PING", "SEND_RELIABLE", "SEND_UNRELIABLE", "FRAGMENT", "UNSEQUENCED", "BANDWIDTH_LIMIT", "THROTTLE", "UNRELIABLE_FRAGMENT"}[b[start]&15]
		return hint, fmt.Sprintf("peer %d · %d 条命令 · 首条 %s · 通道 %d · 序号 %d", be.Uint16(b)&4095, enet(b), cmd, b[start+1], be.Uint16(b[start+2:]))
	case "RakNet":
		op := map[byte]string{1: "Ping", 2: "Ping Open", 5: "Open Request 1", 6: "Open Reply 1", 7: "Open Request 2", 8: "Open Reply 2", 25: "Incompatible Version", 28: "Pong"}
		return hint, fmt.Sprintf("离线握手 · %s · ID 0x%02x", op[b[0]], b[0])
	case "STUN", "TURN":
		if channelData(b) {
			return hint, fmt.Sprintf("ChannelData · 通道 0x%04x · %d B", be.Uint16(b), be.Uint16(b[2:]))
		}
		return hint, fmt.Sprintf("方法 0x%03x · 类型 0x%04x · 属性 %d B", stunMethod(b), be.Uint16(b), be.Uint16(b[2:]))
	case "RTCP":
		return hint, fmt.Sprintf("类型 %d · 计数 %d · 首块 %d B", b[1], b[0]&31, (int(be.Uint16(b[2:]))+1)*4)
	}
	if rtp(b) && (flowHint == "RTP" || flowHint == "RTCP" || flowHint == "STUN" || flowHint == "TURN") {
		return "RTP", fmt.Sprintf("PT %d · 序号 %d · 时间戳 %d · SSRC %08x", b[1]&127, be.Uint16(b[2:]), be.Uint32(b[4:]), be.Uint32(b[8:]))
	}
	return "", ""
}

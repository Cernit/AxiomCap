package packets

import (
	"bytes"
	"testing"
)

func TestGameHints(t *testing.T) {
	k := make([]byte, 27)
	k[4] = 81
	le.PutUint32(k[20:], 3)
	en := []byte{0x80, 2, 0, 1, 0x86, 1, 0, 4, 0, 2, 8, 9}
	stun := []byte{0, 1, 0, 0, 0x21, 0x12, 0xa4, 0x42, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12}
	turn := bytes.Clone(stun)
	turn[1] = 3
	for _, tc := range []struct {
		p    []byte
		want string
	}{
		{k, "KCP"}, {append(bytes.Clone(k), k...), "KCP"},
		{k[:26], ""}, {append(bytes.Clone(k), 1), ""},
		{en, "ENet"}, {en[:10], ""}, {[]byte{128, 0, 0, 1, 0x85, 255, 0, 0}, "ENet"},
		{append(append([]byte{5}, rakMagic...), 10), "RakNet"},
		{append([]byte{23}, rakMagic...), ""},
		{stun, "STUN"}, {turn, "TURN"}, {append(stun, 0), ""},
		{[]byte{0x40, 1, 0, 2, 2, 3}, "TURN"}, {[]byte{0x48, 1, 0, 9, 2, 3}, ""},
		{[]byte{0x80, 201, 0, 1, 7, 8, 1, 1}, "RTCP"}, {[]byte{0x80, 200, 0, 1, 7, 8, 1, 1}, ""},
		{bytes.Repeat([]byte{128}, 128), ""}, {nil, ""},
	} {
		tag, description := describe(tc.p, "")
		if tag != tc.want || (tag == "") != (description == "") {
			t.Errorf("%x: got %q %s, want %q", tc.p, tag, description, tc.want)
		}
	}
}

func TestRTPNeedsConsecutiveSequence(t *testing.T) {
	rtp := []byte{0x80, 96, 0xff, 0xff, 0, 0, 0, 1, 0, 0, 0, 9, 9}
	var flow activeFlow
	flow.observe(rtp, true)
	if flow.hint() != "" {
		t.Fatal("one packet")
	}
	rtp[2], rtp[3] = 0, 0
	flow.observe(rtp, false)
	if flow.hint() != "" {
		t.Fatal("crossed directions")
	}
	flow.observe(rtp, true)
	if flow.hint() != "RTP" {
		t.Fatal(flow)
	}
	if tag, description := describe(rtp, flow.hint()); tag != "RTP" || description == "" {
		t.Fatal(tag, description)
	}
}

func TestExtensionsAndFragments(t *testing.T) {
	ip := ip6(true, 9000, nil)
	p := append(bytes.Clone(ip[:40]), make([]byte, 8)...)
	p = append(p, ip[40:]...)
	p[6], p[40] = 60, 17
	be.PutUint16(p[4:], 16)
	if d, ok := parse(p, true); !ok || d.offset != 56 || d.RemotePort != 9000 {
		t.Fatal(d)
	}
	p[6], p[43] = 44, 1
	if d, ok := parse(p, true); !ok || d.Fragment == 0 || d.RemotePort != 0 || d.end != d.offset {
		t.Fatal(d)
	}
	f := ip4(1, 16, "data")
	f[6] = 0x20
	if d, ok := parse(f, true); !ok || d.Fragment == 0 || d.RemotePort != 0 {
		t.Fatal(d)
	}
	for n := 0; n < len(f); n++ {
		if _, ok := parse(f[:n], false); ok {
			t.Fatal(n)
		}
	}
}

func FuzzHeaders(f *testing.F) {
	f.Add(ip4(9, 16, "sample"))
	f.Add(ip6(false, 53, []byte{0, 2, 3, 4}))
	f.Add([]byte{0x80, 200, 0, 1, 0, 0, 0, 1})
	f.Fuzz(func(t *testing.T, b []byte) {
		if d, ok := parse(b, true); ok {
			describe(b[d.offset:d.end], "RTP")
		}
		describe(b, "RTP")
	})
}

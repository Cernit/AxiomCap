package rootrelay

import (
	"bytes"
	"io"
	"net/netip"
	"testing"
	"testing/iotest"
)

func TestRelayHeader(t *testing.T) {
	for _, ends := range []Endpoints{
		{}, {UDP: true},
		{netip.MustParseAddrPort("10.0.2.15:50123"), netip.MustParseAddrPort("192.0.2.7:443"), true},
		{netip.MustParseAddrPort("169.254.1.4:10101"), netip.MustParseAddrPort("169.254.1.2:80"), false},
		{netip.MustParseAddrPort("[fd01::123]:65535"), netip.MustParseAddrPort("[2001:db8::7]:8443"), false},
	} {
		var wire bytes.Buffer
		if err := ends.Write(&wire); err != nil || wire.Len() != 37 {
			t.Fatalf("encode %v: %d bytes, %v", ends, wire.Len(), err)
		}
		if _, err := Read(bytes.NewReader(wire.Bytes()[:36])); err != io.ErrUnexpectedEOF {
			t.Fatalf("short header accepted: %v", err)
		}
		wire.WriteString("payload")
		decoded, err := Read(iotest.OneByteReader(&wire))
		if err != nil || decoded != ends || wire.String() != "payload" {
			t.Fatalf("decode %v: %v, %v, trailing %q", ends, decoded, err, wire.String())
		}
	}
}

func TestRelayRejectsInvalidEndpoints(t *testing.T) {
	client := netip.MustParseAddrPort("10.0.2.15:32100")
	for _, addr := range []string{
		"192.0.2.7:0", "[2001:db8::7]:443", "127.0.0.1:443", "0.0.0.0:443", "224.0.0.1:443",
	} {
		p := Endpoints{client, netip.MustParseAddrPort(addr), false}
		if p.Valid() || p.Write(io.Discard) == nil {
			t.Errorf("accepted invalid endpoints %v", p)
		}
	}
	var wire bytes.Buffer
	p := Endpoints{client, netip.MustParseAddrPort("192.0.2.7:443"), false}
	if err := p.Write(&wire); err != nil {
		t.Fatal(err)
	}
	wire.Bytes()[34], wire.Bytes()[35] = 0, 0
	if _, err := Read(&wire); err == nil {
		t.Fatal("malformed stream was treated as a startup check")
	}
}

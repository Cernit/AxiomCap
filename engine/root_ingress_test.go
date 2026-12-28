package main

import (
	"bufio"
	"bytes"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/rootrelay"
)

func TestRootRelayCheckIsPrivate(t *testing.T) {
	e := newEngine()
	ctx := e.switchMode(Config{Mode: "debug", Backend: "tproxy"})
	defer e.switchMode(Config{Mode: "off"})
	traffic := e.counters()
	owner := func(int, string, int, string, int) string {
		t.Error("probe triggered owner lookup")
		return ""
	}
	client, server := net.Pipe()
	defer client.Close()
	_ = client.SetDeadline(time.Now().Add(3 * time.Second))
	go e.handleRelay(ctx, server, traffic, owner, nil)
	if err := (rootrelay.Endpoints{}).Write(client); err != nil {
		t.Fatal(err)
	}
	want := []byte("0123456789abcdef")
	if _, err := client.Write(want); err != nil {
		t.Fatal(err)
	}
	got, err := io.ReadAll(client)
	if err != nil || !bytes.Equal(got, want) {
		t.Fatalf("startup echo %q: %v", got, err)
	}
	if traffic.up.Load() != 0 || traffic.down.Load() != 0 || traffic.tcp4.accepted.Load() != 0 ||
		traffic.tcp6.accepted.Load() != 0 || len(e.rows) != 0 {
		t.Fatal("startup probe polluted session")
	}
}

func TestRootRelayOwnerOriginalDestinationAndCounters(t *testing.T) {
	for _, fixture := range []struct{ family, client, target string }{
		{"IPv4", "10.0.2.15:56789", "192.0.2.7:80"},
		{"IPv6", "[fd00::9]:56789", "[2001:db8::7]:8080"},
	} {
		t.Run(fixture.family, func(t *testing.T) {
			e := newEngine()
			ctx := e.switchMode(Config{Mode: "debug", Backend: "tproxy",
				Rules: []Rule{{Enabled: true, Action: "block", Path: "/local"}},
			})
			defer e.switchMode(Config{Mode: "off"})
			traffic := e.counters()
			ends := rootrelay.Endpoints{Client: netip.MustParseAddrPort(fixture.client), Target: netip.MustParseAddrPort(fixture.target)}
			owner := func(protocol int, local string, lp int, remote string, rp int) string {
				if protocol != 6 || local != ends.Client.Addr().String() || lp != int(ends.Client.Port()) ||
					remote != ends.Target.Addr().String() || rp != int(ends.Target.Port()) {
					t.Errorf("owner lookup got %d %s:%d -> %s:%d", protocol, local, lp, remote, rp)
				}
				return "dev.netlab"
			}
			client, server := net.Pipe()
			defer client.Close()
			_ = client.SetDeadline(time.Now().Add(3 * time.Second))
			go e.handleRelay(ctx, server, traffic, owner, nil)
			if err := ends.Write(client); err != nil {
				t.Fatal(err)
			}
			reader := bufio.NewReader(client)
			const request = "GET /local HTTP/1.1\r\nHost: app.axiom.test\r\n\r\n"
			for range 2 {
				if _, err := fmt.Fprint(client, request); err != nil {
					t.Fatal(err)
				}
				resp, err := http.ReadResponse(reader, nil)
				if err != nil {
					t.Fatal(err)
				}
				_, err = io.Copy(io.Discard, resp.Body)
				resp.Body.Close()
				if err != nil || resp.StatusCode != http.StatusForbidden {
					t.Fatalf("local response %d: %v", resp.StatusCode, err)
				}
			}
			_ = client.Close()
			x := waitFor(t, e, func(x Exchange) bool { return x.Path == "/local" && x.DeliveredCode == 403 })
			if x.App != "dev.netlab" || x.Source != "Root 透明代理" || x.IP != ends.Target.Addr().String() ||
				x.Port != int(ends.Target.Port()) || x.Connection == "" {
				t.Fatalf("invalid capture: %+v", x)
			}
			reply, err := e.execute(command{Op: "rootTraffic"}, nil)
			if err != nil {
				t.Fatal(err)
			}
			for family, raw := range reply.(map[string]any) {
				want := int64(0)
				if family == fixture.family {
					want = 1
				}
				for _, key := range []string{"Accepted", "Read", "Written"} {
					if got := raw.(map[string]int64)[key]; got != want {
						t.Errorf("%s.%s=%d, want %d", family, key, got, want)
					}
				}
			}
			if traffic.up.Load() != int64(2*len(request)) || traffic.down.Load() == 0 {
				t.Fatalf("unexpected byte accounting: up=%d down=%d", traffic.up.Load(), traffic.down.Load())
			}
			e.switchMode(Config{Mode: "debug", Backend: "tproxy"})
			if e.counters().tcpStats(ends.Client.Addr().Is4()).accepted.Load() != 0 {
				t.Error("old stream leaked into the next capture")
			}
		})
	}
}

func TestRootUDPRelayPrivateCheck(t *testing.T) {
	e := newEngine()
	ctx := e.switchMode(Config{Mode: "debug", Backend: "tproxy"})
	defer e.switchMode(Config{Mode: "off"})
	counters := e.counters()
	client, server := net.Pipe()
	defer client.Close()
	_ = client.SetDeadline(time.Now().Add(3 * time.Second))
	go e.handleRelay(ctx, server, counters, func(int, string, int, string, int) string { t.Error("probe resolved an owner"); return "" }, nil)
	if err := (rootrelay.Endpoints{UDP: true}).Write(client); err != nil {
		t.Fatal(err)
	}
	d := rootrelay.NewDatagrams(client, 0)
	want := bytes.Repeat([]byte{0xa5}, rootrelay.UDPCheckSize)
	if _, err := d.Write(want); err != nil {
		t.Fatal(err)
	}
	var got [rootrelay.UDPCheckSize]byte
	if n, err := d.Read(got[:]); err != nil || !bytes.Equal(got[:n], want) {
		t.Fatal(n, err)
	}
	if counters.up.Load() != 0 || counters.down.Load() != 0 || counters.udp4.read.Load() != 0 || counters.udp6.read.Load() != 0 || len(e.rows) != 0 {
		t.Fatal("UDP probe polluted session")
	}
}

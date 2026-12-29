//go:build unix

package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/packets"
	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

// A second gVisor stack plays the app. A datagram socket pair substitutes for
// the TUN file descriptor so production forwarders see real IPv4/6 packets.
// The origin is a reserved test address. A path rule must deliver the 403
// locally and no test packets need to leave the device.
func TestTUNProtocols(t *testing.T) {
	for _, addr := range []struct {
		src, dst string
		proto    tcpip.NetworkProtocolNumber
	}{{"10.0.0.2", "192.0.2.7", ipv4.ProtocolNumber}, {"fd42::2", "2001:db8::7", ipv6.ProtocolNumber}} {
		for _, backend := range []string{"vpn", "tproxy"} {
			t.Run(backend+"/"+addr.src, func(t *testing.T) {
				const target = "dev.test.probe"
				e, ca := testAuthority(t, target)
				cfg, _, _ := e.config()
				cfg.Backend = backend
				cfg.Recording = diskTestOptions(t)
				cfg.Recording.Packets = true
				cfg.Recording.ServerFirstPort = 443 // controls must still run
				defer e.switchMode(Config{Mode: "off"})
				pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM, 0)
				if err != nil {
					t.Fatal(err)
				}
				for _, fd := range pair {
					if err = unix.SetNonblock(fd, true); err != nil {
						t.Fatal(err)
					}
				}
				app := os.NewFile(uintptr(pair[1]), "app")
				defer app.Close()
				var tcpFlows, udpFlows atomic.Int32
				owner := func(proto int, src string, sp int, dst string, dp int) string {
					if src != addr.src || dst != addr.dst || sp == 0 || dp != 443 {
						return ""
					}
					switch proto {
					case 6:
						tcpFlows.Add(1)
					case 17:
						udpFlows.Add(1)
					}
					return target
				}
				fd := pair[0]
				if backend == "vpn" {
					// Start on a different interface. The original stack and
					// recorder must handle both protocols after handover.
					old, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM, 0)
					if err != nil {
						t.Fatal(err)
					}
					defer unix.Close(old[1])
					if err = unix.SetNonblock(old[0], true); err != nil {
						t.Fatal(err)
					}
					fd = old[0]
				}
				out, err := e.execute(command{Op: "switch", Config: cfg, Data: ca.root.Raw, FD: fd}, owner)
				if err != nil {
					t.Fatal(err)
				}
				_, session, ctx := e.config()
				if backend == "vpn" {
					if _, err := e.execute(command{Op: "replaceVpnTun", Session: session, FD: pair[0]}, nil); err != nil {
						t.Fatal(err)
					}
					if _, id, current := e.config(); id != session || current != ctx || ctx.Err() != nil {
						t.Fatal("VPN interface change replaced the session")
					}
				}
				wantSource := "VPN · HTTPS 抓包"
				if backend == "tproxy" {
					if reply := out.(map[string]any); reply["TUN"] != true || reply["Port4"] != 0 || reply["Port6"] != 0 {
						t.Fatalf("incomplete Root switch: %v", reply)
					}
					wantSource = "Root 透明代理 · HTTPS 抓包"
				}
				s := stack.New(stack.Options{
					NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
					TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
				})
				defer s.Destroy()
				dev := channel.New(256, 1500, "")
				defer dev.Close()
				if err := s.CreateNIC(1, dev); err != nil {
					t.Fatal(err)
				}
				localIP, remoteIP := net.ParseIP(addr.src), net.ParseIP(addr.dst)
				if addr.proto == ipv4.ProtocolNumber {
					localIP, remoteIP = localIP.To4(), remoteIP.To4()
				}
				local := tcpip.ProtocolAddress{Protocol: addr.proto, AddressWithPrefix: tcpip.AddrFromSlice(localIP).WithPrefix()}
				if err := s.AddProtocolAddress(1, local, stack.AddressProperties{}); err != nil {
					t.Fatal(err)
				}
				s.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: 1}, {Destination: header.IPv6EmptySubnet, NIC: 1}})
				go func() {
					b := make([]byte, 65535)
					for {
						n, err := app.Read(b)
						if err != nil {
							return
						}
						p := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(append([]byte(nil), b[:n]...))})
						dev.InjectInbound(addr.proto, p)
						p.DecRef()
					}
				}()
				go func() {
					for {
						p := dev.ReadContext(ctx)
						if p == nil {
							return
						}
						v := p.ToView()
						p.DecRef()
						_, err := app.Write(v.AsSlice())
						v.Release()
						if err != nil {
							return
						}
					}
				}()
				dest := tcpip.FullAddress{Addr: tcpip.AddrFromSlice(remoteIP), Port: 443}
				roots := x509.NewCertPool()
				roots.AddCert(ca.root)
				h2 := &http.Transport{Protocols: new(http.Protocols), TLSClientConfig: &tls.Config{RootCAs: roots},
					DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
						return gonet.DialContextTCP(ctx, s, dest, addr.proto)
					},
				}
				h2.Protocols.SetHTTP2(true)
				defer h2.CloseIdleConnections()
				socket, err := gonet.DialUDP(s, nil, &dest, addr.proto)
				if err != nil {
					t.Fatal(err)
				}
				defer socket.Close()
				h3 := &http3.Transport{
					TLSClientConfig: &tls.Config{RootCAs: roots},
					Dial: func(ctx context.Context, _ string, cfg *tls.Config, conf *quic.Config) (*quic.Conn, error) {
						return quic.Dial(ctx, socket, socket.RemoteAddr(), cfg, conf)
					},
				}
				defer h3.Close()
				var connections []string
				for i, tr := range []http.RoundTripper{h2, h3} {
					client := http.Client{Transport: tr, Timeout: 5 * time.Second}
					resp, err := client.Get("https://api.test/local")
					if err != nil {
						t.Fatalf("protocol %d: %v (tcp %d, udp %d, %+v)", i+2, err, tcpFlows.Load(), udpFlows.Load(), e.snapshot(0))
					}
					io.Copy(io.Discard, resp.Body)
					resp.Body.Close()
					if resp.StatusCode != 403 || resp.ProtoMajor != i+2 {
						t.Fatal(resp)
					}
					x := waitFor(t, e, func(x Exchange) bool {
						return x.Protocol == httpVersion(true, i+2, 0) && x.DeliveredCode == 403 && x.App == target && x.IP == addr.dst && x.Source == wantSource
					})
					connections = append(connections, x.Connection)
				}
				if tcpFlows.Load() != 1 || udpFlows.Load() != 1 || e.traffic.up.Load() == 0 || e.traffic.down.Load() == 0 {
					t.Fatal(tcpFlows.Load(), udpFlows.Load())
				}
				t.Run("reuse", func(t *testing.T) {
					// A short, server-closed HTTP connection lets the app
					// immediately use its old source port for a new request.
					client := tcpip.FullAddress{Addr: local.AddressWithPrefix.Address, Port: 38761}
					for i := range 2 {
						if i > 0 {
							time.Sleep(1500 * time.Millisecond)
						}
						ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
						conn, err := gonet.DialTCPWithBind(ctx, s, client, dest, addr.proto)
						cancel()
						if err != nil {
							t.Fatalf("connection %d: %v", i+1, err)
						}
						conn.SetDeadline(time.Now().Add(3 * time.Second))
						_, err = io.WriteString(conn, "GET /local HTTP/1.1\r\nHost: api.test\r\nConnection: close\r\n\r\n")
						if err != nil {
							conn.Close()
							t.Fatal(err)
						}
						body, err := io.ReadAll(conn)
						conn.Close()
						if err != nil || !strings.HasPrefix(string(body), "HTTP/1.1 403 ") {
							t.Fatalf("connection %d: %v, %q", i+1, err, body)
						}
					}
				})
				m := stopDisk(t, e)
				for i, key := range connections {
					page := readPayloadCommand[packets.PayloadPage](t, e, command{
						Op: "payloadPage", Session: m.ID, Path: cfg.Recording.Dir, ID: key,
					})
					if page.Datagram != (i == 1) || page.UpBytes == 0 || page.DownBytes == 0 || page.UpGap || page.DownGap {
						t.Fatalf("missing app-side transport for HTTP/%d: up %d, down %d", i+2, page.UpBytes, page.DownBytes)
					}
				}
				result, err := packetCommand(command{Op: "packetFlows", Session: m.ID, Path: cfg.Recording.Dir})
				if err != nil {
					t.Fatal(err)
				}
				count := map[string]int{}
				for _, f := range result.(packets.Overview).Items {
					if f.Up == 0 || f.Down == 0 {
						t.Fatalf("one-way flow: %+v", f)
					}
					count[f.Transport]++
				}
				if count["TCP"] < 3 || count["UDP"] < 1 {
					t.Fatal(count)
				}
			})
		}
	}
}

func TestVPNHandoverRejectsStaleSession(t *testing.T) {
	e := newEngine()
	defer e.switchMode(Config{Mode: "off"})
	for _, backend := range []string{"vpn", "tproxy"} {
		socket := func() [2]int {
			pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM, 0)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { unix.Close(pair[1]) })
			if err = unix.SetNonblock(pair[0], true); err != nil {
				t.Fatal(err)
			}
			return pair
		}
		old := socket()
		if _, err := e.execute(command{Op: "switch", Config: Config{Mode: "debug", Backend: backend}, FD: old[0]}, nil); err != nil {
			t.Fatal(err)
		}
		_, session, ctx := e.config()
		if backend == "vpn" {
			session = "stale"
		}
		next := socket()
		if _, err := e.execute(command{Op: "replaceVpnTun", Session: session, FD: next[0]}, nil); err == nil {
			t.Fatal("accepted unrelated interface")
		}
		if _, err := unix.Write(next[1], []byte{0}); err == nil {
			t.Fatal("rejected interface still open")
		}
		if _, err := unix.Write(old[1], []byte{0}); err != nil || ctx.Err() != nil {
			t.Fatal("original capture stopped", err, ctx.Err())
		}
	}
}

// A tunnel fd is transferred even when the CA is unusable. The peer must
// lose its receiver before the failed start or an explicit stop returns.
func TestRootUDPDescriptorLifetime(t *testing.T) {
	for _, badCA := range []bool{false, true} {
		pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM, 0)
		if err != nil {
			t.Fatal(err)
		}
		defer unix.Close(pair[1])
		if err = unix.SetNonblock(pair[0], true); err != nil {
			t.Fatal(err)
		}
		e := newEngine()
		cfg := Config{Backend: "tproxy", Mode: "debug", HTTPS: badCA}
		_, err = e.execute(command{Op: "switch", Config: cfg, FD: pair[0]}, nil)
		if (err != nil) != badCA {
			t.Fatalf("badCA=%t start error=%v", badCA, err)
		}
		if !badCA {
			e.switchMode(Config{Mode: "off"})
		}
		if _, err = unix.Write(pair[1], []byte{0}); err == nil {
			t.Fatalf("TUN receiver survived shutdown (badCA=%t)", badCA)
		}
	}
}

func TestHTTPSPolicyRejectsInvalidStartBeforeSwitch(t *testing.T) {
	e := newEngine()
	ctx := e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	for _, cfg := range []Config{
		{Backend: "vpn", Mode: "debug", TLS: httpsPolicy{Exclude: []string{"https://example.test"}}},
		{Backend: "tproxy", Mode: "debug", TLS: httpsPolicy{Exclude: []string{"*"}}},
		{Backend: "vpn", Mode: "debug", Recording: &recordingOptions{}},
	} {
		pair, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM, 0)
		if err != nil {
			t.Fatal(err)
		}
		defer unix.Close(pair[1])
		if _, err := e.execute(command{Op: "switch", Config: cfg, FD: pair[0]}, nil); err == nil || ctx.Err() != nil {
			t.Errorf("%s did not reject invalid capture before switching", cfg.Backend)
		}
		if _, err := unix.Write(pair[1], []byte{0}); err == nil {
			t.Error("TUN receiver leaked")
		}
	}
}

// The same client socket must be able to continue a conversation with
// another server port. Verify IP fragmentation and UDP checksums with a
// second stack, including IPv6 where a zero UDP checksum is invalid.
func TestTUNChangedUDPPort(t *testing.T) {
	for _, tc := range []struct {
		client, server string
		proto          tcpip.NetworkProtocolNumber
	}{{"10.0.0.2", "192.0.2.7", ipv4.ProtocolNumber}, {"fd42::2", "2001:db8::7", ipv6.ProtocolNumber}} {
		t.Run(tc.client, func(t *testing.T) {
			makeStack := func() (*stack.Stack, *channel.Endpoint) {
				s := stack.New(stack.Options{
					NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
					TransportProtocols: []stack.TransportProtocolFactory{udp.NewProtocol},
				})
				dev := channel.New(32, 1500, "")
				t.Cleanup(func() { dev.Close(); s.Destroy() })
				if err := s.CreateNIC(1, dev); err != nil {
					t.Fatal(err)
				}
				s.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: 1}, {Destination: header.IPv6EmptySubnet, NIC: 1}})
				return s, dev
			}
			peer, link := makeStack()
			app, receive := makeStack()
			addr := func(host string) tcpip.Address {
				ip := net.ParseIP(host)
				if ip.To4() != nil {
					ip = ip.To4()
				}
				return tcpip.AddrFromSlice(ip)
			}
			if err := peer.SetSpoofing(1, true); err != nil {
				t.Fatal(err)
			}
			if err := app.AddProtocolAddress(1, tcpip.ProtocolAddress{Protocol: tc.proto, AddressWithPrefix: addr(tc.client).WithPrefix()}, stack.AddressProperties{}); err != nil {
				t.Fatal(err)
			}
			client, err := gonet.DialUDP(app, &tcpip.FullAddress{Addr: addr(tc.client), Port: 50001}, nil, tc.proto)
			if err != nil {
				t.Fatal(err)
			}
			defer client.Close()
			conn := tunUDPConn{stack: peer, id: stack.TransportEndpointID{LocalAddress: addr(tc.server), LocalPort: 1234, RemoteAddress: addr(tc.client), RemotePort: 50001}}
			for _, size := range []int{0, 17, 4096} {
				msg := strings.Repeat("x", size)
				if _, err := conn.WriteFrom([]byte(msg), 9000); err != nil {
					t.Fatal(err)
				}
				for p := link.Read(); p != nil; p = link.Read() {
					v := p.ToView()
					p.DecRef()
					incoming := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(append([]byte(nil), v.AsSlice()...))})
					v.Release()
					receive.InjectInbound(tc.proto, incoming)
					incoming.DecRef()
				}
				_ = client.SetReadDeadline(time.Now().Add(time.Second))
				buf := make([]byte, 8192)
				n, remote, err := client.ReadFrom(buf)
				if err != nil || remote.String() != net.JoinHostPort(tc.server, "9000") || string(buf[:n]) != msg {
					t.Fatalf("size %d: got %d from %v: %v", size, n, remote, err)
				}
			}
		})
	}
}

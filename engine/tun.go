package main

import (
	"context"
	"fmt"
	"os"
	"sync/atomic"
	"time"

	"dev.axiomcap/engine/internal/packets"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/checksum"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
)

type ownerLookup func(int, string, int, string, int) string

// Android can replace a VPN interface when the underlying network gains
// or loses IPv6. Keep the stack, sockets and recorder of the same session.
type tunLink struct {
	file atomic.Pointer[os.File]
}

func (l *tunLink) Close() error { return l.file.Load().Close() }

// The detached descriptor belongs to the engine even on a stale callback.
func (e *Engine) replaceVpnTun(session string, fd int) error {
	if fd <= 0 {
		return fmt.Errorf("VPN 接口无效")
	}
	next := os.NewFile(uintptr(fd), "tun")
	e.mu.Lock()
	if e.vpnTun == nil || e.session != session || e.cfg.Backend != "vpn" || e.current.Err() != nil {
		e.mu.Unlock()
		next.Close()
		return fmt.Errorf("VPN 会话已结束")
	}
	old := e.vpnTun.file.Swap(next)
	e.mu.Unlock()
	// Publish first. Closing wakes a blocked read on the previous interface.
	old.Close()
	return nil
}

// Only an error on the current descriptor should stop the capture. Decide
// under the same lock as replacement so closing the old interface is safe.
func (e *Engine) retryTun(ctx context.Context, link *tunLink, file *os.File) bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.current != ctx || ctx.Err() != nil {
		return false
	}
	if file != link.file.Load() {
		return true
	}
	e.cancel()
	return false
}

func (e *Engine) connectTun(ctx context.Context, file *os.File, owner ownerLookup, ca *axiomCapCA) error {
	c, _, _ := e.config()
	source := "本地 VPN"
	if c.Backend == "tproxy" {
		// Root decides per address family which packets to route here.
		// Install both forwarders before the shell can enable any routes.
		source = "Root 透明代理"
	}
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})
	device := channel.New(1024, 1500, "")
	traffic := e.counters()
	var tap *packets.Tap
	e.mu.Lock()
	if r := e.recordings[e.session]; r != nil && e.current == ctx {
		tap = r.tap
	}
	e.mu.Unlock()
	const nic = 1
	// Both TUN backends terminate the local leg in a forwarder, not a
	// listening endpoint. A stale TIME_WAIT otherwise swallows fresh SYNs
	// for the same tuple for 60s. This never changes upstream TCP sockets.
	tw := tcpip.TCPTimeWaitTimeoutOption(time.Second)
	for _, err := range []tcpip.Error{s.SetTransportProtocolOption(tcp.ProtocolNumber, &tw), s.CreateNIC(nic, device), s.SetPromiscuousMode(nic, true), s.SetSpoofing(nic, true)} {
		if err != nil {
			s.Destroy()
			file.Close()
			return fmt.Errorf("建立网络栈失败 · %s", err.String())
		}
	}
	s.SetRouteTable([]tcpip.Route{{Destination: header.IPv4EmptySubnet, NIC: nic}, {Destination: header.IPv6EmptySubnet, NIC: nic}})
	meta := func(proto int, id stack.TransportEndpointID) flow {
		ip, port := id.LocalAddress.String(), int(id.LocalPort)
		var app string
		if owner != nil {
			app = owner(proto, id.RemoteAddress.String(), int(id.RemotePort), ip, port)
		}
		return flow{Connection: uid(), IP: ip, Port: port, App: app, Source: source}
	}
	th := tcp.NewForwarder(s, 0, 512, func(r *tcp.ForwarderRequest) {
		var w waiter.Queue
		id := r.ID()
		ep, err := r.CreateEndpoint(&w)
		r.Complete(err != nil)
		if err != nil {
			return
		}
		conn := gonet.NewTCPConn(&w, ep)
		if c.Backend == "tproxy" {
			stats := traffic.tcpStats(id.LocalAddress.Len() == 4)
			stats.accepted.Add(1)
			// The TUN reader and writer already account for bytes.
			go e.tcp(ctx, meta(6, id), &countingConn{Conn: conn, stats: stats}, ca)
		} else {
			go e.tcp(ctx, meta(6, id), conn, ca)
		}
	})
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, th.HandlePacket)
	uh := udp.NewForwarder(s, func(r *udp.ForwarderRequest) bool {
		var w waiter.Queue
		id := r.ID()
		ep, err := r.CreateEndpoint(&w)
		if err != nil {
			return false
		}
		var conn udpEndpoint = &tunUDPConn{UDPConn: gonet.NewUDPConn(&w, ep), stack: s, id: id}
		if c.Backend == "tproxy" {
			conn = traffic.countUDP(conn, id.LocalAddress.Len() == 4, false)
		}
		go func() { e.udp(ctx, meta(17, id), conn, ca) }()
		return true
	})
	s.SetTransportProtocolHandler(udp.ProtocolNumber, uh.HandlePacket)
	link := new(tunLink)
	link.file.Store(file)
	e.ownIngress(ctx, link)
	if c.Backend == "vpn" {
		e.mu.Lock()
		if e.current == ctx && ctx.Err() == nil {
			e.vpnTun = link
		}
		e.mu.Unlock()
	}
	go func() {
		buf := make([]byte, 65535)
		for {
			file := link.file.Load()
			n, err := file.Read(buf)
			if err != nil {
				if e.retryTun(ctx, link, file) {
					continue
				}
				return
			}
			if n < 1 {
				continue
			}
			var proto tcpip.NetworkProtocolNumber
			switch buf[0] >> 4 {
			case 4:
				proto = ipv4.ProtocolNumber
			case 6:
				proto = ipv6.ProtocolNumber
			default:
				continue
			}
			if tap != nil {
				tap.Record(buf[:n], true)
			}
			p := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(append([]byte(nil), buf[:n]...))})
			traffic.up.Add(int64(n))
			device.InjectInbound(proto, p)
			p.DecRef()
		}
	}()
	go func() {
		for {
			p := device.ReadContext(ctx)
			if p == nil {
				e.stopIngress(ctx)
				return
			}
			v := p.ToView()
			p.DecRef()
			for {
				file := link.file.Load()
				n, err := file.Write(v.AsSlice())
				traffic.down.Add(int64(n))
				if err == nil {
					if tap != nil && n == v.Size() {
						tap.Record(v.AsSlice(), false)
					}
					break
				}
				if !e.retryTun(ctx, link, file) {
					v.Release()
					return
				}
				if n > 0 {
					break // never duplicate a partially sent packet
				}
			}
			v.Release()
		}
	}()
	context.AfterFunc(ctx, func() { device.Close(); s.Destroy() })
	return nil
}

type tunUDPConn struct {
	*gonet.UDPConn
	stack *stack.Stack
	id    stack.TransportEndpointID
}

// The connected forwarder always emits its original source port. For a
// changed port send via the same gVisor route without binding a competing
// endpoint that could swallow the app's next outgoing datagram.
func (c *tunUDPConn) WriteFrom(b []byte, port uint16) (int, error) {
	proto := ipv4.ProtocolNumber
	if c.id.LocalAddress.Len() == 16 {
		proto = ipv6.ProtocolNumber
	}
	route, err := c.stack.FindRoute(1, c.id.LocalAddress, c.id.RemoteAddress, proto, false)
	if err != nil {
		return 0, fmt.Errorf("UDP route: %s", err)
	}
	defer route.Release()
	pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
		ReserveHeaderBytes: int(route.MaxHeaderLength()) + header.UDPMinimumSize,
		Payload:            buffer.MakeWithData(append([]byte(nil), b...)),
	})
	defer pkt.DecRef()
	pkt.TransportProtocolNumber = udp.ProtocolNumber
	h := header.UDP(pkt.TransportHeader().Push(header.UDPMinimumSize))
	length := uint16(pkt.Size())
	h.Encode(&header.UDPFields{SrcPort: port, DstPort: c.id.RemotePort, Length: length})
	pseudo := header.PseudoHeaderChecksum(udp.ProtocolNumber, c.id.LocalAddress, c.id.RemoteAddress, length)
	sum := ^h.CalculateChecksum(checksum.Combine(pseudo, pkt.Data().Checksum()))
	if sum == 0 {
		sum = 0xffff
	}
	h.SetChecksum(sum)
	if err := route.WritePacket(stack.NetworkHeaderParams{Protocol: udp.ProtocolNumber, TTL: route.DefaultTTL()}, pkt); err != nil {
		return 0, fmt.Errorf("UDP reply: %s", err)
	}
	return len(b), nil
}

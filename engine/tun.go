package main

import (
	"context"
	"fmt"
	"os"
	"time"

	"dev.axiomcap/engine/internal/packets"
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
	"gvisor.dev/gvisor/pkg/waiter"
)

type ownerLookup func(int, string, int, string, int) string

func (e *Engine) connectTun(ctx context.Context, file *os.File, owner ownerLookup, ca *axiomCapCA) error {
	c, _, _ := e.config()
	source := "本地 VPN"
	if c.Backend == "tproxy" {
		// Root decides per address family which TCP packets to route here.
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
	var options tcpip.Error
	if c.Backend == "vpn" {
		// This half of a VPN flow is entirely local, over the kernel's TUN
		// queue. Android can reuse a client port after the forwarder closed
		// first. A gVisor TIME_WAIT socket shadows the forwarder (there is
		// no listening endpoint to receive a new SYN) for 60s by default.
		// Keep a short drain interval here only. Upstream sockets and
		// transparent proxy traffic retain their normal TCP lifetimes.
		tw := tcpip.TCPTimeWaitTimeoutOption(time.Second)
		options = s.SetTransportProtocolOption(tcp.ProtocolNumber, &tw)
	}
	for _, err := range []tcpip.Error{options, s.CreateNIC(nic, device), s.SetPromiscuousMode(nic, true), s.SetSpoofing(nic, true)} {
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
		go e.tcp(ctx, meta(6, id), gonet.NewTCPConn(&w, ep), ca)
	})
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, th.HandlePacket)
	uh := udp.NewForwarder(s, func(r *udp.ForwarderRequest) bool {
		var w waiter.Queue
		id := r.ID()
		ep, err := r.CreateEndpoint(&w)
		if err != nil {
			return false
		}
		go func() { e.udp(ctx, meta(17, id), gonet.NewUDPConn(&w, ep), ca) }()
		return true
	})
	s.SetTransportProtocolHandler(udp.ProtocolNumber, uh.HandlePacket)
	stop := func() {
		e.mu.Lock()
		defer e.mu.Unlock()
		if e.current == ctx && ctx.Err() == nil {
			e.cancel()
		}
	}
	e.ownIngress(ctx, file)
	go func() {
		defer stop()
		buf := make([]byte, 65535)
		for {
			n, err := file.Read(buf)
			if err != nil {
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
		defer stop()
		for {
			p := device.ReadContext(ctx)
			if p == nil {
				return
			}
			v := p.ToView()
			p.DecRef()
			n, err := file.Write(v.AsSlice())
			if tap != nil && err == nil && n == v.Size() {
				tap.Record(v.AsSlice(), false)
			}
			traffic.down.Add(int64(n))
			v.Release()
			if err != nil {
				return
			}
		}
	}()
	context.AfterFunc(ctx, func() { device.Close(); s.Destroy() })
	return nil
}

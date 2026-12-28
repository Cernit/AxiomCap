package main

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync"
	"syscall"
	"time"
)

// UDP sockets can send to several servers from one client port. Share an
// upstream mapping only for a known owner in the same capture and family.
// Policy, DNS tracking and content recording remain per destination.
type udpSource struct {
	ctx     context.Context
	app     string
	client  netip.AddrPort
	private *udpBinding
}

type udpMappings struct {
	mu      sync.RWMutex
	sockets map[udpSource]*udpMapping
}

type udpMapping struct {
	*net.UDPConn
	source udpSource
	pool   *udpMappings
	peers  map[netip.AddrPort]*udpBinding // protected by pool.mu
}

type udpBinding struct {
	mapping *udpMapping
	target  netip.AddrPort
	local   net.Conn
	dns     func([]byte)
	idle    time.Duration
}

func (pool *udpMappings) bind(ctx context.Context, f flow, local net.Conn, dns func([]byte), idle time.Duration) (*udpBinding, error) {
	target, err := netip.ParseAddrPort(f.addr())
	if err != nil {
		return nil, err
	}
	target = netip.AddrPortFrom(target.Addr().Unmap(), target.Port())
	b := &udpBinding{target: target, local: local, dns: dns, idle: idle}
	key := udpSource{ctx: ctx, app: f.App}
	if a, ok := local.RemoteAddr().(*net.UDPAddr); ok && a != nil {
		key.client = a.AddrPort()
		key.client = netip.AddrPortFrom(key.client.Addr().Unmap(), key.client.Port())
	}
	if f.App == "" || !key.client.IsValid() || key.client.Port() == 0 ||
		key.client.Addr().BitLen() != target.Addr().BitLen() || f.Protocol == "QUIC" || dnsPort(f.Port) {
		key.private = b
	}
	pool.mu.Lock()
	defer pool.mu.Unlock()
	if ctx.Err() != nil {
		return nil, ctx.Err()
	}
	if pool.sockets == nil {
		pool.sockets = make(map[udpSource]*udpMapping)
	}
	m := pool.sockets[key]
	if m == nil {
		network := "udp4"
		if target.Addr().Is6() {
			network = "udp6"
		}
		// Keep exact-peer flows kernel-filtered as well.
		var conn *net.UDPConn
		if key.private != nil {
			conn, err = net.DialUDP(network, nil, net.UDPAddrFromAddrPort(target))
		} else {
			conn, err = net.ListenUDP(network, nil)
		}
		if err != nil {
			return nil, err
		}
		m = &udpMapping{UDPConn: conn, source: key, pool: pool, peers: make(map[netip.AddrPort]*udpBinding)}
		pool.sockets[key] = m
		go m.receive()
	}
	if m.peers[target] != nil {
		return nil, errors.New("duplicate UDP endpoint")
	}
	b.mapping = m
	m.peers[target] = b
	return b, nil
}

func (b *udpBinding) send(payload []byte) error {
	var err error
	if b.mapping.source.private != nil {
		_, err = b.mapping.Write(payload)
	} else {
		_, err = b.mapping.WriteToUDPAddrPort(payload, b.target)
	}
	return err
}

func (b *udpBinding) close() {
	m := b.mapping
	m.pool.mu.Lock()
	delete(m.peers, b.target)
	last := len(m.peers) == 0
	if last && m.pool.sockets[m.source] == m {
		delete(m.pool.sockets, m.source)
	}
	m.pool.mu.Unlock()
	if last {
		_ = m.Close()
	}
}

// Only a known server with one unambiguous flow can change its reply port.
// DNS, QUIC and sockets without reliable attribution require exact matches.
func (m *udpMapping) match(from netip.AddrPort) *udpBinding {
	m.pool.mu.RLock()
	defer m.pool.mu.RUnlock()
	if b := m.peers[from]; b != nil || m.source.private != nil {
		return b
	}
	var candidate *udpBinding
	for target, b := range m.peers {
		if target.Addr() != from.Addr() {
			continue
		}
		if candidate != nil {
			return nil
		}
		candidate = b
	}
	return candidate
}

// Dropping a single datagram under buffer pressure must not strand the
// other direction. A terminal failure closes the affected app endpoint,
// waking its read loop so a later packet can create a fresh flow.
func udpPacketError(err error) bool {
	return errors.Is(err, syscall.ENOBUFS) || errors.Is(err, syscall.EAGAIN) || errors.Is(err, syscall.EINTR) || errors.Is(err, syscall.EMSGSIZE)
}

type udpPortWriter interface {
	WriteFrom([]byte, uint16) (int, error)
}

func (m *udpMapping) receive() {
	buf := make([]byte, 65535)
	for {
		n, from, err := m.ReadFromUDPAddrPort(buf)
		if err != nil {
			if udpPacketError(err) {
				continue
			}
			m.pool.mu.Lock()
			if m.pool.sockets[m.source] == m {
				delete(m.pool.sockets, m.source)
			}
			peers := make([]*udpBinding, 0, len(m.peers))
			for _, b := range m.peers {
				peers = append(peers, b)
			}
			m.pool.mu.Unlock()
			for _, b := range peers {
				_ = b.local.Close()
			}
			return
		}
		if m.source.ctx.Err() != nil {
			return
		}
		b := m.match(from)
		if b == nil {
			continue
		}
		_ = b.local.SetReadDeadline(time.Now().Add(b.idle))
		if b.dns != nil {
			b.dns(buf[:n])
		}
		if b.target == from {
			_, err = b.local.Write(buf[:n])
		} else if w, ok := b.local.(udpPortWriter); ok {
			_, err = w.WriteFrom(buf[:n], from.Port())
		}
		if err != nil && !udpPacketError(err) {
			_ = b.local.Close()
		}
	}
}

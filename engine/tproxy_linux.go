//go:build linux

package main

import (
	"context"
	"encoding/binary"
	"errors"
	"net"
	"syscall"
	"unsafe"

	"dev.axiomcap/engine/internal/rootrelay"
)

const (
	soOriginalDst     = 80 // SO_ORIGINAL_DST (<linux/netfilter_ipv4.h>)
	ip6tSoOriginalDst = 80 // IP6T_SO_ORIGINAL_DST (<linux/netfilter_ipv6/ip6_tables.h>)
)

func socketOriginalDst(conn *net.TCPConn) (net.IP, int, error) {
	raw, err := conn.SyscallConn()
	if err != nil {
		return nil, 0, err
	}
	local, ok := conn.LocalAddr().(*net.TCPAddr)
	if !ok {
		return nil, 0, errors.New("无法读取本地套接字地址")
	}
	isV4 := local.IP.To4() != nil
	var (
		dstIP   net.IP
		dstPort int
		sockErr error
	)
	if err := raw.Control(func(fd uintptr) {
		if isV4 {
			var buf [16]byte
			size := uint32(len(buf))
			_, _, errno := syscall.Syscall6(
				syscall.SYS_GETSOCKOPT,
				fd,
				uintptr(syscall.SOL_IP),
				uintptr(soOriginalDst),
				uintptr(unsafe.Pointer(&buf[0])),
				uintptr(unsafe.Pointer(&size)),
				0,
			)
			if errno != 0 {
				sockErr = errno
				return
			}
			family := binary.NativeEndian.Uint16(buf[0:2])
			if family != syscall.AF_INET {
				sockErr = errors.New("原始目标地址族不匹配")
				return
			}
			dstPort = int(binary.BigEndian.Uint16(buf[2:4]))
			dstIP = net.IPv4(buf[4], buf[5], buf[6], buf[7]).To4()
			return
		}
		var buf [28]byte
		size := uint32(len(buf))
		_, _, errno := syscall.Syscall6(
			syscall.SYS_GETSOCKOPT,
			fd,
			uintptr(syscall.SOL_IPV6),
			uintptr(ip6tSoOriginalDst),
			uintptr(unsafe.Pointer(&buf[0])),
			uintptr(unsafe.Pointer(&size)),
			0,
		)
		if errno != 0 {
			sockErr = errno
			return
		}
		family := binary.NativeEndian.Uint16(buf[0:2])
		if family != syscall.AF_INET6 {
			sockErr = errors.New("原始目标 IPv6 地址族不匹配")
			return
		}
		dstPort = int(binary.BigEndian.Uint16(buf[2:4]))
		ip := make(net.IP, net.IPv6len)
		copy(ip, buf[8:24])
		if v4 := ip.To4(); v4 != nil {
			ip = v4
		}
		dstIP = ip
	}); err != nil {
		return nil, 0, err
	}
	if sockErr != nil {
		return nil, 0, sockErr
	}
	if dstIP == nil || dstPort <= 0 || dstIP.IsLoopback() || dstIP.IsUnspecified() {
		return nil, 0, errors.New("忽略回环或无效原始目标")
	}
	return dstIP, dstPort, nil
}

// The Root helpers hold the transparent TCP and UDP sockets. The app owns the
// random abstract socket and accepts streams only from a Root peer.
func (e *Engine) listenRelay(ctx context.Context, owner ownerLookup, ca *axiomCapCA) string {
	name := rootrelay.Prefix + uid()
	ln, err := net.ListenUnix("unix", &net.UnixAddr{Name: "@" + name, Net: "unix"})
	if err != nil {
		return ""
	}
	traffic := e.counters()
	e.ownIngress(ctx, ln)
	go func() {
		for {
			c, err := ln.AcceptUnix()
			if err != nil {
				e.stopIngress(ctx)
				return
			}
			if !rootrelay.Peer(c, 0) {
				_ = c.Close()
				continue
			}
			go e.handleRelay(ctx, c, traffic, owner, ca)
		}
	}()
	return name
}

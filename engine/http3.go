package main

import (
	"context"
	"crypto/tls"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
)

// Pin the socket family to the known peer. On macOS we observed IPv4
// replies lost on dual-stack wildcard sockets even for loopback traffic.
func dialQUIC(ctx context.Context, dest string, tlsCfg *tls.Config, cfg *quic.Config) (*quic.Conn, error) {
	peer, err := net.ResolveUDPAddr("udp", dest)
	if err != nil {
		return nil, err
	}
	network := "udp6"
	if peer.IP.To4() != nil {
		network = "udp4"
	}
	socket, err := net.ListenUDP(network, nil)
	if err != nil {
		return nil, err
	}
	conn, err := quic.Dial(ctx, socket, peer, tlsCfg, cfg)
	if err != nil {
		socket.Close()
		return nil, err
	}
	// quic.Dial leaves ownership of its PacketConn with the caller.
	context.AfterFunc(conn.Context(), func() { socket.Close() })
	return conn, nil
}

// The socket goes to the original UDP endpoint, including alternate H3
// ports. TLS still authenticates the authority of the HTTP request.
func (e *Engine) h3Transport(dest string, version quic.Version) *http3.Transport {
	return e.h3TransportWithOptions(dest, version, "")
}

func (e *Engine) h3TransportWithOptions(dest string, version quic.Version, noSNIIP string) *http3.Transport {
	tr, _ := e.h3TransportWithPreconnect(dest, version, noSNIIP, nil)
	return tr
}

func (e *Engine) h3TransportWithPreconnect(dest string, version quic.Version, noSNIIP string, preconn *quic.Conn) (*http3.Transport, func()) {
	tlsCfg := &tls.Config{MinVersion: tls.VersionTLS13, RootCAs: e.originRoots}
	if noSNIIP != "" {
		tlsCfg.ServerName = noSNIIP
		tlsCfg.InsecureSkipVerify = true
	}
	tr := &http3.Transport{
		TLSClientConfig:    tlsCfg,
		QUICConfig:         &quic.Config{Versions: []quic.Version{version}, HandshakeIdleTimeout: 12 * time.Second, MaxIdleTimeout: 90 * time.Second},
		DisableCompression: true, MaxResponseHeaderBytes: 128 << 10,
	}
	var mu sync.Mutex
	avail := preconn
	if dest != "" || avail != nil {
		tr.Dial = func(ctx context.Context, addr string, tlsCfg *tls.Config, cfg *quic.Config) (*quic.Conn, error) {
			mu.Lock()
			c := avail
			avail = nil
			mu.Unlock()
			if c != nil && c.Context().Err() == nil {
				e.metrics.preconnectHit.Add(1)
				return c, nil
			}
			if preconn != nil {
				e.metrics.preconnectMiss.Add(1)
			}
			target := dest
			if target == "" {
				target = addr
			}
			return dialQUIC(ctx, target, tlsCfg, cfg)
		}
	}
	closeUnused := func() {
		mu.Lock()
		c := avail
		avail = nil
		mu.Unlock()
		if c != nil {
			_ = c.CloseWithError(0, "")
		}
	}
	return tr, closeUnused
}

func replayQUICVersion(transport string) quic.Version {
	if transport == "QUIC v2" {
		return quic.Version2
	}
	return quic.Version1
}

func (e *Engine) independentTransport(proto, transport string, u *url.URL) (http.RoundTripper, func()) {
	return e.independentTransportWithProxy(proto, transport, u, nil)
}

func (e *Engine) independentTransportWithProxy(proto, transport string, u *url.URL, proxy *proxyUpstream) (http.RoundTripper, func()) {
	secure := u.Scheme == "https"
	if proxy != nil && proxy.addr != "" {
		major := 1
		if (strings.HasSuffix(proto, "/2") || strings.HasSuffix(proto, "/2.0")) &&
			(secure || !strings.HasPrefix(proto, "HTTPS")) {
			major = 2
		}
		if secure {
			tr := e.transportWithProxy("", major, true, &proxyUpstream{addr: proxy.addr, target: "dynamic", auth: proxy.auth})
			return tr, tr.CloseIdleConnections
		}
		tr := e.httpProxyTransport(proxy.addr)
		return tr, tr.CloseIdleConnections
	}
	if secure && (strings.HasSuffix(proto, "/3") || strings.HasSuffix(proto, "/3.0")) {
		// Keep the transport's DNS resolution for hostnames. An IP literal
		// already determines the socket family and needs no lookup.
		dest := ""
		if net.ParseIP(u.Hostname()) != nil {
			port := u.Port()
			if port == "" {
				port = "443"
			}
			dest = net.JoinHostPort(u.Hostname(), port)
		}
		tr := e.h3Transport(dest, replayQUICVersion(transport))
		return tr, func() { _ = tr.Close() }
	}
	major := 1
	if (strings.HasSuffix(proto, "/2") || strings.HasSuffix(proto, "/2.0")) &&
		(secure || !strings.HasPrefix(proto, "HTTPS")) {
		major = 2
	}
	tr := e.transport("", major, secure)
	return tr, tr.CloseIdleConnections
}

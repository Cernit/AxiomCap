package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"io"
	"net"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/net/http2"
)

type bufferedConn struct {
	net.Conn
	reader io.Reader
	closed chan struct{}
	once   sync.Once
}

func (c *bufferedConn) Read(b []byte) (int, error) { return c.reader.Read(b) }
func (c *bufferedConn) Close() error {
	c.once.Do(func() { close(c.closed) })
	return c.Conn.Close()
}

type singleListener struct {
	client net.Conn
	closed <-chan struct{}
	sent   bool
}

func (l *singleListener) Accept() (net.Conn, error) {
	if !l.sent {
		l.sent = true
		return l.client, nil
	}
	<-l.closed
	return nil, net.ErrClosed
}
func (l *singleListener) Close() error   { return l.client.Close() }
func (l *singleListener) Addr() net.Addr { return l.client.LocalAddr() }

// Parse just the unencrypted ClientHello, retaining every byte for the upstream.
type inspectConn struct {
	net.Conn
	r io.Reader
}

func (s inspectConn) Read(b []byte) (int, error) { return s.r.Read(b) }
func (s inspectConn) Write([]byte) (int, error)  { return 0, io.EOF }

type clientHello struct {
	host   string
	protos []string
}

func (ch clientHello) offers(proto string) bool { return slices.Contains(ch.protos, proto) }

func visibleALPN(protos []string) string {
	var values []string
	for _, proto := range protos {
		if len(values) == 8 {
			break
		}
		if len(proto) > 0 && len(proto) <= 32 && strings.IndexFunc(proto, func(r rune) bool { return r < 33 || r > 126 }) == -1 {
			values = append(values, proto)
		}
	}
	return strings.Join(values, ", ")
}

func hello(conn net.Conn, r io.Reader) (clientHello, io.Reader) {
	var saved bytes.Buffer
	var ch clientHello
	probe := inspectConn{conn, io.TeeReader(io.LimitReader(r, 65536), &saved)}
	_ = tls.Server(probe, &tls.Config{GetConfigForClient: func(h *tls.ClientHelloInfo) (*tls.Config, error) {
		ch = clientHello{domain(h.ServerName), h.SupportedProtos}
		return nil, io.EOF
	}}).Handshake()
	return ch, io.MultiReader(&saved, r)
}
func (f flow) addr() string { return net.JoinHostPort(f.IP, strconv.Itoa(f.Port)) }
func inspectPort(port int) bool {
	switch port {
	case 80, 443, 853, 3000, 5000, 8000, 8080, 8081, 8443, 8888, 9000, 9090, 50051:
		return true
	}
	return false
}

func (c Config) httpsSource() string {
	if c.Backend == "tproxy" {
		return "Root 透明代理 · HTTPS 抓包"
	}
	return "VPN · HTTPS 抓包"
}

func (c Config) inspect() bool {
	if c.Mode == "debug" {
		return true
	}
	for _, r := range c.Rules {
		if r.Enabled && r.Host != "" && (r.Action == "block" || r.Action == "allow") {
			return true
		}
	}
	return false
}

// A known server-first endpoint cannot send its greeting until we dial it.
// Keep normal inspection whenever a control could need application metadata.
// Re-evaluate at connection time because rules and plugins can change live.
func (c Config) serverFirst(port int) bool {
	if port == 0 || port == 53 || port != c.serverFirstPort || c.HTTPS || !c.packetScope() {
		return false
	}
	for _, r := range c.Rules {
		if r.Enabled {
			return false
		}
	}
	for _, s := range c.Scripts {
		if s.Enabled {
			return false
		}
	}
	if h := c.plugins; h != nil {
		h.mu.RLock()
		defer h.mu.RUnlock()
		if h.network != nil {
			return false
		}
		for _, p := range h.list {
			if !p.saved.Enabled {
				continue
			}
			for _, kind := range []string{"request", "response", "responders", "passive"} {
				if len(p.pkg.Manifest.Contributes[kind]) != 0 {
					return false
				}
			}
		}
	}
	return true
}

// Wait only briefly on unknown ports. A server-first protocol must not wait for
// a client greeting. Once a TLS record starts, allow for a fragmented hello.
func inspectTCP(conn net.Conn, reader *bufio.Reader, f *flow) (clientHello, io.Reader) {
	delay := 150 * time.Millisecond
	if inspectPort(f.Port) {
		delay = 8 * time.Second
	}
	_ = conn.SetReadDeadline(time.Now().Add(delay))
	defer conn.SetReadDeadline(time.Time{})
	if b, err := reader.Peek(1); err == nil {
		switch {
		case b[0] == 0x10:
			if proto := mqttProtocol(reader); proto != "" {
				f.Protocol = proto
			}
		case b[0] == 22:
			prefix, err := reader.Peek(3)
			if err != nil || prefix[1] != 3 || prefix[2] > 4 {
				break
			}
			_ = conn.SetReadDeadline(time.Now().Add(8 * time.Second))
			ch, data := hello(conn, reader)
			f.Host, f.Protocol, f.ALPN = ch.host, "TLS", visibleALPN(ch.protos)
			f.Application = tlsApplication(ch)
			return ch, data
		case b[0] >= 'A' && b[0] <= 'Z':
			prefix, _ := reader.Peek(4)
			if string(prefix) == "PRI " {
				p, _ := reader.Peek(len(http2.ClientPreface))
				if string(p) == http2.ClientPreface {
					f.Protocol = "HTTP/2"
				}
			} else if isHTTP1(reader) {
				f.Protocol = "HTTP/1.1"
			}
		}
	}
	if f.Protocol == "TCP" {
		b, _ := reader.Peek(min(1024, reader.Buffered()))
		if proto := tcpProtocol(b, f.Port); proto != "" {
			f.Protocol = proto
		}
	}
	return clientHello{}, reader
}

func (e *Engine) tcp(ctx context.Context, f flow, conn net.Conn, ca *axiomCapCA) {
	conn = e.transportContent(ctx, &f, conn, false)
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	c, session, active := e.config()
	if ctx != active || ctx.Err() != nil {
		return
	}
	// The OS scopes the tunnel by UID. If a socket has a conflicting owner,
	// forward it without parsing, applying controls, or storing its contents.
	if c.Apps != nil && !c.Apps.allows("", f.App) {
		e.relayTCP(ctx, conn, conn, f.addr(), Exchange{}, false)
		return
	}
	f.Protocol, f.Transport = "TCP", "TCP"
	reader := bufio.NewReader(conn)
	if f.Port == 53 && c.inspect() {
		e.dnsTCP(ctx, f, conn, reader, session)
		return
	}
	var data io.Reader = reader
	var ch clientHello
	serverFirst := c.serverFirst(f.Port)
	if c.inspect() && !serverFirst {
		ch, data = inspectTCP(conn, reader, &f)
	}
	if ctx.Err() != nil {
		return
	}
	client := &bufferedConn{Conn: conn, reader: data, closed: make(chan struct{})}
	switch f.Protocol {
	case "HTTP/1.1":
		e.serve(ctx, client, client.closed, e.handler(f, f.addr(), false, session))
		return
	case "HTTP/2":
		e.serveH2(ctx, client, client.closed, f, false, session)
		return
	}
	x := e.record(f, session)
	x.Note = "未解析正文 · " + f.addr()
	if serverFirst {
		x.Note = "TCP 服务端先发 · " + f.addr()
	}
	if f.Protocol == "TLS" {
		x.Note = "TLS 加密透传 · " + f.addr()
	}
	r := c.match(f, nil, 0, "block", "allow")
	x.hit(r)
	if r != nil && (c.Mode != "debug" || r.Action == "block") {
		if !c.capturePaused {
			e.put(x)
		}
		if r.Action == "block" {
			return
		}
	}
	if f.Protocol == "TLS" {
		x.TLSReason = c.tlsDecision(f, ca, ch.offers("h2") || ch.offers("http/1.1") || len(ch.protos) == 0 && inspectPort(f.Port) && f.Port != 853)
	}
	if f.Protocol == "TLS" && x.TLSReason == "" {
		destAddr := f.addr()
		t := tls.Server(client, &tls.Config{
			GetCertificate: func(h *tls.ClientHelloInfo) (*tls.Certificate, error) {
				return ca.certificateForFlow(ctx, destAddr, h, false)
			},
			NextProtos:             []string{"h2", "http/1.1"},
			MinVersion:             tls.VersionTLS12,
			SessionTicketsDisabled: ca.hasShadowMac(),
		})
		_ = t.SetDeadline(time.Now().Add(12 * time.Second))
		if err := t.HandshakeContext(ctx); err != nil {
			x.State = "握手失败"
			x.TLSReason = "handshake"
			x.Note = "检查测试应用证书信任与 ALPN · " + err.Error()
			if !c.capturePaused {
				e.put(x)
			}
			return
		}
		_ = t.SetDeadline(time.Time{})
		f.ALPN = t.ConnectionState().NegotiatedProtocol
		f.Source = c.httpsSource()
		if f.ALPN == "h2" {
			e.serveH2(ctx, t, client.closed, f, true, session)
			return
		}
		e.serve(ctx, t, client.closed, e.handler(f, f.addr(), true, session))
		return
	}
	if c.capturePaused {
		e.resumeContent(conn, f, session)
	}
	e.relayTCP(ctx, conn, data, f.addr(), x, c.Mode == "debug" && !c.capturePaused)
}

func (e *Engine) relayTCP(ctx context.Context, conn net.Conn, data io.Reader, dest string, x Exchange, debug bool) {
	if debug {
		e.put(x)
	}
	d := net.Dialer{Timeout: 12 * time.Second}
	remote, err := d.DialContext(ctx, "tcp", dest)
	if err != nil {
		if debug {
			x.State = "连接失败"
			x.Note = err.Error()
			e.put(x)
		}
		return
	}
	defer remote.Close()
	cancel := context.AfterFunc(ctx, func() { _ = remote.Close() })
	defer cancel()
	if debug {
		x.State = "已连接"
		e.put(x)
	}
	if debug && strings.HasPrefix(x.Protocol, "MQTT/") {
		x.Note = "仅保留 PUBLISH 主题与消息预览"
		e.put(x)
		done := make(chan struct{})
		go func() {
			defer close(done)
			e.relayMQTT(remote, data, x, true)
			_ = remote.(*net.TCPConn).CloseWrite()
		}()
		e.relayMQTT(conn, remote, x, false)
		_ = conn.Close()
		_ = remote.Close()
		<-done
		e.endMessages(x.ID)
		return
	}
	go func() {
		_, _ = io.Copy(remote, data)
		_ = remote.(*net.TCPConn).CloseWrite()
	}()
	var src io.Reader = remote
	if debug && x.Protocol == "TCP" {
		reader := bufio.NewReader(remote)
		if _, err := reader.Peek(1); err == nil {
			b, _ := reader.Peek(min(1024, reader.Buffered()))
			if proto := tcpProtocol(b, x.Port); proto != "" {
				x.Protocol = proto
				e.put(x)
			}
		}
		src = reader
	}
	n, _ := io.Copy(conn, src)
	if debug {
		x.Size = n
		x.State = "连接结束"
		x.Duration = time.Now().UnixMilli() - x.At
		e.put(x)
	}
}
func (e *Engine) serve(ctx context.Context, client net.Conn, closed <-chan struct{}, h http.Handler) {
	protos := new(http.Protocols)
	protos.SetHTTP1(true)
	protos.SetHTTP2(true)
	protos.SetUnencryptedHTTP2(true)
	server := http.Server{Handler: h, Protocols: protos, HTTP2: &http.HTTP2Config{MaxConcurrentStreams: 128},
		ReadHeaderTimeout: 20 * time.Second, IdleTimeout: 90 * time.Second, MaxHeaderBytes: 128 << 10,
		BaseContext: func(net.Listener) context.Context { return ctx }}
	_ = server.Serve(&singleListener{client: client, closed: closed})
}

// Each downstream connection owns one upstream pool. Streams share a transport,
// never decisions, request contexts or mutable exchange data.
func (e *Engine) serveH2(ctx context.Context, conn net.Conn, closed <-chan struct{}, f flow, secure bool, session string) {
	tr := e.transport(f.addr(), 2, secure)
	defer tr.CloseIdleConnections()
	e.serve(ctx, conn, closed, e.proxy(f, secure, session, tr))
}

package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"errors"
	"io"
	"net"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"golang.org/x/net/http2"
)

const (
	recentH2Window      = 2 * time.Second
	recentH2StartSkew   = 250 * time.Millisecond
	recentH2PruneAge    = 10 * time.Second
	recentH2MaxEntries  = 256
	recentH2SiblingWait = 30 * time.Millisecond
)

var tlsHandshakeTimeout = 12 * time.Second

type recentH2Key struct {
	session, app, host string
}

// Tracks recent successful HTTP/2 TLS handshakes per (session, app, host) so
// speculative parallel handshakes aborted cleanly by clients like Cronet/Chromium
// right after a sibling negotiates h2 are not misclassified as cert/ALPN failures.
type recentH2Tracker struct {
	mu       sync.Mutex
	lastH2   map[recentH2Key]time.Time
	inflight map[recentH2Key]int
	waiters  map[recentH2Key][]chan struct{}
}

func (t *recentH2Tracker) begin(session, app, host string) func() {
	if t == nil || session == "" || host == "" {
		return nil
	}
	key := recentH2Key{session: session, app: app, host: host}
	t.mu.Lock()
	if t.inflight == nil {
		t.inflight = make(map[recentH2Key]int)
	}
	t.inflight[key]++
	t.mu.Unlock()
	var once sync.Once
	return func() {
		once.Do(func() {
			t.mu.Lock()
			if n := t.inflight[key] - 1; n > 0 {
				t.inflight[key] = n
			} else {
				delete(t.inflight, key)
				t.wakeLocked(key)
			}
			t.mu.Unlock()
		})
	}
}

func (t *recentH2Tracker) recordH2(session, app, host string, at time.Time) {
	if t == nil || session == "" || host == "" {
		return
	}
	key := recentH2Key{session: session, app: app, host: host}
	t.mu.Lock()
	if t.lastH2 == nil {
		t.lastH2 = make(map[recentH2Key]time.Time)
	}
	if len(t.lastH2) >= recentH2MaxEntries {
		cutoff := at.Add(-recentH2PruneAge)
		for k, ts := range t.lastH2 {
			if ts.Before(cutoff) {
				delete(t.lastH2, k)
			}
		}
		if len(t.lastH2) >= recentH2MaxEntries {
			var oldestKey recentH2Key
			var oldestAt time.Time
			for k, ts := range t.lastH2 {
				if oldestAt.IsZero() || ts.Before(oldestAt) {
					oldestKey, oldestAt = k, ts
				}
			}
			if !oldestAt.IsZero() {
				delete(t.lastH2, oldestKey)
			}
		}
	}
	if prev, ok := t.lastH2[key]; !ok || at.After(prev) {
		t.lastH2[key] = at
	}
	t.wakeLocked(key)
	t.mu.Unlock()
}

func (t *recentH2Tracker) wakeLocked(key recentH2Key) {
	ws := t.waiters[key]
	if len(ws) == 0 {
		return
	}
	delete(t.waiters, key)
	for _, ch := range ws {
		close(ch)
	}
}

func (t *recentH2Tracker) hadRecentH2Locked(key recentH2Key, started, now time.Time) bool {
	at, ok := t.lastH2[key]
	if !ok {
		return false
	}
	return !at.Before(started.Add(-recentH2StartSkew)) && now.Sub(at) <= recentH2Window
}

func (t *recentH2Tracker) isCanceledH2Race(session, app, host string, started time.Time) bool {
	if t == nil || session == "" || host == "" {
		return false
	}
	key := recentH2Key{session: session, app: app, host: host}
	t.mu.Lock()
	if t.hadRecentH2Locked(key, started, time.Now()) {
		t.mu.Unlock()
		return true
	}
	if t.inflight[key] <= 0 {
		t.mu.Unlock()
		return false
	}
	ch := make(chan struct{})
	if t.waiters == nil {
		t.waiters = make(map[recentH2Key][]chan struct{})
	}
	t.waiters[key] = append(t.waiters[key], ch)
	t.mu.Unlock()

	timer := time.NewTimer(recentH2SiblingWait)
	select {
	case <-ch:
		if !timer.Stop() {
			select {
			case <-timer.C:
			default:
			}
		}
	case <-timer.C:
	}

	t.mu.Lock()
	if ws := t.waiters[key]; len(ws) > 0 {
		for i, w := range ws {
			if w == ch {
				ws = slices.Delete(ws, i, i+1)
				break
			}
		}
		if len(ws) == 0 {
			delete(t.waiters, key)
		} else {
			t.waiters[key] = ws
		}
	}
	matched := t.hadRecentH2Locked(key, started, time.Now())
	t.mu.Unlock()
	return matched
}

func isClientAbortedHandshake(err error) bool {
	if err == nil {
		return false
	}
	// Any explicit peer TLS alert (e.g. bad certificate / unknown CA) is a real
	// handshake rejection rather than a client-side speculative socket cancel.
	var alert tls.AlertError
	if errors.As(err, &alert) || strings.Contains(err.Error(), "remote error: tls:") {
		return false
	}
	return errors.Is(err, io.EOF) ||
		errors.Is(err, io.ErrUnexpectedEOF) ||
		errors.Is(err, syscall.ECONNRESET) ||
		errors.Is(err, syscall.EPIPE)
}

func isUpstreamDrivenHandshakeError(err error) bool {
	if isClientAbortedHandshake(err) {
		return true
	}
	var ne net.Error
	return errors.As(err, &ne) && ne.Timeout()
}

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
	raw    []byte
	fp     string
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
		ch = clientHello{host: domain(h.ServerName), protos: h.SupportedProtos}
		return nil, io.EOF
	}}).Handshake()
	if saved.Len() > 0 {
		ch.raw = bytes.Clone(saved.Bytes())
	}
	return ch, io.MultiReader(&saved, r)
}
func (f flow) addr() string {
	if f.upstream != nil && f.upstream.target != "" {
		return f.upstream.target
	}
	host := f.IP
	if host == "" {
		host = f.Host
	}
	if host == "" {
		return ""
	}
	return net.JoinHostPort(host, strconv.Itoa(f.Port))
}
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
	if f.localProxy || inspectPort(f.Port) {
		delay = 8 * time.Second
	}
	_ = conn.SetReadDeadline(time.Now().Add(delay))
	defer conn.SetReadDeadline(time.Time{})
	if b, err := reader.Peek(1); err == nil {
		if f.localProxy {
			if b[0] >= 'A' && b[0] <= 'Z' {
				if isHTTPConnect(reader) {
					f.Protocol = "CONNECT"
				} else if isHTTPProxyForm(reader) {
					f.Protocol = "HTTP_PROXY"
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
			if ch.host != "" {
				f.Host = ch.host
			}
			f.Protocol, f.ALPN = "TLS", visibleALPN(ch.protos)
			f.Application = tlsApplication(ch)
			return ch, data
		case b[0] >= 'A' && b[0] <= 'Z':
			prefix, _ := reader.Peek(4)
			if string(prefix) == "PRI " {
				p, _ := reader.Peek(len(http2.ClientPreface))
				if string(p) == http2.ClientPreface {
					f.Protocol = "HTTP/2"
				}
			} else if f.upstream == nil && isHTTPConnect(reader) {
				f.Protocol = "CONNECT"
			} else if f.upstream == nil && isHTTPProxyForm(reader) {
				f.Protocol = "HTTP_PROXY"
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
	e.tcpWithReader(ctx, f, conn, bufio.NewReader(conn), ca)
}

func (e *Engine) tcpWithReader(ctx context.Context, f flow, conn net.Conn, reader *bufio.Reader, ca *axiomCapCA) {
	c, session, active := e.config()
	if ctx != active || ctx.Err() != nil {
		return
	}
	// The OS scopes the tunnel by UID. If a socket has a conflicting owner,
	// forward it without parsing, applying controls, or storing its contents.
	if c.Apps != nil && !c.Apps.allows("", f.App) {
		e.relayTCP(ctx, conn, reader, f, Exchange{}, false)
		return
	}
	f.Protocol, f.Transport = "TCP", "TCP"
	if f.Port == 53 && !f.localProxy {
		e.dnsTCP(ctx, f, conn, reader, session)
		return
	}
	var data io.Reader = reader
	var ch clientHello
	serverFirst := !f.localProxy && f.upstream == nil && c.serverFirst(f.Port)
	if !serverFirst {
		ch, data = inspectTCP(conn, reader, &f)
	}
	if ctx.Err() != nil {
		return
	}
	if f.Protocol == "CONNECT" && f.upstream == nil {
		_ = conn.SetReadDeadline(time.Now().Add(15 * time.Second))
		creq, err := readConnectRequest(reader)
		_ = conn.SetReadDeadline(time.Time{})
		if err != nil {
			_, _ = io.WriteString(conn, "HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n")
			return
		}
		if _, err := io.WriteString(conn, "HTTP/1.1 200 Connection Established\r\n\r\n"); err != nil {
			return
		}
		inner := flow{
			Connection: f.Connection,
			App:        f.App,
			Source:     f.Source,
			IP:         creq.ip,
			Host:       creq.host,
			Port:       creq.port,
			upstream: &proxyUpstream{
				addr:   f.addr(),
				target: creq.targetAddr,
				auth:   creq.auth,
			},
		}
		e.tcpWithReader(ctx, inner, conn, reader, ca)
		return
	}
	if f.Protocol == "HTTP_PROXY" && f.upstream == nil {
		proxyAddr := f.addr()
		f.Protocol = "HTTP/1.1"
		f.localProxy = false
		f.upstream = &proxyUpstream{addr: proxyAddr}
		client := &bufferedConn{Conn: conn, reader: data, closed: make(chan struct{})}
		e.serve(ctx, client, client.closed, e.explicitProxyHandler(ctx, f, ca, session))
		return
	}
	client := &bufferedConn{Conn: conn, reader: data, closed: make(chan struct{})}
	switch f.Protocol {
	case "HTTP/1.1":
		tr := e.transportWithOptions(f.addr(), 1, false, f.upstream, "")
		defer tr.CloseIdleConnections()
		e.serve(ctx, client, client.closed, e.proxy(f, false, session, tr))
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
	if r != nil && r.Action == "block" {
		if !c.capturePaused {
			e.put(x)
		}
		return
	}
	var autoBypassHostKey string
	var autoBypassFP string
	if f.Protocol == "TLS" {
		sniFlow := f
		sniFlow.Host = ch.host
		x.TLSReason = c.tlsDecision(sniFlow, ca, ch.offers("h2") || ch.offers("http/1.1") || len(ch.protos) == 0 && inspectPort(f.Port) && f.Port != 853)
		if x.TLSReason == "" {
			autoBypassHostKey = autoBypassHost(sniFlow)
			autoBypassFP = clientHelloFingerprint(ch.raw)
			if c.TLS.autoBypassEnabled() && e.autoBypass.shouldBypass(session, f.App, autoBypassHostKey, autoBypassFP) {
				x.TLSReason = "auto_bypass"
				x.Note = "应用曾拒绝抓包证书，已自动加密透传 · " + f.addr()
			}
		}
	}
	if f.Protocol == "TLS" && x.TLSReason == "" {
		f.noSNI = !validServerName(ch.host)
		destAddr := f.addr()
		skipPreconnect := c.shouldSkipPreconnect(f, session)
		usePreconnect := c.upstreamPreconnectEnabled(ca.hasShadowMac()) && !skipPreconnect
		useMirror := c.upstreamMirrorEnabled(ca.hasShadowMac())
		idleTimeout := c.preconnectIdleTimeout()

		var preconn *upstreamPreconnect
		var preconnectDialErr error
		var preconnectBundleFailed bool
		defer func() {
			if preconn != nil {
				preconn.close()
			}
		}()

		t := tls.Server(client, &tls.Config{
			GetConfigForClient: func(h *tls.ClientHelloInfo) (*tls.Config, error) {
				if skipPreconnect {
					// Zero-upstream-connect guarantee for local responders, path-level
					// block rules, and 100% drop simulation: never dial or probe upstream
					// during TLS handshake.
					cert, err := ca.issueLeafForPreconnect(destAddr, h.ServerName, f.upstream, upstreamBundle{failed: true}, f.App)
					if err != nil {
						return nil, err
					}
					return &tls.Config{
						Certificates:           []tls.Certificate{*cert},
						NextProtos:             []string{"h2", "http/1.1"},
						MinVersion:             tls.VersionTLS12,
						SessionTicketsDisabled: ca.hasShadowMac(),
					}, nil
				}
				if !usePreconnect {
					cert, err := ca.certificateForFlowViaProxy(ctx, destAddr, h, false, f.upstream)
					if err != nil {
						return nil, err
					}
					_ = client.SetDeadline(time.Now().Add(tlsHandshakeTimeout))
					return &tls.Config{
						Certificates:           []tls.Certificate{*cert},
						NextProtos:             []string{"h2", "http/1.1"},
						MinVersion:             tls.VersionTLS12,
						SessionTicketsDisabled: ca.hasShadowMac(),
					}, nil
				}

				info, err := resolveLeafTarget(destAddr, h.ServerName, f.upstream)
				if err != nil {
					return nil, err
				}
				noSNIIP := ""
				if info.isIPTarget {
					noSNIIP = info.target
				}
				// Preserve empty ALPN when the client omitted the ALPN extension (common
				// for HTTP/1.1-only / WebSocket clients); offering h2 upstream would
				// cause an H2/H1 mismatch and break HTTP/1.1 Upgrade requests.
				alpnOffer := filterHTTPALPNs(h.SupportedProtos, nil)
				plan := upstreamDialPlan{
					destAddr:       destAddr,
					serverName:     info.target,
					noSNIIP:        noSNIIP,
					proxy:          f.upstream,
					rawClientHello: ch.raw,
					mirror:         useMirror,
					alpnOffer:      alpnOffer,
					timeout:        tlsHandshakeTimeout,
				}
				res, dialErr := e.dialUpstreamTLS(ctx, plan)
				if dialErr != nil {
					preconnectDialErr = dialErr
					preconnectBundleFailed = res.bundle.failed
				}
				cert, certErr := ca.issueLeafForPreconnect(destAddr, h.ServerName, f.upstream, res.bundle, f.App)
				if certErr != nil {
					if res.conn != nil {
						_ = res.conn.Close()
					}
					return nil, certErr
				}
				nextProtos := []string{"h2", "http/1.1"}
				if dialErr == nil && res.conn != nil {
					preconn = newUpstreamPreconnect(res, plan, idleTimeout)
					nextProtos = narrowDownstreamALPN(res.alpn, h.SupportedProtos)
				}
				// Give the downstream TLS flight a fresh deadline so a slow or timed-out
				// upstream preconnect cannot starve writing ServerHello back to the client.
				_ = client.SetDeadline(time.Now().Add(tlsHandshakeTimeout))
				return &tls.Config{
					Certificates:           []tls.Certificate{*cert},
					NextProtos:             nextProtos,
					MinVersion:             tls.VersionTLS12,
					SessionTicketsDisabled: ca.hasShadowMac(),
				}, nil
			},
			MinVersion:             tls.VersionTLS12,
			SessionTicketsDisabled: ca.hasShadowMac(),
		})
		h2Host := domain(ch.host)
		handshakeStarted := time.Now()
		var endHandshake func()
		if ch.offers("h2") && h2Host != "" {
			endHandshake = e.recentH2.begin(session, f.App, h2Host)
		}
		_ = t.SetDeadline(time.Now().Add(tlsHandshakeTimeout))
		err := t.HandshakeContext(ctx)
		if err == nil {
			e.autoBypass.recordSuccess(session, f.App, autoBypassHostKey, autoBypassFP)
			if t.ConnectionState().NegotiatedProtocol == "h2" && h2Host != "" {
				e.recentH2.recordH2(session, f.App, h2Host, time.Now())
			}
		}
		if endHandshake != nil {
			endHandshake()
		}
		if err != nil {
			if ch.offers("h2") && isClientAbortedHandshake(err) &&
				e.recentH2.isCanceledH2Race(session, f.App, h2Host, handshakeStarted) {
				x.State = "握手已取消"
				x.TLSReason = ""
				x.Note = "客户端已有同域名 HTTP/2 连接，取消冗余握手 · " + err.Error()
			} else if preconnectDialErr != nil && preconnectBundleFailed && isUpstreamDrivenHandshakeError(err) {
				x.State = "连接失败"
				x.TLSReason = ""
				x.Note = "上游连接失败 · " + preconnectDialErr.Error()
			} else {
				x.State = "握手失败"
				x.TLSReason = "handshake"
				if preconnectDialErr != nil && preconnectBundleFailed {
					x.Note = "上游预连接失败，无法获取上游证书 · " + preconnectDialErr.Error() + " · " + err.Error()
				} else {
					x.Note = "检查测试应用证书信任与 ALPN · " + err.Error()
				}
				if preconnectDialErr == nil && c.TLS.autoBypassEnabled() {
					if alert, ok := certRejectionAlert(err); ok {
						e.autoBypass.recordCertReject(session, f.App, autoBypassHostKey, autoBypassFP, alert)
					}
				}
			}
			if !c.capturePaused {
				e.put(x)
			}
			return
		}
		_ = t.SetDeadline(time.Time{})
		f.ALPN = t.ConnectionState().NegotiatedProtocol
		f.Source = c.httpsSource()
		if preconn != nil {
			if preconn.upALPN == "h2" && f.ALPN != "h2" {
				preconn.close()
				preconn = nil
			} else {
				rt, closeRT := e.roundTripperForPreconnect(preconn)
				defer closeRT()
				e.serve(ctx, t, client.closed, e.proxyWithPreconnect(f, true, session, rt, preconn))
				return
			}
		}
		if f.ALPN == "h2" {
			e.serveH2(ctx, t, client.closed, f, true, session)
			return
		}
		noSNIIP := ""
		if f.noSNI {
			noSNIIP = f.IP
		}
		tr := e.transportWithOptions(f.addr(), 1, true, f.upstream, noSNIIP)
		defer tr.CloseIdleConnections()
		e.serve(ctx, t, client.closed, e.proxy(f, true, session, tr))
		return
	}
	if c.capturePaused {
		e.resumeContent(conn, f, session)
	}
	e.relayTCP(ctx, conn, data, f, x, !c.capturePaused)
}

func (e *Engine) relayTCP(ctx context.Context, conn net.Conn, data io.Reader, f flow, x Exchange, debug bool) {
	if debug {
		e.put(x)
	}
	remote, err := e.dialUpstreamTCP(ctx, f, 12*time.Second)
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
			closeWrite(remote)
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
		closeWrite(remote)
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
	noSNIIP := ""
	if secure && f.noSNI {
		noSNIIP = f.IP
	}
	tr := e.transportWithOptions(f.addr(), 2, secure, f.upstream, noSNIIP)
	defer tr.CloseIdleConnections()
	e.serve(ctx, conn, closed, e.proxy(f, secure, session, tr))
}

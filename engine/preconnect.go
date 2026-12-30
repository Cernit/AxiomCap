package main

import (
	"context"
	"crypto/tls"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	"github.com/quic-go/quic-go"
	"golang.org/x/net/http/httpguts"
	"golang.org/x/net/http2"
)

const defaultPreconnectIdleTimeout = 30 * time.Second

// Go-side diagnostic metrics (§11.2). Never emitted into Zygisk protocol.h.
type unpinMetrics struct {
	preconnectHit           atomic.Int64
	preconnectMiss          atomic.Int64
	upstreamHandshakeFailed atomic.Int64
	quicProbeFallback       atomic.Int64
	helloMirrorOK           atomic.Int64
	helloMirrorFallback     atomic.Int64
	leafKeystoreSignCount   atomic.Int64
}

type unpinMetricsSnapshot struct {
	PreconnectHit           int64
	PreconnectMiss          int64
	UpstreamHandshakeFailed int64
	QUICProbeFallback       int64
	HelloMirrorOK           int64
	HelloMirrorFallback     int64
	LeafKeystoreSignCount   int64
}

func (m *unpinMetrics) snapshot() unpinMetricsSnapshot {
	if m == nil {
		return unpinMetricsSnapshot{}
	}
	return unpinMetricsSnapshot{
		PreconnectHit:           m.preconnectHit.Load(),
		PreconnectMiss:          m.preconnectMiss.Load(),
		UpstreamHandshakeFailed: m.upstreamHandshakeFailed.Load(),
		QUICProbeFallback:       m.quicProbeFallback.Load(),
		HelloMirrorOK:           m.helloMirrorOK.Load(),
		HelloMirrorFallback:     m.helloMirrorFallback.Load(),
		LeafKeystoreSignCount:   m.leafKeystoreSignCount.Load(),
	}
}

// upstreamPreconnect owns an already-handshaked upstream TLS connection (standard *tls.Conn
// or *utls.UConn) established during GetConfigForClient so normal forwarding reuses the
// exact same connection that supplied the replayed upstream certificate bundle.
type upstreamPreconnect struct {
	mu          sync.Mutex
	conn        net.Conn
	isUTLS      bool
	upALPN      string
	bundle      upstreamBundle
	destAddr    string
	serverName  string
	noSNIIP     string
	proxy       *proxyUpstream
	rawHello    []byte
	mirror      bool
	hadALPN     bool
	idleTimeout time.Duration
	timer       *time.Timer
	pausedCount int
	taken       bool
	closed      bool
	createdAt   time.Time
}

func newUpstreamPreconnect(
	res upstreamDialResult,
	plan upstreamDialPlan,
	idleTimeout time.Duration,
) *upstreamPreconnect {
	if idleTimeout <= 0 {
		idleTimeout = defaultPreconnectIdleTimeout
	}
	p := &upstreamPreconnect{
		conn:        res.conn,
		isUTLS:      res.isUTLS,
		upALPN:      res.alpn,
		bundle:      res.bundle,
		destAddr:    plan.destAddr,
		serverName:  plan.serverName,
		noSNIIP:     plan.noSNIIP,
		proxy:       plan.proxy,
		rawHello:    plan.rawClientHello,
		mirror:      plan.mirror,
		hadALPN:     len(plan.alpnOffer) > 0,
		idleTimeout: idleTimeout,
		createdAt:   time.Now(),
	}
	p.timer = time.AfterFunc(idleTimeout, p.onIdleTimeout)
	return p
}

func (p *upstreamPreconnect) onIdleTimeout() {
	if p == nil {
		return
	}
	p.mu.Lock()
	if p.taken || p.closed || p.pausedCount > 0 {
		p.mu.Unlock()
		return
	}
	c := p.conn
	p.conn = nil
	p.closed = true
	p.mu.Unlock()
	if c != nil {
		_ = c.Close()
	}
}

// pauseIdle freezes the preconnect idle timeout while a request is held at a breakpoint.
func (p *upstreamPreconnect) pauseIdle() {
	if p == nil {
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	p.pausedCount++
	if p.timer != nil {
		p.timer.Stop()
	}
}

// resumeIdle restarts the preconnect idle timeout once the breakpoint releases.
func (p *upstreamPreconnect) resumeIdle() {
	if p == nil {
		return
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.pausedCount > 0 {
		p.pausedCount--
	}
	if p.pausedCount == 0 && !p.taken && !p.closed && p.conn != nil {
		if p.timer != nil {
			p.timer.Reset(p.idleTimeout)
		} else {
			p.timer = time.AfterFunc(p.idleTimeout, p.onIdleTimeout)
		}
	}
}

// take atomically transfers ownership of the preconnected net.Conn to the transport.
// Once taken, the slot will never close the connection (safe for 101 WebSocket upgrades).
func (p *upstreamPreconnect) take() (net.Conn, bool) {
	if p == nil {
		return nil, false
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.taken || p.closed || p.conn == nil {
		return nil, false
	}
	p.taken = true
	if p.timer != nil {
		p.timer.Stop()
	}
	c := p.conn
	p.conn = nil
	return c, true
}

// close closes the preconnected connection only if ownership was never transferred.
func (p *upstreamPreconnect) close() {
	if p == nil {
		return
	}
	p.mu.Lock()
	if p.timer != nil {
		p.timer.Stop()
	}
	if p.taken || p.closed {
		p.closed = true
		p.mu.Unlock()
		return
	}
	c := p.conn
	p.conn = nil
	p.closed = true
	p.mu.Unlock()
	if c != nil {
		_ = c.Close()
	}
}

// h2PreconnectRoundTripper serves HTTP/2 over a preconnected net.Conn (supporting both
// *crypto/tls.Conn and *utls.UConn via x/net/http2.Transport.NewClientConn). Concurrent
// downstream streams share the single preconnected ClientConn without racing DialTLSContext.
type h2PreconnectRoundTripper struct {
	engine   *Engine
	pre      *upstreamPreconnect
	h2Tr     *http2.Transport
	mu       sync.Mutex
	cc       *http2.ClientConn
	usedPre  bool
	closed   bool
	h1Backup *http.Transport
}

func newH2PreconnectRoundTripper(e *Engine, pre *upstreamPreconnect) *h2PreconnectRoundTripper {
	return &h2PreconnectRoundTripper{
		engine: e,
		pre:    pre,
		h2Tr: &http2.Transport{
			DisableCompression:         true,
			MaxReadFrameSize:           1 << 20,
			StrictMaxConcurrentStreams: false,
		},
	}
}

func isHTTP1UpgradeRequest(req *http.Request) bool {
	return req != nil && req.Header.Get("Upgrade") != "" &&
		httpguts.HeaderValuesContainsToken(req.Header.Values("Connection"), "upgrade")
}

func (rt *h2PreconnectRoundTripper) RoundTrip(req *http.Request) (*http.Response, error) {
	// HTTP/2 forbids connection-level Upgrade headers (RFC 9113 §8.2.2).
	// Route any HTTP/1.1 Upgrade (e.g. WebSocket) over a dedicated HTTP/1.1 dial.
	if isHTTP1UpgradeRequest(req) {
		return rt.roundTripHTTP1Upgrade(req)
	}
	cc, h1Fallback, err := rt.acquireClientConn(req.Context())
	if err != nil {
		return nil, err
	}
	if h1Fallback != nil {
		return h1Fallback.RoundTrip(req)
	}
	return cc.RoundTrip(req)
}

func (rt *h2PreconnectRoundTripper) roundTripHTTP1Upgrade(req *http.Request) (*http.Response, error) {
	rt.mu.Lock()
	closed := rt.closed
	rt.mu.Unlock()
	if closed {
		return nil, net.ErrClosed
	}
	protos := new(http.Protocols)
	protos.SetHTTP1(true)
	protos.SetHTTP2(false)
	h1 := &http.Transport{
		Protocols:              protos,
		DisableCompression:     true,
		DisableKeepAlives:      true,
		TLSHandshakeTimeout:    15 * time.Second,
		ResponseHeaderTimeout:  60 * time.Second,
		MaxResponseHeaderBytes: 128 << 10,
		DialTLSContext: func(dctx context.Context, network, address string) (net.Conn, error) {
			alpn := []string{"http/1.1"}
			if !rt.pre.hadALPN {
				alpn = nil
			}
			res, err := rt.engine.dialUpstreamTLS(dctx, upstreamDialPlan{
				destAddr:       rt.pre.destAddr,
				serverName:     rt.pre.serverName,
				noSNIIP:        rt.pre.noSNIIP,
				proxy:          rt.pre.proxy,
				rawClientHello: rt.pre.rawHello,
				mirror:         rt.pre.mirror,
				alpnOffer:      alpn,
				timeout:        15 * time.Second,
			})
			if err != nil {
				return nil, err
			}
			return res.conn, nil
		},
	}
	return h1.RoundTrip(req)
}

func (rt *h2PreconnectRoundTripper) acquireClientConn(ctx context.Context) (*http2.ClientConn, *http.Transport, error) {
	rt.mu.Lock()
	if rt.closed {
		rt.mu.Unlock()
		return nil, nil, net.ErrClosed
	}
	if rt.cc != nil && rt.cc.CanTakeNewRequest() {
		cc := rt.cc
		rt.mu.Unlock()
		return cc, nil, nil
	}
	if !rt.usedPre {
		rt.usedPre = true
		if conn, ok := rt.pre.take(); ok {
			cc, err := rt.h2Tr.NewClientConn(conn)
			if err == nil {
				rt.cc = cc
				rt.mu.Unlock()
				rt.engine.metrics.preconnectHit.Add(1)
				return cc, nil, nil
			}
			_ = conn.Close()
		}
	}
	// Replace an expired/closed H2 connection with a fresh upstream dial.
	if old := rt.cc; old != nil {
		rt.cc = nil
		go old.Close()
	}
	rt.mu.Unlock()

	rt.engine.metrics.preconnectMiss.Add(1)
	plan := upstreamDialPlan{
		destAddr:       rt.pre.destAddr,
		serverName:     rt.pre.serverName,
		noSNIIP:        rt.pre.noSNIIP,
		proxy:          rt.pre.proxy,
		rawClientHello: rt.pre.rawHello,
		mirror:         rt.pre.mirror,
		alpnOffer:      []string{"h2", "http/1.1"},
		timeout:        15 * time.Second,
	}
	res, err := rt.engine.dialUpstreamTLS(ctx, plan)
	if err != nil {
		return nil, nil, err
	}
	if res.alpn != "h2" {
		// Upstream downgraded to HTTP/1.1 on reconnect: wrap single-use H1 transport.
		rt.mu.Lock()
		defer rt.mu.Unlock()
		if rt.closed {
			_ = res.conn.Close()
			return nil, nil, net.ErrClosed
		}
		var once sync.Once
		c := res.conn
		protos := new(http.Protocols)
		protos.SetHTTP1(true)
		protos.SetHTTP2(false)
		h1 := &http.Transport{
			Protocols:              protos,
			DisableCompression:     true,
			DisableKeepAlives:      false,
			IdleConnTimeout:        90 * time.Second,
			TLSHandshakeTimeout:    15 * time.Second,
			ResponseHeaderTimeout:  60 * time.Second,
			MaxResponseHeaderBytes: 128 << 10,
			DialTLSContext: func(dctx context.Context, network, address string) (net.Conn, error) {
				var claimed net.Conn
				once.Do(func() { claimed = c; c = nil })
				if claimed != nil {
					return claimed, nil
				}
				r2, err2 := rt.engine.dialUpstreamTLS(dctx, upstreamDialPlan{
					destAddr:       rt.pre.destAddr,
					serverName:     rt.pre.serverName,
					noSNIIP:        rt.pre.noSNIIP,
					proxy:          rt.pre.proxy,
					rawClientHello: rt.pre.rawHello,
					mirror:         rt.pre.mirror,
					alpnOffer:      []string{"http/1.1"},
					timeout:        15 * time.Second,
				})
				if err2 != nil {
					return nil, err2
				}
				return r2.conn, nil
			},
		}
		if rt.h1Backup != nil {
			rt.h1Backup.CloseIdleConnections()
		}
		rt.h1Backup = h1
		return nil, h1, nil
	}

	cc, err := rt.h2Tr.NewClientConn(res.conn)
	if err != nil {
		_ = res.conn.Close()
		return nil, nil, err
	}
	rt.mu.Lock()
	if rt.closed {
		rt.mu.Unlock()
		_ = cc.Close()
		return nil, nil, net.ErrClosed
	}
	if rt.cc != nil && rt.cc.CanTakeNewRequest() {
		existing := rt.cc
		rt.mu.Unlock()
		_ = cc.Close()
		return existing, nil, nil
	}
	rt.cc = cc
	rt.mu.Unlock()
	return cc, nil, nil
}

func (rt *h2PreconnectRoundTripper) Close() {
	rt.mu.Lock()
	rt.closed = true
	cc := rt.cc
	rt.cc = nil
	h1 := rt.h1Backup
	rt.h1Backup = nil
	rt.mu.Unlock()
	rt.pre.close()
	if cc != nil {
		_ = cc.Close()
	}
	if h1 != nil {
		h1.CloseIdleConnections()
	}
}

// roundTripperForPreconnect returns a protocol-matched RoundTripper and cleanup hook
// for a preconnected upstream TLS connection (supporting both *tls.Conn and *utls.UConn).
func (e *Engine) roundTripperForPreconnect(pre *upstreamPreconnect) (http.RoundTripper, func()) {
	if pre.upALPN == "h2" {
		rt := newH2PreconnectRoundTripper(e, pre)
		return rt, rt.Close
	}
	// Pure HTTP/1.1 transport accepts arbitrary net.Conn from DialTLSContext,
	// including *utls.UConn, and keeps the preconnected socket alive for subsequent
	// requests on the same downstream HTTP/1.1 connection.
	protos := new(http.Protocols)
	protos.SetHTTP1(true)
	protos.SetHTTP2(false)
	tr := &http.Transport{
		Protocols:              protos,
		DisableCompression:     true,
		DisableKeepAlives:      false,
		IdleConnTimeout:        90 * time.Second,
		TLSHandshakeTimeout:    15 * time.Second,
		ResponseHeaderTimeout:  60 * time.Second,
		MaxResponseHeaderBytes: 128 << 10,
		DialTLSContext: func(ctx context.Context, network, address string) (net.Conn, error) {
			if conn, ok := pre.take(); ok {
				e.metrics.preconnectHit.Add(1)
				return conn, nil
			}
			e.metrics.preconnectMiss.Add(1)
			alpn := []string{"http/1.1"}
			if !pre.hadALPN {
				alpn = nil
			}
			res, err := e.dialUpstreamTLS(ctx, upstreamDialPlan{
				destAddr:       pre.destAddr,
				serverName:     pre.serverName,
				noSNIIP:        pre.noSNIIP,
				proxy:          pre.proxy,
				rawClientHello: pre.rawHello,
				mirror:         pre.mirror,
				alpnOffer:      alpn,
				timeout:        15 * time.Second,
			})
			if err != nil {
				return nil, err
			}
			return res.conn, nil
		},
	}
	return tr, func() {
		tr.CloseIdleConnections()
		pre.close()
	}
}

// narrowDownstreamALPN narrows the downstream ServerHello ALPN list so it matches what
// upstream actually negotiated without causing an H2/H1 mismatch.
func narrowDownstreamALPN(upALPN string, clientProtos []string) []string {
	if upALPN == "h2" {
		for _, p := range clientProtos {
			if p == "h2" {
				return []string{"h2"}
			}
		}
	}
	if upALPN == "http/1.1" {
		for _, p := range clientProtos {
			if p == "http/1.1" {
				return []string{"http/1.1"}
			}
		}
	}
	if len(clientProtos) == 0 {
		return nil
	}
	return []string{"http/1.1"}
}

// quicPreconnectCtxKey binds a per-connection quicPreconnectSlot into the
// context created by quic.Transport.ConnContext, guaranteeing strict 1:1 pairing
// between GetConfigForClient (via ClientHelloInfo.Context) and ln.Accept (via
// quic.Conn.Context) plus automatic cleanup when a downstream handshake fails.
type quicPreconnectCtxKey struct{}

type quicPreconnectSlot struct {
	mu          sync.Mutex
	conn        *quic.Conn
	idleTimeout time.Duration
	timer       *time.Timer
	taken       bool
	closed      bool
}

func newQuicPreconnectSlot(idleTimeout time.Duration) *quicPreconnectSlot {
	if idleTimeout <= 0 {
		idleTimeout = defaultPreconnectIdleTimeout
	}
	return &quicPreconnectSlot{idleTimeout: idleTimeout}
}

func quicPreconnectSlotFromContext(ctx context.Context) *quicPreconnectSlot {
	if ctx == nil {
		return nil
	}
	slot, _ := ctx.Value(quicPreconnectCtxKey{}).(*quicPreconnectSlot)
	return slot
}

func (s *quicPreconnectSlot) set(conn *quic.Conn) {
	if s == nil || conn == nil {
		if conn != nil {
			_ = conn.CloseWithError(0, "")
		}
		return
	}
	s.mu.Lock()
	if s.closed || s.taken {
		s.mu.Unlock()
		_ = conn.CloseWithError(0, "")
		return
	}
	prev := s.conn
	s.conn = conn
	if s.timer != nil {
		s.timer.Stop()
	}
	s.timer = time.AfterFunc(s.idleTimeout, s.closeUnused)
	s.mu.Unlock()
	if prev != nil {
		_ = prev.CloseWithError(0, "")
	}
}

func (s *quicPreconnectSlot) take() *quic.Conn {
	if s == nil {
		return nil
	}
	s.mu.Lock()
	if s.timer != nil {
		s.timer.Stop()
		s.timer = nil
	}
	if s.taken || s.closed {
		s.mu.Unlock()
		return nil
	}
	s.taken = true
	c := s.conn
	s.conn = nil
	s.mu.Unlock()
	if c != nil && c.Context().Err() != nil {
		_ = c.CloseWithError(0, "")
		return nil
	}
	return c
}

func (s *quicPreconnectSlot) closeUnused() {
	if s == nil {
		return
	}
	s.mu.Lock()
	if s.timer != nil {
		s.timer.Stop()
		s.timer = nil
	}
	if s.taken || s.closed {
		s.closed = true
		s.mu.Unlock()
		return
	}
	c := s.conn
	s.conn = nil
	s.closed = true
	s.mu.Unlock()
	if c != nil {
		_ = c.CloseWithError(0, "")
	}
}

// VerifyConnection wrapper for QUIC preconnect that captures the upstream certificate
// bundle before enforcing originRoots verification (or skipping for IP/no-SNI targets).
func (e *Engine) dialPreconnectQUIC(
	ctx context.Context,
	destAddr string,
	serverName string,
	isIPTarget bool,
	version quic.Version,
) (*quic.Conn, upstreamBundle, error) {
	dialCtx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()

	var captured upstreamBundle
	var capturedOK bool
	tlsCfg := &tls.Config{
		ServerName:         serverName,
		MinVersion:         tls.VersionTLS13,
		NextProtos:         []string{"h3"},
		InsecureSkipVerify: true, // Always run VerifyConnection so bundle is captured first.
		VerifyConnection: func(cs tls.ConnectionState) error {
			captured, capturedOK = captureConnectionState(cs)
			if isIPTarget {
				return nil
			}
			return verifyUpstreamCertificates(cs.PeerCertificates, serverName, e.originRoots)
		},
	}
	qCfg := &quic.Config{
		Versions:             []quic.Version{version},
		HandshakeIdleTimeout: 12 * time.Second,
		MaxIdleTimeout:       90 * time.Second,
	}
	conn, err := dialQUIC(dialCtx, destAddr, tlsCfg, qCfg)
	if err != nil {
		if !capturedOK {
			captured = upstreamBundle{failed: true}
		}
		return nil, captured, err
	}
	if !capturedOK {
		captured, capturedOK = captureConnectionState(conn.ConnectionState().TLS)
		if !capturedOK {
			captured = upstreamBundle{failed: true}
		}
	}
	return conn, captured, nil
}

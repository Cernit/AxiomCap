package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"github.com/quic-go/quic-go/qlog"
	"github.com/quic-go/quic-go/qlogwriter"
	"github.com/quic-go/quic-go/quicvarint"
)

// This is only a cheap prefilter. Don't label a datagram QUIC or act on its
// SNI until quic-go has authenticated and reassembled a real ClientHello.
func initialVersion(b []byte) quic.Version {
	if len(b) < 1200 || b[0]&0xc0 != 0xc0 {
		return 0
	}
	version := quic.Version(binary.BigEndian.Uint32(b[1:]))
	kind := (b[0] >> 4) & 3
	if !(version == quic.Version1 && kind == 0 || version == quic.Version2 && kind == 1) {
		return 0
	}
	if b[5] < 8 || b[5] > 20 {
		return 0
	}
	b = b[6+int(b[5]):]
	if b[0] > 20 {
		return 0
	}
	b = b[1+int(b[0]):]
	token, n, err := quicvarint.Parse(b)
	if err != nil || token > uint64(len(b)-n) {
		return 0
	}
	b = b[n+int(token):]
	length, n, err := quicvarint.Parse(b)
	if err != nil || length < 20 || length > uint64(len(b)-n) {
		return 0
	}
	return version
}

// Each UDP endpoint is already connected to a single app socket. Before
// committing to HTTP/3, save the original datagrams and suppress ALL writes
// (including ACKs and TLS alerts). For passthrough the listener is stopped
// first, then the exact buffered datagrams go to the true destination.
type quicEndpoint struct {
	net.Conn
	peer      net.Addr
	scratch   []byte
	pending   [][]byte // touched only by ReadFrom until Transport.Close returns
	committed atomic.Bool
}

func (p *quicEndpoint) ReadFrom(b []byte) (int, net.Addr, error) {
	if p.committed.Load() {
		p.pending = nil
		// Read whole datagrams for recording. A packet larger than the
		// QUIC reader's buffer must not terminate every connection ID.
		buf := p.scratch[:cap(p.scratch)]
		for {
			n, err := p.Read(buf)
			if err != nil {
				return 0, nil, err
			}
			if n <= len(b) {
				return copy(b, buf[:n]), p.peer, nil
			}
		}
	}
	if len(p.pending) >= 32 {
		return 0, nil, net.ErrClosed
	}
	var data []byte
	if len(p.pending) == 0 {
		data = p.scratch
	} else {
		buf := p.scratch[:cap(p.scratch)]
		n, err := p.Read(buf)
		if err != nil {
			return 0, nil, err
		}
		data = buf[:n]
	}
	p.pending = append(p.pending, bytes.Clone(data))
	if len(data) > len(b) {
		return 0, nil, net.ErrClosed
	}
	return copy(b, data), p.peer, nil
}

func (p *quicEndpoint) WriteTo(b []byte, _ net.Addr) (int, error) {
	if !p.committed.Load() {
		return len(b), nil
	}
	return p.Write(b)
}

// Tracks incoming QUIC connections before the first connection is accepted on a
// per-tuple listener. Because quic-go's Listener.Accept silently discards a failed
// client handshake (e.g. peer CONNECTION_CLOSE with CRYPTO_ERROR) and keeps waiting
// until the Accept context expires, cancelling Accept once all pending handshakes
// close avoids a misleading 12s "context deadline exceeded" delay and surfaces the
// peer's actual QUIC close reason.
type quicHandshakeTracker struct {
	mu         sync.Mutex
	pending    int
	accepted   bool
	armed      bool
	closed     bool
	reason     string
	certAlert  tls.AlertError
	certReject bool
	cancel     context.CancelFunc
}

type quicHandshakeTrace struct {
	tracker *quicHandshakeTracker
	done    sync.Once
}

type quicHandshakeRecorder struct {
	trace *quicHandshakeTrace
}

func (t *quicHandshakeTracker) tracer(_ context.Context, isClient bool, _ quic.ConnectionID) qlogwriter.Trace {
	if isClient {
		return nil
	}
	t.mu.Lock()
	if t.accepted {
		t.mu.Unlock()
		return nil
	}
	t.pending++
	t.closed = false
	t.mu.Unlock()
	return &quicHandshakeTrace{tracker: t}
}

func (tr *quicHandshakeTrace) AddProducer() qlogwriter.Recorder {
	return &quicHandshakeRecorder{trace: tr}
}

func (r *quicHandshakeRecorder) RecordEvent(ev qlogwriter.Event) {
	closed, ok := ev.(qlog.ConnectionClosed)
	if !ok {
		return
	}
	reason := formatQuicClose(closed)
	alert, certReject := quicCloseCertRejectionAlert(closed)
	r.trace.done.Do(func() {
		r.trace.tracker.onConnClosed(reason, alert, certReject)
	})
}

func (r *quicHandshakeRecorder) Close() error { return nil }

func (t *quicHandshakeTracker) onConnClosed(reason string, alert tls.AlertError, certReject bool) {
	t.mu.Lock()
	if t.accepted {
		t.mu.Unlock()
		return
	}
	if reason != "" {
		t.reason = reason
	}
	if certReject {
		t.certAlert = alert
		t.certReject = true
	}
	if t.pending > 0 {
		t.pending--
	}
	var cancel context.CancelFunc
	if t.pending == 0 {
		t.closed = true
		if t.armed && t.cancel != nil {
			cancel = t.cancel
			t.cancel = nil
		}
	}
	t.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

func (t *quicHandshakeTracker) arm(cancel context.CancelFunc) {
	t.mu.Lock()
	t.armed = true
	if t.closed && !t.accepted {
		t.mu.Unlock()
		cancel()
		return
	}
	t.cancel = cancel
	t.mu.Unlock()
}

func (t *quicHandshakeTracker) markAccepted() {
	t.mu.Lock()
	t.accepted = true
	t.cancel = nil
	t.mu.Unlock()
}

func (t *quicHandshakeTracker) failureReason() string {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.reason
}

func (t *quicHandshakeTracker) certRejection() (tls.AlertError, bool) {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.certAlert, t.certReject
}

func formatQuicClose(ev qlog.ConnectionClosed) string {
	reason := strings.TrimSpace(ev.Reason)
	var code string
	if ev.ConnectionError != nil {
		code = ev.ConnectionError.String()
	} else if ev.ApplicationError != nil {
		code = fmt.Sprintf("APP_ERROR (0x%x)", uint64(*ev.ApplicationError))
	} else if ev.Trigger != "" {
		code = string(ev.Trigger)
	}
	switch {
	case code != "" && reason != "":
		return code + ": " + reason
	case reason != "":
		return reason
	default:
		return code
	}
}

// inspectQUIC either serves authenticated HTTP/3 connections, or returns
// every original datagram for the existing UDP policy and forwarding path.
func (e *Engine) inspectQUIC(ctx context.Context, f flow, conn net.Conn, first []byte, version quic.Version, ca *axiomCapCA) (flow, [][]byte) {
	peer := conn.RemoteAddr()
	if peer == nil {
		return f, [][]byte{first}
	}
	endpoint := &quicEndpoint{Conn: conn, peer: peer, scratch: first}
	tr := &quic.Transport{
		Conn: endpoint,
		ConnContext: func(connCtx context.Context, _ *quic.ClientInfo) (context.Context, error) {
			cfg, _, _ := e.config()
			slot := newQuicPreconnectSlot(cfg.preconnectIdleTimeout())
			context.AfterFunc(connCtx, slot.closeUnused)
			return context.WithValue(connCtx, quicPreconnectCtxKey{}, slot), nil
		},
	}
	offer := make(chan clientHello, 1)
	decision := make(chan struct{})
	var claimed atomic.Bool
	var preconnectFailed atomic.Bool
	// Published by closing decision. A second handshake never inherits
	// permission from the first and cannot change the approved authority.
	var selected flow
	var selectedSession string
	tlsCfg := &tls.Config{
		MinVersion: tls.VersionTLS13, NextProtos: []string{http3.NextProtoH3},
		GetConfigForClient: func(h *tls.ClientHelloInfo) (*tls.Config, error) {
			hello := clientHello{
				host:   domain(h.ServerName),
				protos: h.SupportedProtos,
				fp:     quicClientHelloFingerprint(h),
			}
			primary := claimed.CompareAndSwap(false, true)
			if primary {
				offer <- hello
			}
			<-decision
			if !endpoint.committed.Load() {
				return nil, errors.New("QUIC passthrough")
			}
			cfg, curSession, current := e.config()
			if !primary {
				if current != ctx || ctx.Err() != nil || hello.host != selected.Host ||
					cfg.tlsDecision(selected, ca, hello.offers(http3.NextProtoH3)) != "" ||
					(cfg.TLS.autoBypassEnabled() && e.autoBypass.shouldBypass(curSession, selected.App, autoBypassHost(selected), hello.fp)) ||
					cfg.match(selected, nil, 0, "block") != nil {
					return nil, errors.New("QUIC connection outside active policy")
				}
			}
			if ca == nil {
				return nil, nil
			}
			destAddr := selected.addr()
			skipPreconnect := cfg.shouldSkipPreconnect(selected, curSession)
			usePreconnect := cfg.upstreamPreconnectEnabled(ca.hasShadowMac()) && !skipPreconnect
			if skipPreconnect {
				cert, err := ca.issueLeafForPreconnect(destAddr, h.ServerName, nil, upstreamBundle{failed: true}, selected.App)
				if err != nil {
					return nil, err
				}
				return &tls.Config{
					Certificates:           []tls.Certificate{*cert},
					NextProtos:             []string{http3.NextProtoH3},
					MinVersion:             tls.VersionTLS13,
					SessionTicketsDisabled: ca.hasShadowMac(),
				}, nil
			}
			if !usePreconnect {
				cert, err := ca.certificateForFlow(ctx, destAddr, h, true)
				if err != nil {
					return nil, err
				}
				return &tls.Config{
					Certificates:           []tls.Certificate{*cert},
					NextProtos:             []string{http3.NextProtoH3},
					MinVersion:             tls.VersionTLS13,
					SessionTicketsDisabled: ca.hasShadowMac(),
				}, nil
			}
			info, err := resolveLeafTarget(destAddr, h.ServerName, nil)
			if err != nil {
				return nil, err
			}
			upConn, bundle, dialErr := e.dialPreconnectQUIC(ctx, destAddr, info.target, info.isIPTarget, version)
			if dialErr != nil {
				preconnectFailed.Store(true)
				e.metrics.quicProbeFallback.Add(1)
				if bundle.failed {
					cert, ferr := ca.certificateForFlow(ctx, destAddr, h, true)
					if ferr != nil {
						return nil, ferr
					}
					return &tls.Config{
						Certificates:           []tls.Certificate{*cert},
						NextProtos:             []string{http3.NextProtoH3},
						MinVersion:             tls.VersionTLS13,
						SessionTicketsDisabled: ca.hasShadowMac(),
					}, nil
				}
			}
			cert, certErr := ca.issueLeafForPreconnect(destAddr, h.ServerName, nil, bundle, selected.App)
			if certErr != nil {
				if upConn != nil {
					_ = upConn.CloseWithError(0, "")
				}
				return nil, certErr
			}
			if dialErr == nil && upConn != nil {
				if slot := quicPreconnectSlotFromContext(h.Context()); slot != nil {
					slot.set(upConn)
				} else {
					_ = upConn.CloseWithError(0, "")
				}
			}
			return &tls.Config{
				Certificates:           []tls.Certificate{*cert},
				NextProtos:             []string{http3.NextProtoH3},
				MinVersion:             tls.VersionTLS13,
				SessionTicketsDisabled: ca.hasShadowMac(),
			}, nil
		},
	}
	if ca != nil {
		tlsCfg.SessionTicketsDisabled = ca.hasShadowMac()
	}
	_ = conn.SetReadDeadline(time.Time{})
	tracker := &quicHandshakeTracker{}
	ln, err := tr.Listen(tlsCfg, &quic.Config{
		Versions: []quic.Version{quic.Version1, quic.Version2}, HandshakeIdleTimeout: 12 * time.Second,
		MaxIdleTimeout: 90 * time.Second, MaxIncomingStreams: 128,
		Tracer: tracker.tracer,
	})
	if err != nil {
		close(decision)
		_ = tr.Close()
		return f, [][]byte{first}
	}
	var ch clientHello
	gotHello := false
	select {
	case ch = <-offer:
		gotHello = true
		f.Protocol, f.Transport = "QUIC", "QUIC "+version.String()
		f.Host, f.ALPN, f.Application = ch.host, visibleALPN(ch.protos), tlsApplication(ch)
	case <-ctx.Done():
	case <-time.After(300 * time.Millisecond):
	}
	c, session, active := e.config()
	var autoBypassHostKey string
	if gotHello {
		f.TLSReason = c.tlsDecision(f, ca, ch.offers(http3.NextProtoH3))
		if f.TLSReason == "" {
			autoBypassHostKey = autoBypassHost(f)
			if c.TLS.autoBypassEnabled() && e.autoBypass.shouldBypass(session, f.App, autoBypassHostKey, ch.fp) {
				f.TLSReason = "auto_bypass"
			}
		}
	}
	if gotHello && active == ctx && ctx.Err() == nil && f.TLSReason == "" &&
		c.match(f, nil, 0, "block") == nil {
		f.noSNI = !validServerName(ch.host)
		selected = f
		selectedSession = session
		_ = selectedSession
		endpoint.committed.Store(true)
	}
	close(decision)
	if !endpoint.committed.Load() {
		_ = tr.Close()
		if len(endpoint.pending) == 0 {
			return f, [][]byte{first}
		}
		return f, endpoint.pending
	}
	var workers sync.WaitGroup
	defer workers.Wait()
	defer tr.Close()
	defer ln.Close()
	f.Source, f.ALPN = c.httpsSource(), http3.NextProtoH3
	handshake, cancel := context.WithTimeout(ctx, 12*time.Second)
	tracker.arm(cancel)
	client, err := ln.Accept(handshake)
	cancel()
	if err != nil {
		if ctx.Err() == nil {
			if c.TLS.autoBypassEnabled() && !preconnectFailed.Load() {
				if alert, ok := quicCertRejectionAlert(err, tracker); ok {
					e.autoBypass.recordCertReject(session, f.App, autoBypassHostKey, ch.fp, alert)
				}
			}
			if !c.capturePaused {
				x := e.record(f, session)
				x.TLSReason = "handshake"
				detail := err.Error()
				if reason := tracker.failureReason(); reason != "" {
					detail = reason
				}
				x.State, x.Note = "握手失败", "检查测试应用证书信任与 HTTP/3 协商 · "+detail
				e.put(x)
			}
		}
		return f, nil
	}
	tracker.markAccepted()
	e.autoBypass.recordSuccess(session, f.App, autoBypassHostKey, ch.fp)
	// quic-go demultiplexes connection IDs on one UDP tuple. Keep the
	// listener alive while any request connection is still in use.
	acceptCtx, stop := context.WithCancel(ctx)
	defer stop()
	var live atomic.Int32
	for {
		if live.Load() >= 16 {
			if slot := quicPreconnectSlotFromContext(client.Context()); slot != nil {
				slot.closeUnused()
			}
			_ = client.CloseWithError(0x2, "connection limit")
		} else {
			live.Add(1)
			c := client
			var preconn *quic.Conn
			if slot := quicPreconnectSlotFromContext(c.Context()); slot != nil {
				preconn = slot.take()
			}
			workers.Go(func() {
				defer func() {
					if live.Add(-1) == 0 {
						stop()
					}
				}()
				e.serveHTTP3(c, f, session, preconn)
			})
		}
		client, err = ln.Accept(acceptCtx)
		if err != nil {
			break
		}
	}
	return f, nil
}

func (e *Engine) serveHTTP3(client *quic.Conn, f flow, session string, preconn *quic.Conn) {
	defer client.CloseWithError(0, "")
	version := client.ConnectionState().Version
	f.Transport = "QUIC " + version.String()
	noSNIIP := ""
	if f.noSNI {
		noSNIIP = f.IP
	}
	up, closePre := e.h3TransportWithPreconnect(f.addr(), version, noSNIIP, preconn)
	defer closePre()
	defer up.Close()
	srv := http3.Server{
		Handler: e.proxy(f, true, session, up), MaxHeaderBytes: 128 << 10,
		ReadHeaderTimeout: 20 * time.Second, IdleTimeout: 90 * time.Second,
	}
	_ = srv.ServeQUICConn(client)
}

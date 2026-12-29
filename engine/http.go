package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"maps"
	"mime"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/quic-go/quic-go"
	"golang.org/x/net/http/httpguts"
)

const (
	pass  = "原样放行"
	edit  = "修改放行"
	abort = "已终止"
)

func validate(m *Message, request bool) error {
	if m == nil || m.Partial || len(m.Body) > bodyLimit {
		return fmt.Errorf("内容不完整或超过 64 KiB")
	}
	if request {
		u, err := url.Parse(m.URL)
		if err != nil || u.Hostname() == "" || (u.Scheme != "http" && u.Scheme != "https") || u.User != nil || u.Fragment != "" ||
			!httpguts.ValidHostHeader(u.Host) || !httpguts.ValidHeaderFieldName(m.Method) || strings.EqualFold(m.Method, "CONNECT") {
			return fmt.Errorf("请检查 HTTP 方法和完整网址，不支持 CONNECT、片段和内嵌凭据")
		}
	} else if m.Code < 200 || m.Code > 599 || (m.Code == 204 || m.Code == 304) && len(m.Body) > 0 {
		return fmt.Errorf("请检查状态码和正文，204 与 304 不能有正文")
	}
	total := 0
	for i, fields := range []http.Header{m.Headers, m.Trailers} {
		for k, vs := range fields {
			if !httpguts.ValidHeaderFieldName(k) || i == 1 && !httpguts.ValidTrailerHeader(k) {
				return fmt.Errorf("请求头、响应头或尾部字段不合法")
			}
			for _, v := range vs {
				// Each value of a repeated header sends the name again.
				total += len(k) + len(v) + 4
				if !httpguts.ValidHeaderFieldValue(v) || total > 64<<10 {
					return fmt.Errorf("请求头、响应头或尾部字段不合法")
				}
			}
		}
	}
	m.Size = int64(len(m.Body))
	return nil
}
func canonicalHeaders(h http.Header) http.Header {
	out := make(http.Header, len(h))
	for k, vs := range h {
		key := http.CanonicalHeaderKey(k)
		out[key] = append(out[key], vs...)
	}
	return out
}

func cleanHeaders(h http.Header) http.Header {
	out := canonicalHeaders(h)
	for _, line := range out.Values("Connection") {
		for _, name := range strings.Split(line, ",") {
			out.Del(strings.TrimSpace(name))
		}
	}
	for _, k := range []string{"Host", "Connection", "Transfer-Encoding", "Content-Length", "Keep-Alive", "Proxy-Authorization", "Proxy-Authenticate", "Proxy-Connection", "TE", "Trailer", "Upgrade", "Expect"} {
		out.Del(k)
	}
	return out
}
func requestHeaders(h http.Header) http.Header {
	out := cleanHeaders(h)
	// The one permitted TE value on HTTP/2 and HTTP/3. gRPC relies on it.
	if httpguts.HeaderValuesContainsToken(h.Values("Te"), "trailers") {
		out.Set("Te", "trailers")
	}
	if _, ok := out["User-Agent"]; !ok {
		out["User-Agent"] = nil
	}
	return out
}

func trailers(h http.Header) http.Header {
	if len(h) == 0 {
		return nil
	}
	t := h.Clone()
	for k, vs := range t {
		if len(vs) == 0 || !httpguts.ValidTrailerHeader(k) {
			delete(t, k)
		}
	}
	return t
}

func requestFrom(ctx context.Context, m *Message) (*http.Request, error) {
	r, err := http.NewRequestWithContext(ctx, m.Method, m.URL, bytes.NewReader(m.Body))
	if err != nil {
		return nil, err
	}
	r.Header = requestHeaders(m.Headers)
	r.Trailer = trailers(m.Trailers)
	if len(r.Trailer) != 0 {
		r.ContentLength = -1
	}
	return r, nil
}
func (e *Engine) transport(dest string, major int, secure bool) *http.Transport {
	return e.transportWithProxy(dest, major, secure, nil)
}

func (e *Engine) transportWithProxy(dest string, major int, secure bool, proxy *proxyUpstream) *http.Transport {
	return e.transportWithOptions(dest, major, secure, proxy, "")
}

func (e *Engine) transportWithOptions(dest string, major int, secure bool, proxy *proxyUpstream, noSNIIP string) *http.Transport {
	if proxy != nil && proxy.addr != "" && proxy.target == "" && !secure {
		return e.httpProxyTransport(proxy.addr)
	}
	protos := new(http.Protocols)
	protos.SetHTTP1(secure || major != 2)
	protos.SetHTTP2(secure && major == 2)
	protos.SetUnencryptedHTTP2(!secure && major == 2)
	tlsCfg := &tls.Config{MinVersion: tls.VersionTLS12, RootCAs: e.originRoots}
	if secure && noSNIIP != "" {
		// Mirror the client's no-SNI handshake: setting ServerName to the literal IP
		// prevents net/http from substituting the HTTP Host header as SNI while
		// crypto/tls omits the SNI extension on the wire per RFC 6066.
		// IP/no-SNI endpoints commonly use self-signed, private-CA, or Host-mismatched
		// certificates; the client still validates the replayed upstream chain.
		tlsCfg.ServerName = noSNIIP
		tlsCfg.InsecureSkipVerify = true
	}
	return &http.Transport{
		Protocols: protos, DisableCompression: true, DisableKeepAlives: major == 1,
		IdleConnTimeout: 90 * time.Second, TLSHandshakeTimeout: 15 * time.Second,
		ResponseHeaderTimeout: 60 * time.Second, MaxResponseHeaderBytes: 128 << 10,
		TLSClientConfig: tlsCfg,
		DialContext: func(ctx context.Context, network, address string) (net.Conn, error) {
			if dest != "" {
				address = dest
			}
			if proxy != nil && proxy.addr != "" {
				return dialViaHTTPProxy(ctx, proxy.addr, address, proxy.auth, 12*time.Second)
			}
			d := net.Dialer{Timeout: 12 * time.Second}
			return d.DialContext(ctx, network, address)
		},
	}
}

// For known short messages read before forwarding. Unknown-length and large
// messages are forwarded incrementally, retaining a bounded preview only.
type preview struct {
	stream *recordingStream
	tail   *bodyTail
	data   []byte
	n      int64
}

func (p *preview) Write(b []byte) (int, error) {
	p.n += int64(len(b))
	n := min(len(b), bodyLimit-len(p.data))
	p.data = append(p.data, b[:n]...)
	p.tail.add(b[n:])
	p.publish()
	return len(b), nil
}
func (p *preview) finish(m *Message, failed bool) *Message {
	out := *m
	out.Body, out.Size, out.Partial = p.data, p.n, failed || p.n > bodyLimit
	return &out
}

// A server may send its response while Transport is still writing the request.
// Snapshot under lock and keep unfinished uploads ineligible for replay.
type upload struct {
	reader   io.Reader
	in, out  *http.Request
	mu       sync.Mutex
	captured preview
	eof      bool
}

func (u *upload) Read(b []byte) (int, error) {
	n, err := u.reader.Read(b)
	u.mu.Lock()
	defer u.mu.Unlock()
	_, _ = u.captured.Write(b[:n])
	u.eof = err == io.EOF
	if err != nil || (u.out != nil && u.out.ContentLength >= 0 && u.captured.n == u.out.ContentLength) {
		u.captured.tail.flush()
	}
	if u.eof && u.in != nil && u.out.Trailer != nil {
		// Transport can have copied the request before the last body read.
		// Populate its existing, pre-announced map, including for HTTP/1.1.
		clear(u.out.Trailer)
		maps.Copy(u.out.Trailer, trailers(u.in.Trailer))
	}
	return n, err
}
func (u *upload) snapshot(m *Message, expected int64) *Message {
	u.mu.Lock()
	defer u.mu.Unlock()
	incomplete := expected < 0 && !u.eof || expected >= 0 && u.captured.n != expected
	result := u.captured.finish(m, incomplete)
	result.Body = bytes.Clone(result.Body)
	if u.eof && u.in != nil {
		result.Trailers = u.out.Trailer.Clone()
	}
	return result
}

func captureBody(m *Message, body io.Reader, length int64) (bool, error) {
	m.Size = length
	if length < 0 || length > bodyLimit {
		m.Partial = true
		return false, nil
	}
	b, err := io.ReadAll(io.LimitReader(body, bodyLimit+1))
	m.Body = b
	m.Partial = err != nil || int64(len(b)) != length
	if m.Partial {
		return false, io.ErrUnexpectedEOF
	}
	return true, nil
}
func (e *Engine) handler(f flow, dest string, secure bool, session string) http.HandlerFunc {
	noSNIIP := ""
	if secure && f.noSNI {
		noSNIIP = f.IP
	}
	return e.proxy(f, secure, session, e.transportWithOptions(dest, 1, secure, f.upstream, noSNIIP))
}

func (e *Engine) explicitProxyHandler(ctx context.Context, f flow, ca *axiomCapCA, session string) http.HandlerFunc {
	inner := e.proxy(f, false, session, e.httpProxyTransport(f.upstream.addr))
	return func(w http.ResponseWriter, in *http.Request) {
		if in.Method == http.MethodConnect {
			authority := in.Host
			if authority == "" && in.URL != nil {
				authority = in.URL.Host
			}
			host, ip, port, targetAddr, err := parseConnectAuthority(authority)
			if err != nil {
				http.Error(w, "Bad Request", http.StatusBadRequest)
				return
			}
			conn, rw, err := http.NewResponseController(w).Hijack()
			if err != nil {
				http.Error(w, "Tunnel hijack failed", http.StatusBadGateway)
				return
			}
			defer conn.Close()
			if _, err := rw.WriteString("HTTP/1.1 200 Connection Established\r\n\r\n"); err != nil {
				return
			}
			if err := rw.Flush(); err != nil {
				return
			}
			tunnel := flow{
				Connection: uid(),
				App:        f.App,
				Source:     f.Source,
				IP:         ip,
				Host:       host,
				Port:       port,
				upstream: &proxyUpstream{
					addr:   f.upstream.addr,
					target: targetAddr,
					auth:   strings.TrimSpace(in.Header.Get("Proxy-Authorization")),
				},
			}
			e.tcpWithReader(ctx, tunnel, conn, rw.Reader, ca)
			return
		}
		inner(w, in)
	}
}

func (e *Engine) proxy(f flow, secure bool, session string, origin http.RoundTripper) http.HandlerFunc {
	return e.proxyWithPreconnect(f, secure, session, origin, nil)
}

func (e *Engine) proxyWithPreconnect(f flow, secure bool, session string, origin http.RoundTripper, pre *upstreamPreconnect) http.HandlerFunc {
	return func(w http.ResponseWriter, in *http.Request) {
		c, s, _ := e.config()
		if s != session || c.Mode != "debug" {
			http.Error(w, "Session ended", 503)
			return
		}
		// Decide once per request, including on multiplexed connections. Pausing
		// must not interrupt in-flight work or bypass blocks, rewrites or mocks.
		capture := !c.capturePaused
		meta := f
		explicitHTTPProxy := !secure && f.upstream != nil && f.upstream.addr != "" && f.upstream.target == ""
		authority := in.Host
		if explicitHTTPProxy && in.URL != nil && in.URL.Host != "" {
			authority = in.URL.Host
		}
		scheme := "http"
		if explicitHTTPProxy {
			if in.URL != nil && strings.EqualFold(in.URL.Scheme, "https") {
				scheme = "https"
			}
			defaultPort := 80
			if scheme == "https" {
				defaultPort = 443
			}
			meta.Host, meta.IP, meta.Port = parseAuthorityHostPort(authority, defaultPort)
		} else {
			meta.Host = hostname(in.Host)
		}
		if secure {
			if !f.noSNI && meta.Host != f.Host {
				http.Error(w, "Host does not match TLS server name", 421)
				return
			}
			if authority == "" {
				authority = f.addr()
				meta.Host = hostname(authority)
			}
			if ip := net.ParseIP(authority); ip != nil && strings.Contains(authority, ":") {
				authority = "[" + authority + "]"
			}
			scheme = "https"
		}
		meta.Protocol = httpVersion(secure, in.ProtoMajor, in.ProtoMinor)
		meta.Application = httpApplication(in.Header)
		x := e.record(meta, s)
		if id, ok := in.Body.(interface{ StreamID() quic.StreamID }); ok {
			x.StreamID = strconv.FormatInt(int64(id.StreamID()), 10)
		}
		start := time.Now()
		var waited time.Duration
		recorded := false
		record := func() {
			if !capture {
				return
			}
			x.Duration = (time.Since(start) - waited).Milliseconds()
			x.WaitMs = waited.Milliseconds()
			if recorded {
				e.updateCapture(x)
			} else {
				e.put(x)
				recorded = true
			}
		}
		fail := func(state string, code int, reason string) {
			x.State, x.Note = state, reason
			if in.Context().Err() == nil {
				x.DeliveredCode = code
				body := "AxiomCap: " + state + "\n"
				x.Delivered = &Message{
					Code: code,
					Headers: http.Header{
						"Content-Type":           {"text/plain; charset=utf-8"},
						"X-Content-Type-Options": {"nosniff"},
					},
					Body: []byte(body),
					Size: int64(len(body)),
				}
			}
			record()
			http.Error(w, "AxiomCap: "+state, code)
		}
		cancelRequest := func(reason string) {
			x.State, x.Note = "请求已取消", reason
			record()
			// If only the transport was canceled, returning normally would
			// manufacture a successful empty response on the still-live stream.
			if in.Context().Err() == nil {
				panic(http.ErrAbortHandler)
			}
		}
		rule := c.match(meta, in, 0, "block", "allow")
		x.Method, x.Path = in.Method, in.URL.RequestURI()
		x.Request = &Message{Method: in.Method, URL: scheme + "://" + authority + x.Path, Headers: in.Header.Clone(), Size: in.ContentLength, Partial: in.ContentLength != 0}
		x.hit(rule)
		if rule != nil && rule.Action == "block" {
			fail("已阻断", 403, "请求未发送")
			return
		}
		if in.Method == http.MethodConnect {
			fail("不支持的隧道", 501, "无法将 CONNECT 作为普通请求转发")
			return
		}
		var provider *pluginBinding
		var seq uint64
		if c.plugins != nil {
			provider, seq, x.Simulation = c.plugins.requestHooks(meta, in, s)
		}
		if sim := x.Simulation; sim != nil {
			if sim.DelayMs > 0 {
				x.State = "模拟延迟"
				record()
				request := *x.Request
				x.Request = &request // the published pre-delay snapshot must remain immutable
			}
			if err := waitNetwork(in.Context(), time.Duration(sim.DelayMs)*time.Millisecond); err != nil || sim.Disconnect {
				x.State, x.Note = "模拟中断", "弱网模拟，未发送到上游"
				if err != nil && !sim.Disconnect {
					x.State = "模拟期间取消"
				}
				record()
				panic(http.ErrAbortHandler)
			}
		}
		// An authorized local provider owns the whole exchange. Even a busy
		// VM, malformed output or cancellation cannot fall through to the
		// origin, a breakpoint or another rewrite.
		if provider != nil {
			var err error
			x.Delivered, err = provider.respond(in, &x, seq)
			if err != nil {
				fail("本地应答失败", 502, "未发送到上游 · "+err.Error())
				return
			}
			out := x.Delivered
			x.DeliveredCode, x.State, x.Note = out.Code, "本地应答", "由扩展直接交付，未发送到上游"
			for k, v := range out.Headers {
				w.Header()[k] = v
			}
			if out.Code != 204 && out.Code != 304 {
				w.Header().Set("Content-Length", strconv.FormatInt(out.Size, 10))
			}
			w.WriteHeader(out.Code)
			if len(out.Body) > 0 {
				x.Size, err = copyResponse(w, x.Simulation.download(in.Context(), bytes.NewReader(out.Body)), false, nil)
			}
			if err != nil {
				x.State = "本地交付中断"
			}
			record()
			if err != nil {
				panic(http.ErrAbortHandler)
			}
			return
		}
		up := in.Clone(in.Context())
		up.RequestURI = ""
		up.URL.Scheme, up.URL.Host = scheme, authority
		up.Host = authority
		up.Header = requestHeaders(in.Header)
		if explicitHTTPProxy {
			if auth := strings.TrimSpace(in.Header.Get("Proxy-Authorization")); auth != "" {
				up.Header.Set("Proxy-Authorization", auth)
			}
		}
		up.Close = false
		upgrade := in.ProtoMajor == 1 && in.Header.Get("Upgrade") != "" && httpguts.HeaderValuesContainsToken(in.Header.Values("Connection"), "upgrade")
		if upgrade {
			up.Header.Set("Connection", "Upgrade")
			up.Header.Set("Upgrade", in.Header.Get("Upgrade"))
			if strings.EqualFold(in.Header.Get("Upgrade"), "h2c") &&
				httpguts.HeaderValuesContainsToken(in.Header.Values("Connection"), "HTTP2-Settings") {
				up.Header.Set("Connection", "Upgrade, HTTP2-Settings")
				up.Header.Set("HTTP2-Settings", in.Header.Get("HTTP2-Settings"))
			}
		}
		rt := origin
		var requestPreview *upload
		check := func(stage string, r *Rule) (decision, bool) {
			before := time.Now()
			pre.pauseIdle()
			d := e.pause(in.Context(), &x, stage, r)
			pre.resumeIdle()
			waited += time.Since(before)
			if d.Action != pass && d.Action != edit {
				reason := "请求未发送"
				if stage == "response" {
					reason = "服务端可能已执行，响应未交付"
				}
				fail(d.Action, 502, reason)
				return d, false
			}
			return d, true
		}
		reqRule := c.match(meta, in, 0, "request")
		if !capture {
			reqRule = nil
		}
		reqScript := c.matchScript(meta, in, 0, "request")
		var body io.Reader = in.Body
		if !upgrade && in.ContentLength < 0 && shouldProbeBody(in.ProtoMajor, reqRule, reqScript) {
			body, up.ContentLength = probeBody(body)
		}
		complete, err := captureBody(x.Request, body, up.ContentLength)
		if err != nil {
			if errors.Is(in.Context().Err(), context.Canceled) {
				cancelRequest("读取请求时已取消，未发往上游")
				return
			}
			fail("请求不完整", 400, err.Error())
			return
		}
		x.CanReplay = complete && !upgrade && strings.HasPrefix(x.Path, "/")
		if complete {
			x.Request.Trailers = trailers(in.Trailer)
			up.Trailer = x.Request.Trailers.Clone()
			if up.ContentLength > 0 || len(up.Trailer) > 0 {
				up.Body = io.NopCloser(bytes.NewReader(x.Request.Body))
			} else {
				up.Body = nil
			}
		} else {
			if in.ProtoMajor >= 2 && up.Trailer == nil {
				up.Trailer = make(http.Header)
			}
			requestPreview = &upload{reader: body, in: in, out: up}
			if capture {
				requestPreview.captured.tail = e.bodyTail(s, x.ID, "req")
				defer e.trackStream(s, x.ID, "req", &requestPreview.captured)()
			}
			up.Body = io.NopCloser(requestPreview)
			if reqRule != nil {
				x.Note = "流式或超过 64 KiB，跳过请求断点"
			}
		}
		if reqScript != nil {
			skip := ""
			switch {
			case !x.CanReplay:
				skip = "流式、大正文或协议升级，已跳过"
			case reqRule != nil:
				skip = "手动断点优先，已跳过"
			}
			x.Sent = x.applyScript(in.Context(), reqScript, skip)
			if x.Sent != nil {
				x.RequestAction = edit
			}
		}
		if reqRule != nil && x.CanReplay {
			d, ok := check("request", reqRule)
			if !ok {
				return
			}
			if d.Edit != nil {
				x.Sent = withTrailers(d.Edit, x.Request)
			}
		}
		if x.Sent != nil {
			up, err = requestFrom(in.Context(), x.Sent)
			if err != nil {
				fail("请求无效", 400, err.Error())
				return
			}
			if up.URL.Host != authority || up.URL.Scheme != scheme {
				// An edited target must not inherit the original pinned address.
				var closeTransport func()
				proxyCtx := f.upstream
				if explicitHTTPProxy && proxyCtx != nil {
					if auth := strings.TrimSpace(in.Header.Get("Proxy-Authorization")); auth != "" {
						proxyCtx = &proxyUpstream{addr: proxyCtx.addr, auth: auth}
					}
				}
				rt, closeTransport = e.independentTransportWithProxy(meta.Protocol, meta.Transport, up.URL, proxyCtx)
				defer closeTransport()
			}
			if explicitHTTPProxy && up.URL.Scheme == "http" {
				if auth := strings.TrimSpace(in.Header.Get("Proxy-Authorization")); auth != "" {
					up.Header.Set("Proxy-Authorization", auth)
				}
			}
		}
		x.State = "等待上游"
		record()
		if err := in.Context().Err(); err != nil {
			if errors.Is(err, context.Canceled) {
				cancelRequest("请求已取消，未发往上游")
			} else {
				fail("发送失败", 504, "请求超时，未发往上游")
			}
			return
		}
		x.PreparationMs = (time.Since(start) - waited).Milliseconds()
		upstreamStart := time.Now()
		x.Simulation.upload(up)
		resp, err := rt.RoundTrip(up)
		x.UpstreamMs = time.Since(upstreamStart).Milliseconds()
		finishUpload := func() {
			if requestPreview != nil {
				x.Request = requestPreview.snapshot(x.Request, up.ContentLength)
				x.CanReplay = !x.Request.Partial && !upgrade && strings.HasPrefix(x.Path, "/")
			}
		}
		finishUpload()
		if err != nil {
			if errors.Is(err, context.Canceled) || errors.Is(in.Context().Err(), context.Canceled) {
				cancelRequest("等待上游响应时请求已取消，服务端可能已收到请求")
				return
			}
			fail("发送失败", 502, err.Error())
			return
		}
		defer resp.Body.Close()
		x.UpstreamProtocol = httpVersion(up.URL.Scheme == "https", resp.ProtoMajor, resp.ProtoMinor)
		if x.Application == "" {
			x.Application = httpApplication(resp.Header)
		}
		if resp.StatusCode == 101 {
			if !upgrade || !strings.EqualFold(in.Header.Get("Upgrade"), resp.Header.Get("Upgrade")) {
				fail("升级失败", 502, "上游升级协议与请求不符")
				return
			}
			x.CanReplay = false
			x.State = "协议升级"
			x.Code = 101
			x.Response = &Message{Code: 101, Headers: resp.Header.Clone()}
			if x.Application != "WebSocket" {
				x.Note = "协议升级后透传"
			}
			record()
			e.tunnelUpgrade(w, resp, x, capture)
			return
		}
		h, code := resp.Header, resp.StatusCode
		var src io.Reader = resp.Body
		var responsePreview *preview
		var progress func()
		length := resp.ContentLength
		if up.Method == "HEAD" || code == 304 || code == 204 {
			length = 0
		}
		announced := resp.Trailer.Clone()
		respRule, respScript := e.responseHooks(s, meta, in, code)
		if !capture {
			respRule = nil
		}
		if !upgrade && length < 0 && shouldProbeBody(in.ProtoMajor, respRule, respScript) && !isEventStream(h) {
			src, length = probeBody(src)
		}
		stream := length < 0 || (isEventStream(h) && length != 0)
		if capture || respScript != nil {
			x.Code = code
			x.Response = &Message{Code: code, Headers: h.Clone()}
			var complete bool
			var err error
			if stream {
				x.Response.Size = length
				x.Response.Partial = true
			} else {
				complete, err = captureBody(x.Response, src, length)
			}
			if err != nil {
				fail("响应不完整", 502, err.Error())
				return
			}
			if complete {
				x.Response.Trailers = trailers(resp.Trailer)
				x.describeResponse()
			}
			if respScript != nil {
				skip := ""
				switch {
				case !complete || upgrade || isEventStream(h):
					skip = "流式、大正文或协议升级，已跳过"
				case respRule != nil:
					skip = "手动断点优先，已跳过"
				case up.URL.Host != authority || up.URL.Scheme != scheme:
					skip = "请求目标已改变，已跳过"
				}
				x.Delivered = x.applyScript(in.Context(), respScript, skip)
				if x.Delivered != nil {
					x.ResponseAction = edit
					x.DeliveredCode = x.Delivered.Code
				}
			}
			if complete {
				if respRule != nil {
					d, ok := check("response", respRule)
					if !ok {
						return
					}
					if d.Edit != nil {
						x.Delivered = withTrailers(d.Edit, x.Response)
						x.DeliveredCode = x.Delivered.Code
					}
				}
				out := x.Response
				if x.Delivered != nil {
					out = x.Delivered
				}
				h, code, length = out.Headers, out.Code, out.Size
				src = bytes.NewReader(out.Body)
			} else if capture {
				responsePreview = &preview{tail: e.bodyTail(s, x.ID, "res")}
				defer e.trackStream(s, x.ID, "res", responsePreview)()
				src = io.TeeReader(src, responsePreview)
				if respRule != nil {
					x.Note = "流式或超过 64 KiB，跳过响应断点"
				}
				x.State = "传输中"
				record()
				if stream {
					// Long-running SSE and RPC streams may never reach EOF. Publish
					// immutable snapshots, throttled while the preview still grows.
					var last time.Time
					progress = func() {
						if x.Size >= bodyLimit || time.Since(last) < 250*time.Millisecond {
							return
						}
						last = time.Now()
						finishUpload()
						x.Response = responsePreview.finish(x.Response, true)
						x.Response.Body = bytes.Clone(x.Response.Body)
						x.Size = responsePreview.n
						record()
					}
				}
			}
		}
		for k, v := range cleanHeaders(h) {
			w.Header()[k] = v
		}
		for k := range announced {
			if httpguts.ValidTrailerHeader(k) {
				w.Header().Add("Trailer", k)
			}
		}
		if length >= 0 && code != 204 && code != 304 && (in.ProtoMajor >= 2 || len(announced) == 0) {
			w.Header().Set("Content-Length", strconv.FormatInt(length, 10))
		}
		if in.Method == "HEAD" && h.Get("Content-Length") != "" {
			w.Header().Set("Content-Length", h.Get("Content-Length"))
		}
		w.WriteHeader(code)
		n, err := copyResponse(w, x.Simulation.download(in.Context(), src), stream || x.Simulation != nil && x.Simulation.DownKiB > 0, progress)
		finishUpload()
		var tail http.Header
		if err == nil {
			tail = trailers(resp.Trailer)
			for k, v := range tail {
				// HTTP/2 and HTTP/3 can send previously unannounced trailers.
				if _, ok := announced[k]; !ok {
					k = http.TrailerPrefix + k
				}
				w.Header()[k] = v
			}
		}
		if responsePreview != nil {
			responsePreview.tail.flush()
			x.Response = responsePreview.finish(x.Response, err != nil)
			x.Response.Trailers = tail
			x.describeResponse()
		}
		x.Size = n
		x.State = "已完成"
		if err != nil {
			x.State = "交付中断"
			x.Note = err.Error()
		} else if x.Sent != nil || x.Delivered != nil {
			x.State = "已修改"
		}
		record()
		if err != nil {
			panic(http.ErrAbortHandler)
		}
	}
}

func withTrailers(edited, original *Message) *Message {
	m := *edited
	m.Trailers = original.Trailers
	return &m
}

func (x *Exchange) describeResponse() {
	if x.Response == nil {
		return
	}
	if x.Application == "" {
		x.Application = httpApplication(x.Response.Headers)
	}
	x.describeDNS()
	if x.Application == "gRPC" || x.Application == "gRPC-Web" {
		x.GRPCStatus = grpcStatus(x.Response.Trailers.Get("Grpc-Status"))
		if x.GRPCStatus == "" {
			x.GRPCStatus = grpcStatus(x.Response.Headers.Get("Grpc-Status"))
		}
		if x.GRPCStatus == "" && x.Application == "gRPC-Web" {
			x.GRPCStatus = webStatus(x.Response)
		}
	}
}
func isEventStream(h http.Header) bool {
	mediaType, _, err := mime.ParseMediaType(h.Get("Content-Type"))
	return err == nil && strings.EqualFold(mediaType, "text/event-stream")
}
func copyResponse(w http.ResponseWriter, src io.Reader, flush bool, progress func()) (int64, error) {
	if !flush {
		return io.Copy(w, src)
	}
	rc := http.NewResponseController(w)
	if err := rc.Flush(); err != nil {
		return 0, err
	}
	buf := make([]byte, 32<<10)
	var total int64
	for {
		nr, rerr := src.Read(buf)
		if nr > 0 {
			nw, werr := w.Write(buf[:nr])
			total += int64(nw)
			if werr != nil {
				return total, werr
			}
			if nw != nr {
				return total, io.ErrShortWrite
			}
			if err := rc.Flush(); err != nil {
				return total, err
			}
			if progress != nil {
				progress()
			}
		}
		if rerr != nil {
			if rerr == io.EOF {
				return total, nil
			}
			return total, rerr
		}
	}
}

func (e *Engine) replayChild(parent Exchange, m *Message) Exchange {
	u, _ := url.Parse(m.URL)
	x := e.record(flow{App: "AxiomCap", Source: "独立重放", Host: u.Hostname(), Protocol: strings.ToUpper(u.Scheme), Application: httpApplication(m.Headers)}, parent.Session)
	if parent.ID == "" || parent.Source == repeaterSource {
		x.Source = repeaterSource
	}
	x.RepeaterTemporary = parent.RepeaterTemporary
	x.Parent, x.Request, x.Path, x.Method, x.CanReplay = parent.ID, m, u.RequestURI(), m.Method, true
	x.State = "发送中"
	return x
}

// A response size is unknown when the user approves a replay. Never use
// that response to evict additional rows or resurrect an evicted child.
// Keep the normal history write even when the child no longer fits in RAM.
func (e *Engine) completeReplayLocked(x Exchange) {
	old, exists := e.rows[x.ID]
	if !exists || e.used-old.weight()+x.weight() > byteLimit {
		if exists {
			x.Highlight, x.Comment = old.Highlight, old.Comment
			e.evictLocked(slices.Index(e.order, x.ID))
			e.rev++
		}
		x.describeRecord()
		if recorder := e.recordings[x.Session]; recorder != nil && recorder.stopped.Load() {
			e.queueChangeLocked(x)
		} else {
			e.writeRecordLocked(x)
		}
		return
	}
	e.publishLocked(x)
}

// The caller has re-read and validated the exact source under Engine.mu.
// Reserve the child before returning. Its completion can outlive the HTTP
// request, the UI, the working-set row and even the requesting grant.
func (e *Engine) startReplayLocked(parent, x Exchange) mutationOutcome {
	if e.replays == nil {
		e.replays = make(map[string]int)
	}
	e.replays[parent.Session]++
	done := make(chan error, 1)
	m := x.Request
	e.putLocked(x)
	id := x.ID
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	go func() {
		start := time.Now()
		defer cancel()
		ctx := httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{GotConn: func(info httptrace.GotConnInfo) {
			switch peer := info.Conn.RemoteAddr().(type) {
			case *net.TCPAddr:
				x.Transport = "TCP"
				x.IP = peer.IP.String()
				x.Port = peer.Port
				x.Connection = uid()
			case *net.UDPAddr:
				x.Transport = "QUIC " + replayQUICVersion(parent.Transport).String()
				x.IP = peer.IP.String()
				x.Port = peer.Port
				x.Connection = uid()
			}
		}})
		req, err := requestFrom(ctx, m)
		var resp *http.Response
		if err == nil && strings.EqualFold(req.URL.Host, repeaterDemo) {
			resp = demoResponse(m, req.URL)
		} else if err == nil {
			proto := parent.Protocol
			if parent.Host != "" && !strings.EqualFold(parent.Host, req.URL.Hostname()) {
				proto = ""
			}
			tr, closeTransport := e.independentTransport(proto, parent.Transport, req.URL)
			defer closeTransport()
			resp, err = tr.RoundTrip(req)
		}
		if err == nil {
			defer resp.Body.Close()
			x.Protocol = httpVersion(req.URL.Scheme == "https", resp.ProtoMajor, resp.ProtoMinor)
			if resp.TLS != nil {
				x.ALPN = resp.TLS.NegotiatedProtocol
			}
			x.Code = resp.StatusCode
			var p preview
			_, err = io.Copy(&p, resp.Body)
			x.Response = p.finish(&Message{Code: x.Code, Headers: resp.Header.Clone(), Trailers: trailers(resp.Trailer)}, err != nil)
			x.describeResponse()
			x.Partial = x.Response.Partial
			x.Size = p.n
		}
		x.State = "已完成"
		if err != nil {
			x.State = "重放失败"
			x.Note = err.Error()
			if ctx.Err() == context.Canceled {
				x.Note = "已停止等待响应"
			}
		}
		x.Duration = time.Since(start).Milliseconds()
		e.mu.Lock()
		e.completeReplayLocked(x)
		e.replays[x.Session]--
		if e.replays[x.Session] == 0 {
			delete(e.replays, x.Session)
		}
		e.mu.Unlock()
		done <- err
	}()
	return mutationOutcome{Record: id, replay: done, cancelReplay: cancel}
}

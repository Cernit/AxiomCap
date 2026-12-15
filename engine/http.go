package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"mime"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"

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
	for k, vs := range m.Headers {
		for _, v := range vs {
			total += len(k) + len(v)
			if !httpguts.ValidHeaderFieldName(k) || !httpguts.ValidHeaderFieldValue(v) || total > 64<<10 {
				return fmt.Errorf("请求头或响应头不合法")
			}
		}
	}
	m.Size = int64(len(m.Body))
	return nil
}
func cleanHeaders(h http.Header) http.Header {
	out := h.Clone()
	if out == nil {
		out = make(http.Header)
	}
	for _, name := range strings.Split(out.Get("Connection"), ",") {
		out.Del(strings.TrimSpace(name))
	}
	for _, k := range []string{"Host", "Connection", "Transfer-Encoding", "Content-Length", "Keep-Alive", "Proxy-Authorization", "Proxy-Authenticate", "Proxy-Connection", "TE", "Trailer", "Upgrade", "Expect"} {
		out.Del(k)
	}
	return out
}
func requestFrom(ctx context.Context, m *Message) (*http.Request, error) {
	r, err := http.NewRequestWithContext(ctx, m.Method, m.URL, bytes.NewReader(m.Body))
	if err != nil {
		return nil, err
	}
	r.Header = cleanHeaders(m.Headers)
	if _, ok := r.Header["User-Agent"]; !ok {
		r.Header["User-Agent"] = nil
	}
	return r, nil
}
func transport(dest string) *http.Transport {
	return &http.Transport{
		DisableCompression: true, DisableKeepAlives: true, TLSHandshakeTimeout: 15 * time.Second,
		ResponseHeaderTimeout: 60 * time.Second, MaxResponseHeaderBytes: 128 << 10,
		TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS12},
		DialContext: func(ctx context.Context, network, address string) (net.Conn, error) {
			if dest != "" {
				address = dest
			}
			d := net.Dialer{Timeout: 12 * time.Second}
			return d.DialContext(ctx, network, address)
		},
	}
}

// For known short messages read before forwarding. Unknown-length and large
// messages are forwarded incrementally, retaining a bounded preview only.
type preview struct {
	data []byte
	n    int64
}

func (p *preview) Write(b []byte) (int, error) {
	p.n += int64(len(b))
	p.data = append(p.data, b[:min(len(b), bodyLimit-len(p.data))]...)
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
	return n, err
}
func (u *upload) snapshot(m *Message, expected int64) *Message {
	u.mu.Lock()
	defer u.mu.Unlock()
	incomplete := expected < 0 && !u.eof || expected >= 0 && u.captured.n != expected
	result := u.captured.finish(m, incomplete)
	result.Body = bytes.Clone(result.Body)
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
	return func(w http.ResponseWriter, in *http.Request) {
		c, s, _ := e.config()
		if s != session || c.Mode == "off" {
			http.Error(w, "Session ended", 503)
			return
		}
		active := c.Mode == "debug"
		meta := f
		meta.Host = hostname(in.Host)
		scheme := "http"
		if secure {
			if meta.Host != f.Host {
				http.Error(w, "Host does not match the configured test domain", 421)
				return
			}
			scheme = "https"
		}
		meta.Protocol = strings.ToUpper(scheme) + "/1.1"
		x := e.record(meta, s)
		start := time.Now()
		var waited time.Duration
		record := func() {
			x.Duration = (time.Since(start) - waited).Milliseconds()
			x.WaitMs = waited.Milliseconds()
			if active {
				e.put(x)
			}
		}
		fail := func(state string, code int, reason string) {
			x.State, x.Note = state, reason
			if in.Context().Err() == nil {
				x.DeliveredCode = code
				body := "AxiomCap: " + state + "\n"
				if active {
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
			}
			if active {
				record()
			} else if len(x.Hits) > 0 {
				x.Duration = (time.Since(start) - waited).Milliseconds()
				x.WaitMs = waited.Milliseconds()
				e.put(x)
			}
			http.Error(w, "AxiomCap: "+state, code)
		}
		rule := c.match(meta, in, 0, "block", "allow")
		if active {
			x.Method, x.Path = in.Method, in.URL.RequestURI()
			x.Request = &Message{Method: in.Method, URL: scheme + "://" + in.Host + x.Path, Headers: in.Header.Clone(), Size: in.ContentLength, Partial: in.ContentLength != 0}
		}
		x.hit(rule)
		if rule != nil && rule.Action == "block" {
			fail("已阻断", 403, "请求未发送")
			return
		}
		if !active && rule != nil {
			e.put(x)
		}
		up := in.Clone(in.Context())
		up.RequestURI = ""
		up.URL.Scheme, up.URL.Host = scheme, in.Host
		up.Header = cleanHeaders(in.Header)
		if in.Header.Get("Upgrade") != "" {
			up.Header.Set("Connection", "Upgrade")
			up.Header.Set("Upgrade", in.Header.Get("Upgrade"))
		}
		address := dest
		var requestPreview *upload
		check := func(stage string, r *Rule) (decision, bool) {
			before := time.Now()
			d := e.pause(in.Context(), &x, stage, r)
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
		if active {
			complete, err := captureBody(x.Request, in.Body, in.ContentLength)
			if err != nil {
				fail("请求不完整", 400, err.Error())
				return
			}
			x.CanReplay = complete && in.Header.Get("Upgrade") == ""
			if complete {
				if in.ContentLength > 0 {
					up.Body = io.NopCloser(bytes.NewReader(x.Request.Body))
				} else {
					up.Body = nil
				}
			} else {
				requestPreview = &upload{reader: in.Body}
				up.Body = io.NopCloser(requestPreview)
				x.Note = "流式或超过 64 KiB，跳过请求断点"
			}
			if r := c.match(meta, in, 0, "request"); r != nil && x.CanReplay {
				d, ok := check("request", r)
				if !ok {
					return
				}
				if d.Edit != nil {
					x.Sent = d.Edit
					up, err = requestFrom(in.Context(), x.Sent)
					if err != nil {
						fail("请求无效", 400, err.Error())
						return
					}
					if up.URL.Host != in.Host || up.URL.Scheme != scheme {
						address = ""
					}
				}
			}
			x.State = "等待上游"
			record()
		}
		if in.Context().Err() != nil {
			fail("连接已取消", 502, "请求未发送")
			return
		}
		x.PreparationMs = (time.Since(start) - waited).Milliseconds()
		upstreamStart := time.Now()
		resp, err := transport(address).RoundTrip(up)
		x.UpstreamMs = time.Since(upstreamStart).Milliseconds()
		if err != nil {
			fail("发送失败", 502, err.Error())
			return
		}
		defer resp.Body.Close()
		if requestPreview != nil {
			x.Request = requestPreview.snapshot(x.Request, up.ContentLength)
			x.CanReplay = !x.Request.Partial
		}
		if resp.StatusCode == 101 {
			x.State = "协议升级"
			x.Code = 101
			x.Note = "长连接仅透传，未采集消息"
			record()
			tunnelUpgrade(w, resp)
			return
		}
		h, code := resp.Header, resp.StatusCode
		var src io.Reader = resp.Body
		var responsePreview *preview
		length := resp.ContentLength
		if up.Method == "HEAD" || code == 304 {
			length = 0
		}
		stream := length < 0 || (isEventStream(h) && length != 0)
		if active {
			x.Code = code
			x.Response = &Message{Code: code, Headers: h.Clone()}
			var complete bool
			var err error
			if stream {
				x.Response.Size = length
				x.Response.Partial = true
			} else {
				complete, err = captureBody(x.Response, resp.Body, length)
			}
			if err != nil {
				fail("响应不完整", 502, err.Error())
				return
			}
			if complete {
				out := x.Response
				if r := e.responseRule(s, meta, in, code); r != nil {
					d, ok := check("response", r)
					if !ok {
						return
					}
					if d.Edit != nil {
						out = d.Edit
						x.Delivered = out
						x.DeliveredCode = out.Code
					}
				}
				h, code, length = out.Headers, out.Code, out.Size
				src = bytes.NewReader(out.Body)
			} else {
				responsePreview = &preview{}
				src = io.TeeReader(src, responsePreview)
				x.Note = "流式或超过 64 KiB，跳过响应断点"
				x.State = "传输中"
				record()
			}
		}
		for k, v := range cleanHeaders(h) {
			w.Header()[k] = v
		}
		if length >= 0 && code != 204 && code != 304 {
			w.Header().Set("Content-Length", strconv.FormatInt(length, 10))
		}
		if in.Method == "HEAD" && h.Get("Content-Length") != "" {
			w.Header().Set("Content-Length", h.Get("Content-Length"))
		}
		w.WriteHeader(code)
		n, err := copyResponse(w, src, stream)
		if responsePreview != nil {
			x.Response = responsePreview.finish(x.Response, err != nil)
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
func isEventStream(h http.Header) bool {
	mediaType, _, err := mime.ParseMediaType(h.Get("Content-Type"))
	return err == nil && strings.EqualFold(mediaType, "text/event-stream")
}
func copyResponse(w http.ResponseWriter, src io.Reader, flush bool) (int64, error) {
	if !flush {
		return io.Copy(w, src)
	}
	rc := http.NewResponseController(w)
	_ = rc.Flush()
	buf := make([]byte, 32<<10)
	var total int64
	for {
		nr, rerr := src.Read(buf)
		if nr > 0 {
			nw, werr := w.Write(buf[:nr])
			total += int64(nw)
			_ = rc.Flush()
			if werr != nil {
				return total, werr
			}
			if nw != nr {
				return total, io.ErrShortWrite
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
func tunnelUpgrade(w http.ResponseWriter, resp *http.Response) {
	up, ok := resp.Body.(io.ReadWriteCloser)
	if !ok {
		return
	}
	conn, rw, err := w.(http.Hijacker).Hijack()
	if err != nil {
		return
	}
	defer conn.Close()
	_, _ = rw.WriteString("HTTP/1.1 101 Switching Protocols\r\n")
	_ = resp.Header.Write(rw)
	_, _ = rw.WriteString("\r\n")
	_ = rw.Flush()
	go func() { _, _ = io.Copy(up, rw); _ = up.Close() }()
	_, _ = io.Copy(conn, up)
}
func (e *Engine) replay(parent Exchange, m *Message) (string, error) {
	if !parent.CanReplay || parent.Request == nil || parent.Request.Partial {
		return "", fmt.Errorf("原始请求不完整")
	}
	if err := validate(m, true); err != nil {
		return "", err
	}
	u, _ := url.Parse(m.URL)
	x := e.record(flow{App: "AxiomCap", Source: "独立重放", Host: u.Hostname(), Protocol: strings.ToUpper(u.Scheme) + "/1.1"}, parent.Session)
	x.Parent, x.Request, x.Path, x.Method, x.CanReplay = parent.ID, m, u.RequestURI(), m.Method, true
	x.State = "发送中"
	e.put(x)
	id := x.ID
	go func() {
		start := time.Now()
		ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
		defer cancel()
		ctx = httptrace.WithClientTrace(ctx, &httptrace.ClientTrace{GotConn: func(info httptrace.GotConnInfo) {
			if peer, ok := info.Conn.RemoteAddr().(*net.TCPAddr); ok {
				x.IP = peer.IP.String()
				x.Port = peer.Port
				x.Connection = uid()
			}
		}})
		req, err := requestFrom(ctx, m)
		var resp *http.Response
		if err == nil {
			address := ""
			if (parent.Source == "本机实验" || parent.Host == "lab.axiom.test") && u.Host == "lab.axiom.test" && u.Scheme == "http" {
				address = e.labAddress
			}
			resp, err = transport(address).RoundTrip(req)
		}
		if err == nil {
			defer resp.Body.Close()
			x.Code = resp.StatusCode
			var p preview
			_, err = io.Copy(&p, resp.Body)
			x.Response = p.finish(&Message{Code: x.Code, Headers: resp.Header.Clone()}, err != nil)
			x.Partial = x.Response.Partial
			x.Size = p.n
		}
		x.State = "已完成"
		if err != nil {
			x.State = "重放失败"
			x.Note = err.Error()
		}
		x.Duration = time.Since(start).Milliseconds()
		e.put(x)
	}()
	return id, nil
}

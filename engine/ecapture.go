package main

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/gorilla/websocket"
)

// This backend observes completed messages. It never opens a tunnel, installs
// routing rules, signs a certificate or takes ownership of the collector.
func (e *Engine) startObserver(c Config) (any, error) {
	if c.Mode != "debug" {
		return nil, errors.New("只读旁路不支持日常防护")
	}
	if c.HTTPS || len(c.Rules) != 0 || len(c.Scripts) != 0 {
		return nil, errors.New("旁路观察不能使用代理证书、拦截规则或脚本")
	}
	if c.AutoObserver != (c.ObserverToken != "") || c.UIDFiltered && (!c.AutoObserver || c.Target == "") {
		return nil, errors.New("eCapture 自动启停配置无效")
	}
	ws, err := connectObserver(c.ObserverPort, c.ObserverToken)
	if err != nil {
		return nil, err
	}
	ctx := e.switchMode(c)
	_, session, _ := e.config()
	o := observer{engine: e, session: session, target: c.Target, apps: c.Apps, uidFiltered: c.UIDFiltered}
	go o.listen(ctx, ws)
	return map[string]string{"Session": session}, nil
}

type streamKey struct{ connection, stream, protocol string }
type observer struct {
	engine          *Engine
	session, target string
	apps            *captureApps
	uidFiltered     bool
	// IDs only. Message bytes stay in the normal bounded exchange store.
	waiting []observedRequest
}

type observedRequest struct {
	key    streamKey
	id     string
	paused bool
	lost   int // earlier HTTP/1 requests evicted before their responses arrived
}

func (o *observer) first(key streamKey) int {
	return slices.IndexFunc(o.waiting, func(q observedRequest) bool { return q.key == key })
}

func (o *observer) enqueue(key streamKey) *observedRequest {
	o.waiting = append(o.waiting, observedRequest{key: key})
	if len(o.waiting) > rowLimit {
		// Evict just the oldest slot. Preserve FIFO alignment if the same
		// connection already has further requests awaiting a response.
		old := o.waiting[0]
		o.waiting = slices.Delete(o.waiting, 0, 1)
		if next := o.first(old.key); next >= 0 {
			o.waiting[next].lost += old.lost + 1
		}
	}
	return &o.waiting[len(o.waiting)-1]
}

func (o *observer) listen(ctx context.Context, ws *websocket.Conn) {
	stop := context.AfterFunc(ctx, func() { ws.Close() })
	defer stop()
	defer ws.Close()
	e := o.engine
	for ctx.Err() == nil {
		// The collector emits a heartbeat every 15s, even on an idle network.
		ws.SetReadDeadline(time.Now().Add(40 * time.Second))
		event, _, err := nextObservation(ws)
		if err != nil {
			e.mu.Lock()
			if e.current == ctx && ctx.Err() == nil {
				e.backendIssue = err.Error()
				e.cancel()
			}
			e.mu.Unlock()
			return
		}
		if event != nil && !o.observe(event) {
			e.mu.Lock()
			if e.current == ctx {
				e.skipped++
			}
			e.mu.Unlock()
		}
	}
}

var androidProcess = regexp.MustCompile(`^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$`)

func (m *observerText) app() string {
	name, _, _ := strings.Cut(m.process, ":")
	if androidProcess.MatchString(name) {
		return name
	}
	return ""
}

// v2.12's default TEXT source prepends one description line and appends
// either LF or LF LF. original_length, not TrimSpace, delimits binary bodies.
func (m *observerText) message() (key streamKey, at int64, authority string, data []byte) {
	line, rest, ok := bytes.Cut(m.payload, []byte{'\n'})
	if !ok || len(line) > 8192 || m.original <= 0 || m.original >= len(rest) || m.connection == "" {
		return
	}
	raw, tail := rest[:m.original], rest[m.original:]
	if raw[len(raw)-1] == '\n' && string(tail) != "\n" || raw[len(raw)-1] != '\n' && string(tail) != "\n\n" {
		return
	}
	stamp, desc, ok := strings.Cut(string(line), "] ")
	if !ok || !strings.HasPrefix(stamp, "[") {
		return
	}
	t, err := time.Parse(time.RFC3339Nano, stamp[1:])
	if err != nil || t.UnixMilli() <= 0 {
		return
	}
	proto, desc, _ := strings.Cut(desc, " ")
	dir, desc, _ := strings.Cut(desc, " ")
	if dir != m.direction || dir != "request" && dir != "response" {
		return
	}
	switch proto {
	case "http/1.0", "http/1.1":
		if m.stream != "" {
			return
		}
	case "http/2":
		id, err := strconv.ParseUint(m.stream, 10, 31)
		if err != nil || id == 0 {
			return
		}
	default:
		return
	}
	_, host, ok := strings.Cut(desc, " host=")
	if !ok {
		return
	}
	quoted, err := strconv.QuotedPrefix(host)
	if err != nil {
		return
	}
	after := host[len(quoted):]
	if strings.HasPrefix(after, ` domain_source=":authority" `) || strings.HasPrefix(after, ` domain_source="Host" `) {
		authority, _ = strconv.Unquote(quoted)
	}
	return streamKey{m.connection, m.stream, proto}, t.UnixMilli(), authority, raw
}

func (o *observer) resolveApp(m *observerText) string {
	app := m.app()
	// A truncated comm (including a :worker suffix) can itself look like
	// a different package. Skip ambiguous matches for excluded processes.
	if o.apps != nil && o.apps.Mode == "exclude" && len(m.process) == 15 && app != "" {
		for _, id := range o.apps.Packages {
			if strings.HasSuffix(id, app) || strings.HasPrefix(id, app) {
				return ""
			}
		}
	}
	if !o.uidFiltered {
		return app
	}
	// The managed probe was launched with the target's exclusive UID.
	// Android can omit pname/argv, report a thread comm (e.g. "OkHttp Dispatch"),
	// or truncate a long package name in comm to its last 15 characters.
	if app == "" {
		return o.target
	}
	if app != o.target && app != "dev.axiomcap" && len(m.process) == 15 && strings.HasSuffix(o.target, m.process) {
		return o.target
	}
	return app
}

func (o *observer) observe(m *observerText) bool {
	key, at, authority, data := m.message()
	if data == nil {
		return false
	}
	app := o.resolveApp(m)
	inScope := o.apps.allows(o.target, app)
	// Retain the request slot even if a request is filtered or malformed.
	// Its response must never move to the next HTTP/1 request in the queue.
	h2 := key.protocol == "http/2"
	e := o.engine
	if m.direction == "request" {
		if h2 && o.first(key) >= 0 {
			return false
		}
		slot := o.enqueue(key)
		if !inScope {
			return false
		}
		if c, _, _ := e.config(); c.capturePaused {
			slot.paused = true
			return true
		}
		r := decodedHTTP(bytes.NewReader(data))
		req, err := http.ReadRequest(r)
		if err != nil || req.Method == "CONNECT" || (req.ProtoMajor == 2) != h2 ||
			req.ProtoMajor < 1 || req.ProtoMajor > 2 || !strings.HasPrefix(req.RequestURI, "/") {
			return false
		}
		host := req.Host
		if host == "" && h2 {
			host = authority
		}
		if host == "" {
			return false
		}
		ip := ""
		if addr := net.ParseIP(m.dst); addr != nil {
			ip = addr.String()
		}
		x := e.record(flow{App: app, Source: "eBPF 旁路 · eCapture", Protocol: "HTTPS/" + strings.TrimPrefix(key.protocol, "http/"),
			Connection: key.connection, Transport: "TCP", Application: httpApplication(req.Header), Host: hostname(host), IP: ip, Port: m.port}, o.session)
		x.At, x.ReadOnly, x.Method, x.Path, x.StreamID = at, true, req.Method, req.RequestURI, key.stream
		x.State, x.Note = "已观察", "尚未观察到匹配的响应"
		tail := e.bodyTail(o.session, x.ID, "req")
		x.Request, _ = readSample(req.Body, &Message{Method: req.Method, URL: "https://" + host + x.Path, Headers: req.Header.Clone()}, tail)
		if _, err := r.Peek(1); err == nil {
			// A reconstructed HTTP/2 request need not have Content-Length.
			if h2 && req.Header.Get("Content-Length") == "" && len(req.TransferEncoding) == 0 {
				x.Request, _ = readSample(io.NopCloser(r), x.Request, tail)
			} else {
				x.Request.Partial = true
			}
		}
		x.Request.Trailers = trailers(req.Trailer)
		x.CanReplay = validate(x.Request, true) == nil && req.Header.Get("Upgrade") == ""
		if !x.CanReplay {
			x.Note = "请求不完整或不支持独立重放"
		}
		e.put(x)
		slot.id = x.ID
		return true
	}
	index := o.first(key)
	if index < 0 {
		return false
	}
	id := o.waiting[index].id
	// Informational responses do not consume a request.
	r := decodedHTTP(bytes.NewReader(data))
	x, found := e.lookup(id)
	resp, err := http.ReadResponse(r, &http.Request{Method: x.Method})
	if err == nil && resp.StatusCode < 200 && resp.StatusCode != 101 {
		return true
	}
	if o.waiting[index].lost > 0 {
		o.waiting[index].lost--
		return false
	}
	paused := o.waiting[index].paused
	o.waiting = slices.Delete(o.waiting, index, index+1)
	if paused {
		return true
	}
	if !inScope || !found || x.Session != o.session || at < x.At || err != nil ||
		(app != "" && x.App != "" && app != x.App) || (resp.ProtoMajor == 2) != h2 || resp.ProtoMajor < 1 || resp.ProtoMajor > 2 {
		return false
	}
	if x.App == "" && app != "" {
		x.App = app
	}
	x.Code = resp.StatusCode
	var incomplete bool
	x.Response, incomplete = readSample(resp.Body, &Message{Code: x.Code, Headers: resp.Header.Clone()}, e.bodyTail(o.session, x.ID, "res"))
	if _, err := r.Peek(1); err == nil {
		x.Response.Partial = true
		incomplete = true
	}
	x.Response.Trailers = trailers(resp.Trailer)
	x.describeResponse()
	x.Size, x.Duration, x.State = x.Response.Size, at-x.At, "已完成"
	if x.CanReplay {
		x.Note = ""
	}
	if incomplete {
		x.State = "响应不完整"
	}
	e.updateCapture(x)
	return true
}

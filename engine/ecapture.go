package main

import (
	"bufio"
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
	if c.HTTPS || len(c.Rules) != 0 {
		return nil, errors.New("旁路观察不能使用代理证书或拦截规则")
	}
	if c.Target == "dev.axiomcap" {
		return nil, errors.New("不能选择 AxiomCap 自身")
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
	o := observer{engine: e, session: session, target: c.Target, uidFiltered: c.UIDFiltered}
	go o.listen(ctx, ws)
	return map[string]string{"Session": session}, nil
}

type streamKey struct{ connection, stream, protocol string }
type observer struct {
	engine          *Engine
	session, target string
	uidFiltered     bool
	// IDs only. Message bytes stay in the normal bounded exchange store.
	waiting []observedRequest
}

type observedRequest struct {
	key  streamKey
	id   string
	lost int // earlier HTTP/1 requests evicted before their responses arrived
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

// HTTP/2 TEXT contains a reconstructed HTTP start line and headers, not
// frames. Accept the short HTTP/2 spelling as well as HTTP/2.0.
func observedReader(data []byte, h2 bool) *bufio.Reader {
	if h2 {
		start, rest, ok := bytes.Cut(data, []byte{'\n'})
		if ok {
			line := strings.TrimSuffix(string(start), "\r")
			switch {
			case strings.HasSuffix(line, " HTTP/2"):
				line += ".0"
			case strings.HasPrefix(line, "HTTP/2 "):
				line = "HTTP/2.0 " + line[len("HTTP/2 "):]
			}
			return bufio.NewReader(io.MultiReader(strings.NewReader(line+"\r\n"), bytes.NewReader(rest)))
		}
	}
	return bufio.NewReader(bytes.NewReader(data))
}

func (o *observer) resolveApp(m *observerText) string {
	app := m.app()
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
	inScope := app != "dev.axiomcap" && (o.target == "" || app == o.target)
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
		r := observedReader(data, h2)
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
			Connection: key.connection, Host: hostname(host), IP: ip, Port: m.port}, o.session)
		x.At, x.ReadOnly, x.Method, x.Path = at, true, req.Method, req.RequestURI
		x.State, x.Note = "已观察", "尚未观察到匹配的响应"
		x.Request = sampleBody(req.Body, &Message{Method: req.Method, URL: "https://" + host + x.Path, Headers: req.Header.Clone()})
		if _, err := r.Peek(1); err == nil {
			// A reconstructed HTTP/2 request need not have Content-Length.
			if h2 && req.Header.Get("Content-Length") == "" && len(req.TransferEncoding) == 0 {
				x.Request = sampleBody(io.NopCloser(r), x.Request)
			} else {
				x.Request.Partial = true
			}
		}
		x.CanReplay = validate(x.Request, true) == nil && req.Header.Get("Upgrade") == "" && len(req.Trailer) == 0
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
	r := observedReader(data, h2)
	x, found := e.lookup(id)
	resp, err := http.ReadResponse(r, &http.Request{Method: x.Method})
	if err == nil && resp.StatusCode < 200 && resp.StatusCode != 101 {
		return true
	}
	if o.waiting[index].lost > 0 {
		o.waiting[index].lost--
		return false
	}
	o.waiting = slices.Delete(o.waiting, index, index+1)
	if !inScope || !found || x.Session != o.session || at < x.At || err != nil ||
		(app != "" && x.App != "" && app != x.App) || (resp.ProtoMajor == 2) != h2 || resp.ProtoMajor < 1 || resp.ProtoMajor > 2 {
		return false
	}
	if x.App == "" && app != "" {
		x.App = app
	}
	x.Code = resp.StatusCode
	x.Response = sampleBody(resp.Body, &Message{Code: x.Code, Headers: resp.Header.Clone()})
	if _, err := r.Peek(1); err == nil {
		x.Response.Partial = true
	}
	x.Size, x.Duration, x.State = x.Response.Size, at-x.At, "已完成"
	if x.CanReplay {
		x.Note = ""
	}
	if x.Response.Partial {
		x.State = "响应不完整"
	}
	// Avoid resurrecting a row evicted while decoding its response.
	e.mu.Lock()
	if _, ok := e.rows[id]; ok && e.session == o.session {
		e.putLocked(x)
	}
	e.mu.Unlock()
	return true
}

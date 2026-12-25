package main

import (
	"bytes"
	"context"
	"errors"
	"maps"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"time"
	"unicode/utf8"

	"golang.org/x/net/http/httpguts"
)

// Scripts reuse the exact matching semantics of HTTP breakpoints but are
// kept out of the breakpoint queue, guard rules and session archives.
type Script struct {
	Rule
	Source string
	plugin *pluginBinding
}

// Order only ranks candidates. Missing IDs follow the saved scripts-then-plugins
// order, including when an older client supplies no order at all.
func rewriteRank(order []string, key string) int {
	if i := slices.Index(order, key); i >= 0 {
		return i
	}
	return len(order)
}

func (c Config) matchScript(f flow, req *http.Request, code int, stage string) *Script {
	if c.Mode != "debug" || c.Backend == "ecapture" {
		return nil
	}
	order := c.RewriteOrder[stage]
	var best *Script
	rank := len(order) + 1
	for i := range c.Scripts {
		s := &c.Scripts[i]
		if s.Action == stage && s.matches(f, req, code, true) {
			if n := rewriteRank(order, "script:"+s.ID); n < rank {
				best, rank = s, n
				if rank == 0 {
					return best
				}
			}
		}
	}
	if c.plugins != nil {
		if p := c.plugins.match(f, req, code, stage, order, rank); p != nil {
			return p
		}
	}
	return best
}

func checkScope(s Rule) error {
	if s.Action != "request" && s.Action != "response" {
		return errors.New("请选择请求或响应阶段")
	}
	if s.Host != "" && net.ParseIP(s.Host) == nil && !validServerName(domain(s.Host)) {
		return errors.New("请填写精确主机名或 IP，不含协议和端口")
	}
	if s.Path != "" {
		u, err := url.ParseRequestURI(s.Path)
		if err != nil || !strings.HasPrefix(s.Path, "/") || u.EscapedPath() != s.Path {
			return errors.New("请填写以 / 开头的编码路径，不含查询参数")
		}
	}
	if s.Method != "" && (len(s.Method) > 32 || !httpguts.ValidHeaderFieldName(s.Method) || strings.EqualFold(s.Method, "CONNECT")) {
		return errors.New("请检查 HTTP 方法")
	}
	return nil
}

func checkScript(s Script) error {
	return checkScriptContext(context.Background(), s)
}

func checkScriptContext(ctx context.Context, s Script) error {
	if err := checkScope(s.Rule); err != nil {
		return err
	}
	if err := reserveOffline(ctx); err != nil {
		return err
	}
	defer func() { <-pluginSlots }()
	_, err := evalScript(ctx, s.Source, nil)
	return err
}

// This is the complete JS API for a message. Sensitive and transport-owned
// fields never cross the VM boundary. Text is nullable for opaque payloads.
type scriptMessage struct {
	Method  string      `json:"method,omitempty"`
	URL     string      `json:"url,omitempty"`
	Status  int         `json:"status,omitempty"`
	Headers http.Header `json:"headers"`
	Body    *string     `json:"body"`
}

func sensitiveHeader(name string) bool {
	switch strings.ToLower(name) {
	case "authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key", "x-auth-token":
		return true
	}
	return false
}

func privateScriptHeader(key string) bool {
	switch strings.ToLower(key) {
	case "host", "connection", "proxy-connection", "transfer-encoding", "content-length",
		"content-encoding", "keep-alive", "proxy-authenticate", "te", "trailer", "upgrade", "expect":
		return true
	}
	return sensitiveHeader(key)
}

func exposeMessage(m *Message) scriptMessage {
	return exposeParts(m, true, true)
}

func exposeParts(m *Message, headers, body bool) scriptMessage {
	view := scriptMessage{Method: m.Method, URL: m.URL, Status: m.Code, Headers: make(http.Header)}
	if headers {
		for k, vs := range cleanHeaders(m.Headers) {
			if !privateScriptHeader(k) && len(vs) != 0 && !slices.ContainsFunc(vs, func(v string) bool { return !utf8.ValidString(v) }) {
				view.Headers[strings.ToLower(k)] = vs
			}
		}
	}
	if !body || m.Partial || len(m.Body) > bodyLimit {
		return view
	}
	data := m.Body
	encoding := strings.ToLower(strings.TrimSpace(strings.Join(m.Headers.Values("Content-Encoding"), ",")))
	if !m.Decoded && encoding != "" && encoding != "identity" {
		// Only a modified response may be delivered uncompressed. An origin
		// may require its request encoding, so leave encoded uploads opaque.
		if m.Code == 0 {
			return view
		}
		var err error
		data, err = decompress(data, encoding, bodyLimit)
		if err != nil || len(data) > bodyLimit {
			return view
		}
	}
	if utf8.Valid(data) && bytes.IndexByte(data, 0) < 0 {
		body := string(data)
		view.Body = &body
	}
	return view
}

// Reconstruct an edit on a copy. Revalidate all JS output in Go even if the
// script replaced standard JS methods, installed getters or returned bad JSON.
func applyScriptEdit(original *Message, before, after scriptMessage, method string) (*Message, error) {
	request := original.Code == 0
	m := *original
	m.Method, m.URL, m.Code = after.Method, after.URL, after.Status
	if request {
		originalURL, err := url.Parse(original.URL)
		target, targetErr := url.Parse(m.URL)
		if err != nil || targetErr != nil || len(m.URL) > bodyLimit || target.Scheme != originalURL.Scheme ||
			target.Host != originalURL.Host || target.User != nil || strings.ContainsAny(m.URL, "# ") || m.Code != 0 {
			return nil, errors.New("只能改写同协议、主机和端口下的路径与查询参数")
		}
		if (m.Method == "HEAD") != (original.Method == "HEAD") {
			return nil, errors.New("不支持切换 HEAD 方法")
		}
		if len(m.Method) > 32 {
			return nil, errors.New("HTTP 方法最多 32 个字符")
		}
	} else if m.Method != "" || m.URL != "" {
		return nil, errors.New("响应不能修改请求地址或方法")
	}
	if after.Headers == nil {
		return nil, errors.New("缺少 headers")
	}
	m.Headers = make(http.Header)
	for name, vs := range after.Headers {
		k := http.CanonicalHeaderKey(name)
		if privateScriptHeader(k) || len(vs) == 0 || m.Headers[k] != nil {
			return nil, errors.New("头部受保护、重复或缺少值")
		}
		m.Headers[k] = vs
	}
	for k, vs := range original.Headers {
		// Preserve opaque non-UTF-8 fields and connection-specific fields
		// byte-for-byte instead of round-tripping them through JSON.
		if _, visible := before.Headers[strings.ToLower(k)]; !visible {
			if m.Headers[http.CanonicalHeaderKey(k)] != nil {
				return nil, errors.New("不能修改保留头部")
			}
			m.Headers[k] = vs
		}
	}
	if (before.Body == nil) != (after.Body == nil) {
		return nil, errors.New("正文为 null 时只读，文本正文请赋字符串")
	}
	bodyChanged := before.Body != nil && *before.Body != *after.Body
	if bodyChanged {
		if strings.IndexByte(*after.Body, 0) >= 0 {
			return nil, errors.New("文本正文不能包含空字节")
		}
		if method == "HEAD" || m.Code == 205 || m.Code == 206 || original.Code == 206 {
			return nil, errors.New("不能改写 HEAD、205 或分段响应的正文")
		}
		m.Body = []byte(*after.Body)
		for _, key := range []string{"Content-Encoding", "Content-Length", "Content-MD5", "Digest", "Content-Digest", "Repr-Digest", "ETag"} {
			m.Headers.Del(key)
		}
	}
	if m.Code == 205 && len(m.Body) > 0 {
		return nil, errors.New("205 不能有正文")
	}
	if err := validate(&m, request); err != nil {
		return nil, err
	}
	if !bodyChanged && m.Method == original.Method && m.URL == original.URL && m.Code == original.Code &&
		maps.EqualFunc(m.Headers, original.Headers, slices.Equal[[]string]) {
		return nil, nil
	}
	return &m, nil
}

type scriptRun struct {
	PluginID             string `json:",omitempty"`
	Name, Action, Result string
	Duration             int64
}

type scriptPreview struct {
	Before, After scriptMessage
	Log           string
	Changed       bool
	Matches       bool
	Duration      int64
}

func (x Exchange) runScript(ctx context.Context, s Script, preview bool) (*Message, scriptPreview, error) {
	var result scriptPreview
	start := time.Now()
	if x.Request == nil || x.Request.URL == "" {
		return nil, result, errors.New("缺少可用的 HTTP 请求")
	}
	if s.Action != "request" && s.Action != "response" {
		return nil, result, errors.New("请选择请求或响应阶段")
	}
	m := x.Request
	if s.Action == "response" {
		m = x.Response
	}
	if m == nil || m.Partial || len(m.Body) > bodyLimit {
		return nil, result, errors.New("当前阶段没有完整报文，或正文超过 64 KiB")
	}
	reserve, slots := reserveScript, scriptSlots
	if preview {
		reserve, slots = reserveOffline, pluginSlots
	}
	if err := reserve(ctx); err != nil {
		return nil, result, err
	}
	defer func() { <-slots }()
	if s.plugin != nil {
		edit, err := s.plugin.rewrite(ctx, x, m)
		return edit, result, err
	}
	in := scriptInput{
		Request: exposeMessage(x.Request),
		Context: map[string]string{"stage": s.Action, "app": x.App, "host": x.Host, "protocol": x.Protocol},
		Preview: preview,
	}
	result.Before = in.Request
	if s.Action == "response" {
		result.Before = exposeMessage(m)
		in.Response = &result.Before
	}
	out, err := evalScript(ctx, s.Source, &in)
	if err != nil {
		return nil, result, err
	}
	edit, err := applyScriptEdit(m, result.Before, out.Message, x.Request.Method)
	result.Changed = edit != nil
	if preview {
		result.After, result.Log = result.Before, out.Log
		if edit != nil {
			result.After = exposeMessage(edit)
		}
	}
	result.Duration = time.Since(start).Milliseconds()
	return edit, result, err
}

// Live traffic stores only bounded metadata, never console output, source
// text, or script-defined error messages that might contain request data.
func (x *Exchange) applyScript(ctx context.Context, s *Script, skip string) *Message {
	run := scriptRun{Name: s.Name, Action: s.Action, Result: skip}
	defer func() {
		if s.plugin != nil {
			run.PluginID = s.ID
			s.plugin.record(run.Result, run.Duration)
		}
		x.ScriptRuns = append(x.ScriptRuns, run)
	}()
	if skip != "" {
		return nil
	}
	start := time.Now()
	edited, _, err := x.runScript(ctx, *s, false)
	run.Duration = time.Since(start).Milliseconds()
	switch {
	case errors.Is(err, errScriptTimeout):
		run.Result = "超时，已保留原文"
	case errors.Is(err, errScriptBusy):
		run.Result = "引擎繁忙，已跳过"
	case err != nil:
		run.Result = "执行失败，已保留原文"
	case edited == nil:
		run.Result = "无改动"
	default:
		run.Result = "已修改"
	}
	return edited
}

func (e *Engine) scriptExchange(id string) (Exchange, error) {
	if id != "" {
		x, found := e.lookup(id)
		if !found {
			return Exchange{}, errors.New("记录已移出内存")
		}
		return x, nil
	}
	return Exchange{
		Summary: Summary{App: "dev.netlab", Host: "shop.example.test", Protocol: "HTTPS/2"},
		Request: &Message{Method: "GET", URL: "https://shop.example.test/v2/items?page=1",
			Headers: http.Header{"Accept": {"application/json"}}},
		Response: &Message{Code: 200, Headers: http.Header{"Content-Type": {"application/json"}},
			Body: []byte(`{"items":[{"name":"Pine","stock":4},{"name":"Lime","stock":12}]}`)},
	}, nil
}

// Expose only editable originals. A missing or partial response must not
// prevent the user from editing a complete request (and vice versa).
func (e *Engine) scriptSample(id string) (map[string]scriptMessage, error) {
	x, err := e.scriptExchange(id)
	if err != nil {
		return nil, err
	}
	if x.Request == nil || x.Request.URL == "" {
		return nil, errors.New("缺少可用的 HTTP 请求")
	}
	if err := reserveScript(context.Background()); err != nil {
		return nil, err
	}
	defer func() { <-scriptSlots }()
	out := make(map[string]scriptMessage)
	for stage, msg := range map[string]*Message{"request": x.Request, "response": x.Response} {
		if msg != nil && !msg.Partial && len(msg.Body) <= bodyLimit {
			out[stage] = exposeMessage(msg)
		}
	}
	return out, nil
}

func (e *Engine) testScript(s Script, id string) (scriptPreview, error) {
	x, err := e.scriptExchange(id)
	if err != nil {
		return scriptPreview{}, err
	}
	return x.retainedOriginals().previewScript(context.Background(), s)
}

func (x Exchange) previewScript(ctx context.Context, s Script) (scriptPreview, error) {
	_, result, err := x.runScript(ctx, s, true)
	if err == nil {
		// Explicit tests ignore the enable switch and matching conditions.
		s.Enabled = true
		req, parseErr := http.NewRequest(x.Request.Method, x.Request.URL, nil)
		if parseErr == nil {
			req.Header = x.Request.Headers
			result.Matches = s.matches(flow{App: x.App, Host: x.Host, IP: x.IP}, req, result.Before.Status, true)
		}
	}
	return result, err
}

package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"dev.axiomcap/engine/internal/query"
)

const (
	repeaterDemo   = "demo.axiomcap.invalid"
	repeaterSource = query.RepeaterSource
)

func (x *Summary) isReplay() bool { return query.IsReplay(x.Parent, x.Source) }

// A new message can join a live capture even before the first packet, or any
// loaded or bound local session (except a temporary in-memory session, which
// uses Action="compose"). A deleted or caller-invented ID is never accepted.
func (e *Engine) canComposeLocked(session string) bool {
	if session == "" || session == e.repeaterTemp {
		return false
	}
	if e.cfg.Mode == "debug" && session == e.session {
		return true
	}
	if _, ok := e.history.stores[session]; ok {
		return true
	}
	for _, row := range e.rows {
		if row.Session == session && !row.RepeaterTemporary {
			return true
		}
	}
	return false
}

// Any completed HTTP exchange in the working set can be edited and resent in
// Repeater regardless of host, headers, capture mode, or import source.
func (x *Exchange) repeaterSourceAllowed() bool {
	return x.Request != nil && x.Ticket == "" && x.State != "发送中" && x.State != "等待上游"
}

// Validate only HTTP(S) transport syntax for a Repeater send. Any host,
// target change, auth/cookie header, or preserved trailer is allowed.
func checkRepeaterRequest(m *Message) error {
	if m == nil {
		return errReadInvalid
	}
	u, err := url.Parse(m.URL)
	if err != nil || u.Hostname() == "" || u.User != nil || u.Opaque != "" || strings.Contains(m.URL, "#") ||
		(u.Scheme != "https" && u.Scheme != "http") {
		return errors.New("请填写完整的 HTTP(S) 地址")
	}
	if strings.HasSuffix(u.Host, ":") {
		return errors.New("请填写端口号")
	}
	if port := u.Port(); port != "" {
		if n, err := strconv.ParseUint(port, 10, 16); err != nil || n == 0 {
			return errors.New("端口范围为 1 到 65535")
		}
	}
	if m.Headers.Get("Upgrade") != "" {
		return errors.New("不支持发送协议升级请求")
	}
	return nil
}

// A deterministic, in-process example lets the very first tab exercise
// the same editor, confirmation, history and comparison as a local server.
// The reserved name never reaches a resolver or a socket.
func demoResponse(m *Message, u *url.URL) *http.Response {
	status := http.StatusOK
	var result any
	switch u.Path {
	case "/items":
		page := u.Query().Get("page")
		switch page {
		case "", "1":
			result = map[string]any{"page": 1, "items": []string{"oak", "lime"}}
		case "2":
			result = map[string]any{"page": 2, "items": []string{"pine", "fir"}}
		default:
			status = http.StatusBadRequest
			result = map[string]any{"error": "page must be 1 or 2"}
		}
	case "/echo":
		result = map[string]any{"method": m.Method, "query": u.Query(), "body": string(m.Body)}
	default:
		status = http.StatusNotFound
		result = map[string]any{"paths": []string{"/items?page=1", "/items?page=2", "/echo"}}
	}
	payload, _ := json.Marshal(result)
	return &http.Response{
		StatusCode: status, ProtoMajor: 1, ProtoMinor: 1,
		Header: http.Header{"Content-Type": {"application/json; charset=utf-8"}},
		Body:   io.NopCloser(bytes.NewReader(payload)),
	}
}

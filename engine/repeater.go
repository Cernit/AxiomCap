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
)

const (
	repeaterDemo   = "demo.axiomcap.invalid"
	repeaterSource = "重发器"
)

func (x *Exchange) repeaterEditable() bool {
	return x.changedAt > 0 && !x.ReadOnly && x.replayable() && repeaterScope(nil, x.Request) == nil
}

// The workspace can inspect any eligible record. Editing and sending are
// limited to the built-in example and local development endpoints. Use
// literal loopback addresses so this decision never depends on DNS.
func repeaterOrigin(m *Message) (string, error) {
	if m == nil {
		return "", errReadInvalid
	}
	u, err := url.Parse(m.URL)
	if err != nil || u.User != nil || u.Opaque != "" || strings.Contains(m.URL, "#") ||
		(u.Scheme != "https" && u.Scheme != "http") {
		return "", errors.New("请填写完整的本机 HTTP(S) 地址")
	}
	if strings.EqualFold(u.Host, repeaterDemo) && u.Scheme == "https" {
		return "https://" + repeaterDemo, nil
	}
	if u.Hostname() != "127.0.0.1" && u.Hostname() != "::1" {
		return "", errors.New("重发器仅向本机开发接口发送请求，请使用 127.0.0.1 或 [::1]，也可以打开离线示例")
	}
	if strings.HasSuffix(u.Host, ":") {
		return "", errors.New("请填写端口号")
	}
	if port := u.Port(); port != "" {
		if n, err := strconv.ParseUint(port, 10, 16); err != nil || n == 0 {
			return "", errors.New("端口范围为 1 到 65535")
		}
	}
	return u.Scheme + "://" + u.Host, nil
}

func repeaterScope(original, request *Message) error {
	target, err := repeaterOrigin(request)
	if err != nil {
		return err
	}
	if original != nil {
		source, err := repeaterOrigin(original)
		if err != nil || target != source {
			return errors.New("此标签仅能发送到原本机接口。更换接口请新建空白请求")
		}
	}
	for _, m := range []*Message{original, request} {
		if m == nil {
			continue
		}
		if len(m.Trailers) != 0 {
			return errors.New("重发器不支持带尾部字段的请求")
		}
		for k := range m.Headers {
			switch strings.ToLower(k) {
			case "authorization", "proxy-authorization", "cookie", "cookie2", "x-api-key", "x-auth-token", "upgrade":
				return errors.New("含认证、会话或协议升级字段的请求仅供查看")
			}
		}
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

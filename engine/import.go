package main

import (
	"bufio"
	"bytes"
	"fmt"
	"io"
	"net/http"
	"strings"
)

// importHTTP accepts one decoded HTTP/1.x exchange, never an active socket.
// Its timestamp is the import time. No app identity or network endpoint is inferred.
func (e *Engine) importHTTP(data []byte, scheme string) (any, error) {
	if len(data) == 0 || len(data) > 1<<20 {
		return nil, fmt.Errorf("样本不能为空或超过 1 MiB")
	}
	if scheme != "http" && scheme != "https" {
		return nil, fmt.Errorf("请选择原始传输方式")
	}
	x := e.record(flow{Source: "离线明文", Protocol: "HTTP 片段"}, uid())
	x.State = "仅供查看"
	x.Note = "导入时间 · 离线内容无法暂停原始交换"
	r := bufio.NewReader(bytes.NewReader(data))
	req, err := http.ReadRequest(r)
	if err != nil || req.ProtoMajor != 1 || req.Host == "" || req.Method == "CONNECT" {
		x.Request = &Message{Body: bytes.Clone(data[:min(len(data), bodyLimit)]), Size: int64(len(data)), Partial: true}
		x.Note += " · 无法还原 HTTP/1.x 请求，保留原始片段"
	} else {
		x.Method, x.Path, x.Host, x.Protocol = req.Method, req.URL.RequestURI(), hostname(req.Host), req.Proto
		target := scheme + "://" + req.Host + x.Path
		if req.URL.IsAbs() {
			target = req.URL.String()
		}
		x.Request = sampleBody(req.Body, &Message{Method: req.Method, URL: target, Headers: req.Header.Clone()})
		x.CanReplay = validate(x.Request, true) == nil && req.Header.Get("Upgrade") == ""
		if !x.CanReplay {
			x.Note += " · 请求不完整、格式不支持或超过预览上限"
		}
		if _, err := r.Peek(1); err == nil {
			// A second request or unrelated trailing bytes are ambiguous. Do not turn
			// such a sample into an executable request by silently discarding bytes.
			resp, err := http.ReadResponse(r, req)
			if err != nil || resp.ProtoMajor != 1 || resp.StatusCode < 200 {
				x.CanReplay = false
				x.Note += " · 后续内容无法关联，请每次导入一个交换"
			} else {
				x.Code = resp.StatusCode
				x.Response = sampleBody(resp.Body, &Message{Code: resp.StatusCode, Headers: resp.Header.Clone()})
				x.Size = x.Response.Size
				if _, err := r.Peek(1); err == nil {
					x.Note += " · 包含多段内容，仅展示首个交换"
					x.CanReplay = false
				}
			}
		} else {
			x.Note += " · 未提供响应"
		}
		if x.CanReplay {
			x.State = "已还原"
		}
	}
	e.mu.Lock()
	e.putLocked(x)
	e.mu.Unlock()
	return map[string]string{"Session": x.Session, "ID": x.ID}, nil
}
func sampleBody(body io.ReadCloser, m *Message) *Message {
	defer body.Close()
	var p preview
	_, err := io.Copy(&p, body)
	return p.finish(m, err != nil || strings.EqualFold(m.Headers.Get("Connection"), "upgrade"))
}

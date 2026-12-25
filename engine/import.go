package main

import (
	"bufio"
	"bytes"
	"fmt"
	"io"
	"net/http"
	"strings"
)

// Reconstructed HTTP/2 and HTTP/3 exchanges commonly omit the .0 minor
// version. Normalize only the start line. Bodies may contain arbitrary bytes.
func decodedHTTP(data io.Reader) *bufio.Reader {
	r := bufio.NewReader(data)
	start, err := r.ReadBytes('\n')
	if err == nil {
		line := strings.TrimSuffix(string(start[:len(start)-1]), "\r")
		switch {
		case strings.HasPrefix(line, "HTTP/2 "), strings.HasPrefix(line, "HTTP/3 "):
			start = []byte(line[:6] + ".0" + line[6:] + "\r\n")
		case strings.HasSuffix(line, " HTTP/2"), strings.HasSuffix(line, " HTTP/3"):
			start = []byte(line + ".0\r\n")
		}
	}
	return bufio.NewReader(io.MultiReader(bytes.NewReader(start), r))
}

func decodedVersion(major, minor int, scheme string) bool {
	return major == 1 && (minor == 0 || minor == 1) ||
		major == 2 && minor == 0 || major == 3 && minor == 0 && scheme == "https"
}

// parseHTTP accepts one decoded HTTP exchange, never an active socket.
// Its timestamp is the import time. No app identity or network endpoint is inferred.
func (e *Engine) parseHTTP(data []byte, scheme string) (Exchange, error) {
	if len(data) == 0 || len(data) > 1<<20 {
		return Exchange{}, fmt.Errorf("样本不能为空或超过 1 MiB")
	}
	if scheme != "http" && scheme != "https" {
		return Exchange{}, fmt.Errorf("请选择原始传输方式")
	}
	x := e.record(flow{Source: "离线明文", Protocol: "HTTP 片段"}, uid())
	x.State = "仅供查看"
	x.Note = "导入时间 · 离线内容无法暂停原始交换"
	r := decodedHTTP(bytes.NewReader(data))
	req, err := http.ReadRequest(r)
	if err != nil || !decodedVersion(req.ProtoMajor, req.ProtoMinor, scheme) || req.Host == "" ||
		req.Method == "CONNECT" || req.Method == "PRI" || req.URL.IsAbs() && req.URL.Scheme != scheme ||
		req.ProtoMajor >= 2 && len(req.TransferEncoding) > 0 {
		x.Request = &Message{Body: bytes.Clone(data[:min(len(data), bodyLimit)]), Size: int64(len(data)), Partial: true}
		x.Note += " · 无法还原 HTTP 请求，保留原始片段"
	} else {
		x.Method, x.Path, x.Host = req.Method, req.URL.RequestURI(), hostname(req.Host)
		x.Protocol = httpVersion(scheme == "https", req.ProtoMajor, req.ProtoMinor)
		x.Application = httpApplication(req.Header)
		target := scheme + "://" + req.Host + x.Path
		if req.URL.IsAbs() {
			target = req.URL.String()
		}
		x.Request = sampleBody(req.Body, &Message{Method: req.Method, URL: target, Headers: req.Header.Clone()})
		x.Request.Trailers = trailers(req.Trailer)
		x.CanReplay = validate(x.Request, true) == nil && req.Header.Get("Upgrade") == ""
		if !x.CanReplay {
			x.Note += " · 请求不完整、格式不支持或超过预览上限"
		}
		if _, err := r.Peek(1); err == nil {
			// A second request or unrelated trailing bytes are ambiguous. Do not turn
			// such a sample into an executable request by silently discarding bytes.
			r = decodedHTTP(r)
			resp, err := http.ReadResponse(r, req)
			if err != nil || resp.ProtoMajor != req.ProtoMajor || !decodedVersion(resp.ProtoMajor, resp.ProtoMinor, scheme) ||
				resp.StatusCode < 200 || resp.ProtoMajor >= 2 && len(resp.TransferEncoding) > 0 {
				x.CanReplay = false
				x.Note += " · 后续内容无法关联，请每次导入一个交换"
			} else {
				x.Code = resp.StatusCode
				x.Response = sampleBody(resp.Body, &Message{Code: resp.StatusCode, Headers: resp.Header.Clone()})
				x.Response.Trailers = trailers(resp.Trailer)
				x.describeResponse()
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
	return x, nil
}

// Legacy in-process fixtures. The Android picker uses localImport so it
// can bind the file, original scheme and eviction plan before publication.
func (e *Engine) importHTTP(data []byte, scheme string, store ...string) (any, error) {
	x, err := e.parseHTTP(data, scheme)
	if err != nil {
		return nil, err
	}
	var root string
	if len(store) > 0 {
		root = store[0]
	}
	if err := e.importRows(root, []Exchange{x}, nil, nil); err != nil {
		return nil, err
	}
	return map[string]string{"Session": x.Session, "ID": x.ID}, nil
}
func sampleBody(body io.ReadCloser, m *Message) *Message {
	result, _ := readSample(body, m, nil)
	return result
}

// A limited preview is distinct from an incomplete source. An observer
// may supply a complete body that is larger than the in-memory preview.
func readSample(body io.ReadCloser, m *Message, tail *bodyTail) (*Message, bool) {
	defer body.Close()
	p := preview{tail: tail}
	_, err := io.Copy(&p, body)
	tail.flush()
	failed := err != nil || strings.EqualFold(m.Headers.Get("Connection"), "upgrade")
	return p.finish(m, failed), failed
}

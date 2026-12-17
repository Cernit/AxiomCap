package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/url"
	"os"
	"slices"
	"strings"
	"time"
	"unicode/utf8"
)

func (e *Engine) harRows(cmd command) ([]Exchange, error) {
	if cmd.Path != "" {
		// Export the saved version independently of changes in live memory.
		f, err := os.Open(cmd.Path)
		if err != nil {
			return nil, err
		}
		defer f.Close()
		var saved struct{ Rows []Exchange }
		if json.NewDecoder(f).Decode(&saved) != nil {
			return nil, errors.New("无法读取已有存档")
		}
		return saved.Rows, nil
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	var rows []Exchange
	for _, id := range e.order {
		x := e.rows[id]
		if x.Session == cmd.Session {
			rows = append(rows, x)
		}
	}
	return rows, nil
}

func (e *Engine) exportHAR(cmd command) (any, error) {
	rows, err := e.harRows(cmd)
	if err != nil {
		return nil, err
	}
	o := cmd.HAR
	ids := make(map[string]bool, len(o.IDs))
	for _, id := range o.IDs {
		ids[id] = true
	}
	var out bytes.Buffer
	out.WriteString(`{"log":{"version":"1.2","creator":{"name":"AxiomCap","version":"0.1"},"entries":[`)
	enc := json.NewEncoder(&out)
	enc.SetEscapeHTML(false)
	var report harReport
	for i := range rows {
		x := &rows[i]
		if x.Session != cmd.Session || o.IDs != nil && !ids[x.ID] {
			continue
		}
		delete(ids, x.ID)
		entry, ok := x.harEntry(o, &report)
		if !ok {
			report.Skipped++
			continue
		}
		if report.Count >= rowLimit {
			return nil, errors.New("超过 500 条 HTTP 记录，请筛选后再导出")
		}
		if report.Count > 0 {
			out.WriteByte(',')
		}
		if err := enc.Encode(entry); err != nil {
			return nil, err
		}
		if out.Len()+3 > harLimit {
			return nil, errors.New("HAR 超过 16 MiB，请关闭正文或筛选后再导出")
		}
		report.Count++
	}
	if len(ids) != 0 {
		return nil, errors.New("部分记录已移出内存，请重新选择")
	}
	if report.Count == 0 {
		return nil, errors.New("没有可导出的 HTTP 请求")
	}
	out.WriteString("]}}")
	report.Bytes, report.Digest = out.Len(), harDigest(out.Bytes())
	if cmd.Op == "previewHAR" {
		return report, nil
	}
	// Rebuild deterministically after the system picker. If even one byte
	// changed, never write a different copy under the previous confirmation.
	if report.Digest != o.Digest {
		return nil, errors.New("记录已变化，请重新预览后再导出")
	}
	return json.RawMessage(out.Bytes()), nil
}

func harVersion(protocol string) string {
	return strings.Replace(protocol, "HTTPS", "HTTP", 1)
}

func (m *Message) harWireSize() int64 {
	if m.WireSize != nil {
		return *m.WireSize
	}
	return max(m.Size, int64(len(m.Body)))
}

func (x *Exchange) harEntry(o harOptions, report *harReport) (harEntry, bool) {
	req, resp := x.Request, x.Response
	if o.Actual {
		if x.Sent != nil {
			req = x.Sent
		}
		if x.Delivered != nil {
			resp = x.Delivered
		}
	}
	if req == nil || req.Method == "" {
		return harEntry{}, false
	}
	u, err := url.Parse(req.URL)
	if err != nil || u.Hostname() == "" || u.Scheme != "http" && u.Scheme != "https" {
		return harEntry{}, false
	}
	u.User, u.Fragment, u.RawFragment = nil, "", ""
	if !o.IncludeQuery {
		u.RawQuery, u.ForceQuery = "", false
	}
	duration := float64(max(x.Duration, 0))
	version := harVersion(x.Protocol)
	var masked []string
	entry := harEntry{
		StartedDateTime: time.UnixMilli(x.At).UTC().Format(time.RFC3339Nano),
		Time:            &duration, WaitMs: x.WaitMs, NoTiming: x.TimingMissing || x.Source == "离线明文",
		Request: harRequest{
			Method: req.Method, URL: u.String(), HTTPVersion: version, HeadersSize: -1,
			Headers: o.headers(req.Headers, report, &masked), Cookies: []struct{}{}, QueryString: harFields{},
			BodySize: req.harWireSize(), Partial: req.Partial,
		},
		Response: harResponse{HTTPVersion: version, HeadersSize: -1, BodySize: -1,
			Cookies: []struct{}{}, Headers: harFields{}, Content: harContent{MimeType: "application/octet-stream"}},
	}
	if ip := net.ParseIP(x.IP); ip != nil {
		entry.ServerIP = ip.String()
	}
	if x.Comment != "" {
		report.Comments++
		if o.IncludeComments {
			entry.Comment = x.Comment
		}
	}
	// Raw URL remains authoritative for duplicates, '+' and missing '='.
	if u.RawQuery != "" {
		for pair := range strings.SplitSeq(u.RawQuery, "&") {
			if len(entry.Request.QueryString) >= 1024 {
				break
			}
			key, value, _ := strings.Cut(pair, "=")
			entry.Request.QueryString = append(entry.Request.QueryString, harField{harUnescape(key), harUnescape(value)})
		}
	}
	if req.Size > 0 || len(req.Body) > 0 {
		if data, ok := o.harBody(req); ok && utf8.Valid(data) && !bytes.ContainsRune(data, 0) {
			text := string(data)
			entry.Request.PostData = &harPostData{MimeType: harMIME(req), Text: &text}
		} else {
			report.OmittedBodies++
			entry.Request.Partial = true
		}
	}
	if resp != nil {
		r := &entry.Response
		r.Status, r.StatusText = resp.Code, http.StatusText(resp.Code)
		r.Headers = o.headers(resp.Headers, report, &masked)
		for _, field := range r.Headers {
			if strings.EqualFold(field.Name, "Location") {
				r.RedirectURL = field.Value
				break
			}
		}
		r.BodySize = resp.harWireSize()
		r.Partial = resp.Partial
		r.Content = harContent{Size: max(resp.Size, int64(len(resp.Body))), MimeType: harMIME(resp)}
		if r.Content.Size > 0 {
			if data, ok := o.harBody(resp); ok {
				if !resp.Partial {
					r.Content.Size = int64(len(data))
				}
				text := string(data)
				if !utf8.Valid(data) || bytes.ContainsRune(data, 0) {
					text = base64.StdEncoding.EncodeToString(data)
					r.Content.Encoding = "base64"
				}
				r.Content.Text = &text
			} else {
				report.OmittedBodies++
				r.Partial = true
			}
		}
	}
	if entry.echoesHeader(masked) {
		report.Echoed++
	}
	if req.Partial || resp != nil && resp.Partial {
		report.Partial++
	}
	// AxiomCap does not measure DNS, connect or TLS separately. Only emit the
	// available aggregate durations and keep manual breakpoint time separate.
	t := &entry.Timings
	t.Send = min(duration, float64(max(0, x.PreparationMs)))
	t.Wait = min(duration-t.Send, float64(max(0, x.UpstreamMs)))
	if t.Send == 0 && t.Wait == 0 {
		t.Wait = duration
	}
	t.Receive = duration - t.Send - t.Wait
	return entry, true
}

func harMIME(m *Message) string {
	if t := m.Headers.Get("Content-Type"); t != "" {
		return t
	}
	return "application/octet-stream"
}

func harUnescape(raw string) string {
	if value, err := url.PathUnescape(raw); err == nil && utf8.ValidString(value) {
		return value
	}
	return raw
}

func (o harOptions) harBody(m *Message) ([]byte, bool) {
	if !o.IncludeBodies || len(m.Body) == 0 {
		return nil, false
	}
	if !m.Decoded && m.Headers.Get("Content-Encoding") != "" {
		view := bodyPreview(m)
		if view.Body != nil {
			return view.Body, true
		}
		if view.Notice != "" {
			return nil, false
		}
	}
	return m.Body, true
}

// A JSON echo endpoint may repeat a Cookie verbatim in its response. Flag
// exact copies in included text, without changing payloads or returning any
// secret to the preview. This is a bounded warning, not a content sanitizer.
func (e *harEntry) echoesHeader(masked []string) bool {
	for _, v := range masked {
		if p := e.Request.PostData; p != nil && p.Text != nil && strings.Contains(*p.Text, v) {
			return true
		}
		if c := e.Response.Content; c.Encoding == "" && c.Text != nil && strings.Contains(*c.Text, v) {
			return true
		}
	}
	return false
}

func (o harOptions) headers(h http.Header, report *harReport, masked *[]string) harFields {
	keys := make([]string, 0, len(h))
	for key := range h {
		keys = append(keys, key)
	}
	slices.Sort(keys)
	out := harFields{}
	for _, key := range keys {
		name := strings.ToLower(key)
		for _, v := range h[key] {
			if maskedHeader(name) || name == "x-csrf-token" || name == "x-xsrf-token" ||
				name == "x-access-token" || name == "x-api-token" || name == "api-key" {
				if !o.IncludeSensitive {
					if o.IncludeBodies && len(*masked) < 16 && len(v) >= 4 && v != "••••••" {
						*masked = append(*masked, v)
					}
					v = "••••••"
				}
				if len(report.Preview) < 8 {
					report.Preview = append(report.Preview, key+": "+clipMessage(v, 100))
				}
			}
			switch name {
			case "location", "content-location", "referer", "refresh", "link":
				// A redirect can repeat the query or embed credentials. Sharing
				// the query alone must not unmask the latter.
				if !o.IncludeQuery && strings.ContainsAny(v, "?#") || !o.IncludeSensitive && strings.Contains(v, "@") {
					v = "••••••"
				}
			}
			out = append(out, harField{key, v})
		}
	}
	return out
}

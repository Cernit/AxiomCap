package main

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"maps"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"time"
	"unicode/utf8"
)

func (o exportRequest) writeHAR(out io.Writer, s exportSource, report *exportReport) error {
	if _, err := io.WriteString(out, `{"log":{"version":"1.2","creator":{"name":"AxiomCap","version":"0.1"},"entries":[`); err != nil {
		return err
	}
	w := bufio.NewWriterSize(out, 64<<10)
	enc := json.NewEncoder(w)
	enc.SetEscapeHTML(false)
	err := s.walk(func(x *Exchange) error {
		stream, err := s.harStreams(x, o)
		if err != nil {
			return err
		}
		entry, ok := x.harEntry(o, report, stream)
		if !ok {
			report.Skipped++
			return nil
		}
		if report.Count >= maxFrames {
			return errors.New("超过 150000 条 HTTP 记录，请筛选后再导出")
		}
		if report.Count > 0 {
			if _, err := w.WriteString(","); err != nil {
				return err
			}
		}
		report.Count++
		if stream.request != nil || stream.response != nil {
			return stream.write(w, &entry)
		}
		return enc.Encode(entry)
	})
	if err != nil {
		return err
	}
	if report.Count == 0 {
		return errors.New("没有可导出的 HTTP 请求")
	}
	if _, err := w.WriteString("]}}"); err != nil {
		return err
	}
	return w.Flush()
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

func (x *Exchange) harEntry(o exportRequest, report *exportReport, stream harStreams) (harEntry, bool) {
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
	u.Fragment, u.RawFragment = "", ""
	if !o.Query {
		u.RawQuery, u.ForceQuery = "", false
	}
	duration := float64(max(x.Duration, 0))
	version := harVersion(x.Protocol)
	entry := harEntry{
		StartedDateTime: time.UnixMilli(x.At).UTC().Format(time.RFC3339Nano),
		Time:            &duration, WaitMs: x.WaitMs, NoTiming: x.TimingMissing || x.Source == "离线明文",
		Request: harRequest{
			Method: req.Method, URL: u.String(), HTTPVersion: version, HeadersSize: -1,
			Headers: harHeaders(req.Headers), Cookies: []struct{}{}, QueryString: harFields{},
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
		if o.Comments {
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
		if stream.request != nil {
			if stream.binaryRequest {
				report.OmittedBodies++
				entry.Request.Partial = true
			}
		} else if data, ok := o.harBody(req); ok && utf8.Valid(data) && !bytes.ContainsRune(data, 0) {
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
		r.Headers = harHeaders(resp.Headers)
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
			if stream.response != nil {
				if stream.binaryResponse {
					r.Content.Encoding = "base64"
				}
			} else if data, ok := o.harBody(resp); ok {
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

func (o exportRequest) harBody(m *Message) ([]byte, bool) {
	if !o.Bodies || len(m.Body) == 0 {
		return nil, false
	}
	if !m.Decoded && m.Headers.Get("Content-Encoding") != "" {
		if m.Size > bodyLimit {
			return nil, false
		}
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

func harHeaders(h http.Header) harFields {
	out := harFields{}
	for _, key := range slices.Sorted(maps.Keys(h)) {
		for _, value := range h[key] {
			out = append(out, harField{key, value})
		}
	}
	return out
}

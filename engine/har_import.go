package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"math"
	"net"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"golang.org/x/net/http/httpguts"
)

func (b *sessionImport) parseHAR(in *archiveInput) error {
	var version string
	err := in.fields('{', func(key string) error {
		if !strings.EqualFold(key, "log") {
			return in.metadata(nil)
		}
		return in.fields('{', func(key string) error {
			switch strings.ToLower(key) {
			case "version":
				return in.metadata(&version)
			case "entries":
				return in.fields('[', func(string) error { return b.harRow(in) })
			default:
				return in.metadata(nil)
			}
		})
	})
	if err != nil {
		return err
	}
	if version != "1.2" {
		return errors.New("请选择 UTF-8 格式的 HAR 1.2 文件")
	}
	if b.Count == 0 {
		return errors.New("没有有效的 HTTP 记录，请检查请求地址、时间和头部格式")
	}
	return nil
}

// The HAR encoding can follow text, even in our own exports. Retain at
// most one small string per side and spill larger ones to an unlinked
// private file. Both are released before reading the next entry.
type harText struct {
	io.Reader
	file *os.File
}

func (h *harText) read(b *sessionImport, text io.Reader) error {
	const memory = 128 << 10
	var small bytes.Buffer
	if _, err := io.Copy(&small, io.LimitReader(text, memory+1)); err != nil {
		return err
	}
	if small.Len() <= memory {
		h.Reader = &small
		return nil
	}
	f, err := temporaryFile(b.root)
	if err != nil {
		return err
	}
	h.file = f
	var dst io.Writer = f
	if b.paired != nil {
		// This scratch file exists alongside the upload and recording.
		// Its length is unknown until the end of the HAR string.
		claim, err := b.paired.peer.reader.e.remote.space.reserve(b.root, 0)
		if err != nil {
			return err
		}
		defer claim.release()
		dst = transferWriter{f, claim}
	}
	n, err := io.Copy(dst, io.MultiReader(&small, text))
	h.Reader = io.NewSectionReader(f, 0, n)
	return err
}

func (h *harText) close() {
	if h.file != nil {
		h.file.Close()
	}
}

func (b *sessionImport) harRow(in *archiveInput) error {
	var request, response harText
	defer request.close()
	defer response.close()
	if err := in.entry(true, func(side string, text io.Reader) error {
		if side == "req" {
			return request.read(b, text)
		}
		return response.read(b, text)
	}); err != nil {
		return err
	}
	if !utf8.Valid(in.raw) || !json.Valid(in.raw) {
		return errArchiveJSON
	}
	var entry harEntry
	if json.Unmarshal(in.raw, &entry) != nil {
		b.Skipped++
		return nil
	}
	x, ok := entry.asExchange(b.session)
	if !ok {
		b.Skipped++
		return nil
	}
	if post := entry.Request.PostData; post != nil {
		if err := b.harBody(x.ID, "req", x.Request, request.Reader, post.Encoding); err != nil {
			return err
		}
	}
	x.Request.retainWireSize(entry.Request.BodySize)
	if x.Response != nil {
		if err := b.harBody(x.ID, "res", x.Response, response.Reader, entry.Response.Content.Encoding); err != nil {
			return err
		}
		x.Response.retainWireSize(entry.Response.BodySize)
		x.Size = x.Response.Size
		x.describeResponse()
	}
	if x.incomplete() {
		b.Partial++
	}
	if x.Comment != "" {
		b.Comments++
	}
	if x.Code >= 400 && x.Code <= 599 {
		b.Failures++
	}
	return b.add(x)
}

func (b *sessionImport) harBody(id, side string, m *Message, text io.Reader, encoding string) error {
	if text == nil {
		m.Partial = m.Partial || m.Size > 0
		return nil
	}
	switch strings.ToLower(encoding) {
	case "":
	case "base64":
		text = decodeBody(text)
	default:
		m.Partial = true
		return nil
	}
	body, err := b.readBody(id, side, text)
	if err != nil {
		var corrupt base64.CorruptInputError
		if !errors.As(err, &corrupt) && err != io.ErrUnexpectedEOF {
			return err
		}
		// An invalid Base64 suffix invalidates the whole HAR body.
		if w := b.writer; w != nil && w.tailFile != nil {
			w.closeTail()
			path := filepath.Join(w.dir, id+"."+side)
			stat, err := os.Stat(path)
			if err != nil {
				return err
			}
			if err := os.Remove(path); err != nil {
				return err
			}
			w.meta.Bytes -= stat.Size()
		}
		m.Partial = true
		return nil
	}
	m.Body, m.Size = body.preview, max(m.Size, int64(body.size))
	m.Partial = m.Partial || m.Size > int64(body.size) || b.root == "" && body.size > bodyLimit
	return nil
}

func harProtocol(raw, scheme string) string {
	prefix := strings.ToUpper(scheme)
	switch strings.ToUpper(raw) {
	case "HTTP/1.0", "HTTP/1.1":
		return prefix + raw[4:]
	case "H2", "HTTP/2", "HTTP/2.0":
		return prefix + "/2"
	case "H3", "HTTP/3", "HTTP/3.0":
		return prefix + "/3"
	}
	return prefix
}

func (entry harEntry) asExchange(session string) (Exchange, bool) {
	req, resp := entry.Request, entry.Response
	at, err := time.Parse(time.RFC3339Nano, entry.StartedDateTime)
	if err != nil || at.Year() < 1970 || at.Year() > 9999 ||
		len(req.URL) > 64<<10 || len(req.Method) > 64 || !httpguts.ValidHeaderFieldName(req.Method) ||
		resp.Status != 0 && (resp.Status < 100 || resp.Status > 599) {
		return Exchange{}, false
	}
	u, err := url.Parse(req.URL)
	if err != nil || u.Hostname() == "" || (u.Scheme != "http" && u.Scheme != "https") ||
		len(u.Host) > 1024 || strings.HasSuffix(u.Host, ":") {
		return Exchange{}, false
	}
	u.Fragment, u.RawFragment = "", ""
	port := 80
	if u.Scheme == "https" {
		port = 443
	}
	if u.Port() != "" {
		port, err = strconv.Atoi(u.Port())
		if err != nil || port < 1 || port > 65535 {
			return Exchange{}, false
		}
	}
	headers, err := req.Headers.headers()
	if err != nil {
		return Exchange{}, false
	}
	x := Exchange{Summary: Summary{
		ID: uid(), Session: session, Source: harSource, ReadOnly: true, At: at.UnixMilli(),
		Protocol: harProtocol(req.HTTPVersion, u.Scheme), Method: req.Method, Path: u.RequestURI(),
		Host: hostname(u.Host), Port: port, State: "未取得响应", TimingMissing: true,
		Note: "HAR 仅供离线分析，正文按文件中保存的内容显示。",
	}}
	if ip := net.ParseIP(entry.ServerIP); ip != nil {
		x.IP = ip.String()
	}
	if utf8.RuneCountInString(entry.Comment) <= 500 {
		x.Comment = strings.TrimSpace(entry.Comment)
	}
	const maxTime = 365 * 24 * 60 * 60 * 1000
	if entry.Time != nil && !entry.NoTiming && *entry.Time >= 0 && *entry.Time <= maxTime {
		x.TimingMissing = false
		x.Duration = int64(math.Round(*entry.Time))
		if entry.WaitMs > 0 && entry.WaitMs <= maxTime {
			x.WaitMs = entry.WaitMs
		}
		t := entry.Timings
		if t.Wait >= 0 && t.Receive >= 0 && t.Wait+t.Receive <= *entry.Time+1 && (t.Wait+t.Receive+t.Send) > 0 {
			x.UpstreamMs = min(x.Duration, int64(math.Round(t.Wait)))
			x.PreparationMs = max(0, x.Duration-x.UpstreamMs-int64(math.Round(t.Receive)))
		}
	}
	x.Request = &Message{Method: req.Method, URL: u.String(), Headers: headers, Partial: req.Partial}
	if post := req.PostData; post != nil {
		// HAR bodySize counts bytes on the wire. A compressed request may
		// have fewer or more bytes than the decoded postData.text.
		size := req.BodySize
		if enc := headers.Get("Content-Encoding"); post.Text != nil && enc != "" && !strings.EqualFold(enc, "identity") {
			size = 0
		}
		x.Request.harBodyInfo(post.MimeType, size)
		if post.Text == nil && len(post.Params) > 0 {
			// Structured form fields are not a lossless copy of the original bytes.
			x.Request.Partial = true
			x.Note += " 仅提供了表单字段，未还原原始请求正文。"
		}
	} else if req.BodySize > 0 {
		x.Request.Size, x.Request.Partial = req.BodySize, true
	}
	x.Application = httpApplication(headers)
	if resp.Status != 0 {
		h, err := resp.Headers.headers()
		if err != nil {
			return Exchange{}, false
		}
		x.Code = resp.Status
		x.Response = &Message{Code: x.Code, Headers: h, Partial: resp.Partial}
		size := resp.Content.Size
		if size <= 0 && resp.Content.Text == nil && req.Method != "HEAD" && resp.Status != 304 {
			size = resp.BodySize
		}
		x.Response.harBodyInfo(resp.Content.MimeType, size)
		x.State = "已完成"
		if x.Code == 101 && x.Application == "WebSocket" {
			x.Note += " 仅有握手记录。"
		}
	}
	return x, true
}

func (m *Message) retainWireSize(size int64) {
	// Preserve an explicit unknown (-1). Some HAR producers omit bodySize,
	// in which case its zero value must not hide a non-empty body.
	if size == -1 || size > 0 && size != m.Size {
		m.WireSize = &size
	}
}

// HAR content.text is already HTTP-decoded, even if Content-Encoding is
// present in the recorded headers. Keep those headers for inspection.
func (m *Message) harBodyInfo(mime string, size int64) {
	if m.Headers.Get("Content-Type") == "" && mime != "" && len(mime) <= 1024 && httpguts.ValidHeaderFieldValue(mime) {
		m.Headers.Set("Content-Type", mime)
	}
	m.Decoded, m.Size = true, max(0, size)
}

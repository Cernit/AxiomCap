package main

import (
	"bytes"
	"cmp"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"math"
	"net"
	"net/url"
	"os"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"golang.org/x/net/http/httpguts"
)

func (e *Engine) importHAR(cmd command) (harReport, error) {
	var report harReport
	data := cmd.Data
	if cmd.FD > 0 {
		file := os.NewFile(uintptr(cmd.FD), "import.har")
		defer file.Close()
		var err error
		data, err = io.ReadAll(io.LimitReader(file, harLimit+1))
		if err != nil {
			return report, errors.New("无法读取 HAR 文件")
		}
	}
	if len(data) == 0 || len(data) > harLimit {
		return report, errors.New("HAR 文件不能为空或超过 16 MiB")
	}
	report.Digest, report.Bytes = harDigest(data), len(data)
	write := cmd.Op == "importHAR"
	var archive struct {
		Log struct {
			Version string
			Entries json.RawMessage
		}
	}
	data = bytes.TrimPrefix(data, []byte{0xef, 0xbb, 0xbf})
	if !utf8.Valid(data) || json.Unmarshal(data, &archive) != nil || archive.Log.Version != "1.2" {
		return report, errors.New("请选择 UTF-8 格式的 HAR 1.2 文件")
	}
	reader := json.NewDecoder(bytes.NewReader(archive.Log.Entries))
	if token, err := reader.Token(); err != nil || token != json.Delim('[') {
		return report, errors.New("找不到 HAR 请求列表")
	}
	session := uid()
	rows := []Exchange{}
	hosts := make(map[string]struct{})
	weight := 0
	for reader.More() {
		if len(rows)+report.Skipped >= rowLimit {
			return report, errors.New("HAR 文件超过 500 条记录，请拆分后导入")
		}
		var raw json.RawMessage
		if err := reader.Decode(&raw); err != nil {
			return report, errors.New("无法解析 HAR 记录")
		}
		var entry harEntry
		if json.Unmarshal(raw, &entry) != nil {
			report.Skipped++
			continue
		}
		x, ok := entry.asExchange(session)
		if !ok {
			report.Skipped++
			continue
		}
		weight += x.weight()
		if weight > byteLimit {
			return report, errors.New("HAR 记录超过内存上限，请拆分后导入")
		}
		if x.Request.Partial || x.Response != nil && x.Response.Partial {
			report.Partial++
		}
		if x.Comment != "" {
			report.Comments++
		}
		hosts[x.Host] = struct{}{}
		if x.Code >= 400 && x.Code <= 599 {
			report.Failures++
		}
		rows = append(rows, x)
	}
	if len(rows) == 0 {
		return report, errors.New("没有有效的 HTTP 记录，请检查请求地址、时间和头部格式")
	}
	report.Count = len(rows)
	report.Hosts = len(hosts)
	slices.SortStableFunc(rows, func(a, b Exchange) int { return cmp.Compare(a.At, b.At) })

	// Simulate the exact eviction order before writing anything. Waiting rows
	// must survive and a late capture cannot cause more evictions than approved.
	e.mu.Lock()
	defer e.mu.Unlock()
	used, count := e.used+weight, len(e.order)+len(rows)
	var evicted strings.Builder
	for _, id := range e.order {
		if count <= rowLimit && used <= byteLimit {
			break
		}
		x := e.rows[id]
		if x.Ticket != "" {
			continue
		}
		used -= x.weight()
		count--
		report.Evictions++
		evicted.WriteString(strconv.Quote(id))
		evicted.WriteString(strconv.FormatInt(x.changedAt, 10))
	}
	if count > rowLimit || used > byteLimit {
		return report, errors.New("等待中的断点占用内存，请先处理后再导入")
	}
	if report.Evictions > 0 {
		// Also bind confirmation to the exact rows about to leave memory.
		// A new annotation or a changed victim requires another preview.
		report.Digest = harDigest([]byte(report.Digest + evicted.String()))
	}
	if write {
		if report.Evictions != cmd.HAR.Evictions || cmd.HAR.Digest != report.Digest {
			return report, errors.New("文件或将被移出的记录已变化，请重新预览")
		}
		for _, x := range rows {
			e.putLocked(x)
		}
		report.Session = session
	}
	return report, nil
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
		u.User != nil || len(u.Host) > 1024 || strings.HasSuffix(u.Host, ":") {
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
		x.Request.loadHARBody(post.Text, post.Encoding, post.MimeType, size)
		if post.Text == nil && len(post.Params) > 0 {
			// Structured form fields are not a lossless copy of the original bytes.
			x.Request.Partial = true
			x.Note += " 仅提供了表单字段，未还原原始请求正文。"
		}
	} else if req.BodySize > 0 {
		x.Request.Size, x.Request.Partial = req.BodySize, true
	}
	x.Request.retainWireSize(req.BodySize)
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
		x.Response.loadHARBody(resp.Content.Text, resp.Content.Encoding, resp.Content.MimeType, size)
		x.Response.retainWireSize(resp.BodySize)
		x.Size = x.Response.Size
		x.describeResponse()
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
func (m *Message) loadHARBody(text *string, encoding, mime string, size int64) {
	if m.Headers.Get("Content-Type") == "" && mime != "" && len(mime) <= 1024 && httpguts.ValidHeaderFieldValue(mime) {
		m.Headers.Set("Content-Type", mime)
	}
	m.Decoded = true
	if text == nil {
		m.Size = max(0, size)
		m.Partial = m.Partial || size > 0
		return
	}
	var data []byte
	switch strings.ToLower(encoding) {
	case "":
		data = []byte(*text)
	case "base64":
		var err error
		data, err = base64.StdEncoding.DecodeString(*text)
		if err != nil {
			m.Partial = true
			data = nil
		}
	default:
		m.Partial = true
	}
	m.Size = max(size, int64(len(data)))
	m.Partial = m.Partial || m.Size > int64(len(data)) || len(data) > bodyLimit
	m.Body = bytes.Clone(data[:min(len(data), bodyLimit)])
}

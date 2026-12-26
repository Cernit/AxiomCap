package inspect

import (
	"bytes"
	"maps"
	"net/http"
	"net/url"
	"slices"
	"strings"
	"unicode/utf8"
)

const (
	parameterLimit = 512
	formType       = "application/x-www-form-urlencoded"
)

// Versions names the actual source used for each user preference. An
// unchanged exchange has no separate sent/delivered copy. A local response
// can exist without an upstream response.
type Versions struct {
	Request   string `json:"request"`
	Sent      string `json:"sent"`
	Response  string `json:"response"`
	Delivered string `json:"delivered"`
}

func Choices(request, sent, response, delivered bool) Versions {
	var v Versions
	if request {
		v.Request = "Request"
	}
	if response {
		v.Response = "Response"
	} else if delivered {
		v.Response = "Delivered"
	}
	v.Sent, v.Delivered = v.Request, v.Response
	if sent {
		v.Sent = "Sent"
	}
	if delivered {
		v.Delivered = "Delivered"
	}
	return v
}

func (v Versions) Select(response, actual bool) string {
	if response {
		if actual {
			return v.Delivered
		}
		return v.Response
	}
	if actual {
		return v.Sent
	}
	return v.Request
}

// Raw is the retained preview, not necessarily the whole transfer. The
// engine supplies a bounded decoded view only for parts that need it.
type Message struct {
	Method, URL, Media string
	Headers, Trailers  http.Header
	Raw, Decoded       []byte
	Partial            bool
	Issue              string
}

type Field struct {
	Kind      string  `json:"kind"`
	Name      string  `json:"name"`
	Value     string  `json:"value"`
	Raw       *string `json:"raw,omitempty"`
	Flag      bool    `json:"flag,omitempty"`
	Truncated bool    `json:"truncated,omitempty"`
}

type Document struct {
	Kind       string  `json:"kind"`
	Fields     []Field `json:"fields"`
	Notice     string  `json:"notice,omitempty"`
	Incomplete bool    `json:"incomplete"`
}

func (m *Message) text() (string, bool) {
	if m == nil || m.Issue != "" {
		return "", false
	}
	data := m.Raw
	if m.Decoded != nil {
		data = m.Decoded
	}
	if !utf8.Valid(data) || bytes.IndexByte(data, 0) >= 0 {
		return "", false
	}
	return string(data), true
}

// JSON is also used for the Android inspector tabs. An absent tab is
// different from a declared document which could not be inspected.
func (m *Message) JSON() *Document {
	return m.jsonDocument(false)
}

func (m *Message) jsonDocument(groupArrays bool) *Document {
	if m == nil {
		return nil
	}
	text, ok := m.text()
	if !strings.Contains(m.Media, "json") && (m.Media == formType || !jsonPrefix(text)) {
		return nil
	}
	doc := &Document{Kind: "json"}
	switch {
	case m.Issue != "":
		doc.Notice = m.Issue
	case m.Partial:
		doc.Notice = "正文不完整，请查看已采集的原文。"
	case !ok:
		doc.Notice = "无法按 UTF-8 读取 JSON，请查看原始字节。"
	case text == "":
		return nil
	default:
		doc.Fields = parseLeaves(text, groupArrays)
		if doc.Fields == nil {
			doc.Notice = "无法展开为完整的 JSON 对象或数组。最多支持 500 个字段、64 层嵌套，路径总长也有限制。"
		}
	}
	doc.Incomplete = doc.Notice != ""
	return doc
}

// Index groups array members while visiting the JSON tokens, so a literal
// key containing “[0]” cannot collide with a real array. Never return header
// or cookie values to the session-wide index.
func (m *Message) Index(request bool) []Document {
	var docs []Document
	if request {
		for _, kind := range []string{"query", "form"} {
			if kind == "form" && m.Partial {
				continue
			}
			doc, _ := m.params(kind)
			if len(doc.Fields) > 0 || doc.Incomplete {
				docs = append(docs, doc)
			}
		}
	}
	if doc := m.jsonDocument(true); doc != nil {
		docs = append(docs, *doc)
	}
	return docs
}

func decode(s string, form bool) string {
	if form {
		s = strings.ReplaceAll(s, "+", " ")
	}
	// Do not apply form semantics to a URL query. Retain the original
	// spelling even for malformed escapes.
	if value, err := url.PathUnescape(s); err == nil && utf8.ValidString(value) {
		return value
	}
	return strings.ToValidUTF8(s, "\uFFFD")
}

func parameter(kind, raw string) Field {
	name, value, has := strings.Cut(raw, "=")
	if kind == "query" || kind == "form" {
		name, value = decode(name, kind == "form"), decode(value, kind == "form")
	}
	return Field{Kind: kind, Name: name, Value: value, Flag: !has, Raw: &raw}
}

func query(raw string) string {
	base, _, _ := strings.Cut(raw, "#")
	_, q, _ := strings.Cut(base, "?")
	return q
}

type QueryPreview struct {
	Count  int     `json:"count"`
	Fields []Field `json:"fields"`
}

// The Android detail card shows the first six parameters. Count the whole
// query even if the inspector's structured display limit is exceeded.
func PreviewQuery(url string) QueryPreview {
	raw := query(url)
	if raw == "" {
		return QueryPreview{}
	}
	result := QueryPreview{Count: strings.Count(raw, "&") + 1}
	// Bound copies in the local detail response. The UI shortens these
	// further to fit its layout. The inspector keeps the original values.
	prefix := func(s string) string {
		const limit = 1024
		if len(s) <= limit {
			return s
		}
		end := limit
		for !utf8.RuneStart(s[end]) {
			end--
		}
		return s[:end] + "…"
	}
	for item := range strings.SplitSeq(raw, "&") {
		p := parameter("query", item)
		p.Raw = nil
		p.Name, p.Value = prefix(p.Name), prefix(p.Value)
		result.Fields = append(result.Fields, p)
		if len(result.Fields) == 6 {
			break
		}
	}
	return result
}

// The limit is for structured display. Return the exact unparsed suffix
// separately so comparison still detects a change after the 512th item.
func parameters(kind, raw string) ([]Field, *string) {
	var fields []Field
	if raw != "" {
		offset := 0
		for item := range strings.SplitSeq(raw, "&") {
			if len(fields) == parameterLimit {
				return fields, new(raw[offset:])
			}
			fields = append(fields, parameter(kind, item))
			offset += len(item) + 1
		}
	}
	return fields, nil
}

func (m *Message) params(kind string) (Document, *string) {
	doc := Document{Kind: kind}
	raw := query(m.URL)
	if kind == "form" {
		if m.Media != formType {
			return doc, nil
		}
		var ok bool
		raw, ok = m.text()
		switch {
		case m.Issue != "":
			doc.Notice = m.Issue
		case !ok:
			doc.Notice = "无法按 UTF-8 读取表单。"
		case m.Partial:
			doc.Notice = "表单不完整，最后一项可能已截断。"
		}
		doc.Incomplete = doc.Notice != ""
	}
	values, rest := parameters(kind, raw)
	doc.Fields = values
	if rest != nil {
		doc.Notice += "仅列出前 512 项，其余请查看原文。"
		doc.Incomplete = true
	}
	return doc, rest
}

func (m *Message) cookies(response bool) Document {
	key, kind := "Cookie", "cookie"
	doc := Document{}
	if response {
		key, kind = "Set-Cookie", "setCookie"
		doc.Notice = "每个 Set-Cookie 单独显示，属性保留在值后。"
	}
	doc.Kind = kind
	for _, k := range slices.Sorted(maps.Keys(m.Headers)) {
		if !strings.EqualFold(k, key) {
			continue
		}
		for _, value := range m.Headers[k] {
			// Attributes and Expires commas belong to one Set-Cookie.
			items := strings.SplitSeq(value, ";")
			if response {
				items = slices.Values([]string{value})
			}
			for raw := range items {
				if len(doc.Fields) == parameterLimit {
					doc.Notice += "仅列出前 512 项，其余请查看原文。"
					doc.Incomplete = true
					return doc
				}
				doc.Fields = append(doc.Fields, parameter(kind, strings.TrimSpace(raw)))
			}
		}
	}
	return doc
}

func (w Window) headers(m *Message, cookies []Field) ([]Field, int) {
	var fields []Field
	total := 0
	add := func(f Field) {
		if total >= w.Offset && (w.Limit == 0 || len(fields) < w.Limit) {
			fields = append(fields, f)
		}
		total++
	}
	for i, headers := range []http.Header{m.Headers, m.Trailers} {
		kind := []string{"header", "trailer"}[i]
		for _, name := range slices.Sorted(maps.Keys(headers)) {
			for _, v := range headers[name] {
				add(Field{Kind: kind, Name: name, Value: v})
			}
		}
	}
	for _, f := range cookies {
		add(f)
	}
	return fields, total
}

type Inspector struct {
	Groups   []Document `json:"groups"`
	Request  *Document  `json:"request,omitempty"`
	Response *Document  `json:"response,omitempty"`
}

func InspectPair(request, response *Message) Inspector {
	result := Inspector{Request: request.JSON(), Response: response.JSON()}
	add := func(d Document) {
		if len(d.Fields) != 0 || d.Kind == "form" && request.Media == formType {
			result.Groups = append(result.Groups, d)
		}
	}
	if request != nil {
		for _, kind := range []string{"query", "form"} {
			d, _ := request.params(kind)
			add(d)
		}
		add(request.cookies(false))
	}
	if response != nil {
		add(response.cookies(true))
	}
	return result
}

// Inspect projects just the requested field family. Binary or unsupported
// text falls back to the retained bytes, never to replacement characters.
func (w Window) Inspect(m *Message, part string, response bool) (Document, int) {
	doc := Document{Kind: part}
	if m == nil {
		doc.Kind, doc.Notice, doc.Incomplete = "missing", "未采集此报文。", true
		return doc, 0
	}
	if m.Partial && len(m.Raw) == 0 && (part == "body" || part == "bytes") {
		doc.Kind, doc.Notice, doc.Incomplete = "missing", "没有保留正文预览。", true
		return doc, 0
	}
	switch part {
	case "query":
		doc, _ = m.params(part)
		doc.Fields = append([]Field{{Kind: "url", Name: "URL", Value: m.URL}}, doc.Fields...)
	case "form":
		doc, _ = m.params(part)
		if m.Media != formType {
			doc.Notice = "此报文不是 URL 编码的表单。"
		}
	case "headers":
		cookies := m.cookies(response)
		var total int
		doc.Fields, total = w.headers(m, cookies.Fields)
		if len(cookies.Fields) != 0 {
			doc.Notice, doc.Incomplete = cookies.Notice, cookies.Incomplete
		}
		return doc, total
	case "body":
		if parsed := m.JSON(); parsed != nil {
			if !parsed.Incomplete {
				doc = *parsed
				break
			}
			doc.Notice = parsed.Notice
		}
		if text, ok := m.text(); ok {
			doc.Kind = "text"
			doc.Fields = []Field{{Kind: "text", Name: "正文", Value: text}}
			break
		}
		doc.Notice = m.Issue + "正文无法按文本读取，已切换到原始字节。"
		doc.Kind = "bytes"
	}
	if (part == "body" || part == "bytes") && m.Partial {
		doc.Incomplete = true
		if doc.Notice == "" {
			doc.Notice = "正文不完整，仅显示已采集部分。"
		}
	}
	if doc.Kind == "bytes" {
		total := (len(m.Raw) + 7) / 8
		start, end := w.bounds(total)
		doc.Fields = make([]Field, 0, end-start)
		for off := start * 8; off < end*8; off += 8 {
			doc.Fields = append(doc.Fields, Field{Kind: "bytes", Name: offsetName(off), Value: *block(m.Raw, off)})
		}
		return doc, total
	}
	total := len(doc.Fields)
	start, end := w.bounds(total)
	doc.Fields = doc.Fields[start:end]
	return doc, total
}

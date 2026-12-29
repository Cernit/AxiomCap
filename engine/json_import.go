package main

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"unicode/utf8"

	"dev.axiomcap/remote"
	"golang.org/x/net/http/httpguts"
)

const (
	jsonSource = "离线 JSON"
	// A 4 GiB capture can grow by a third when encoded as Base64.
	// The phone engine ships only on 64-bit ABIs.
	sessionFileLimit = remote.SessionFileBytes
	lastTimestamp    = 253402300799999 // End of year 9999, in milliseconds.
)

// Version 1 predates the .axcap extension. Older .json files have exactly
// the private archive shape, without a format label or export preferences.
type sessionFile struct {
	Format string
	archiveData
	Export *jsonSharing
}

type jsonSharing struct {
	MaskedHeaders                                bool `json:",omitempty"` // Legacy files only.
	IncludeQuery, IncludeBodies, IncludeComments bool
}

// External IDs identify relationships only inside this file. A child may
// precede its parent, or reference a parent outside a partial export.
type importLink struct {
	id      string
	parent  *importLink
	defined bool
	state   uint8
}

type importLinks struct {
	session string
	ids     map[string]*importLink
}

func (l *importLinks) link(key, id string) *importLink {
	if node := l.ids[key]; node != nil {
		return node
	}
	if id == "" {
		id = uid()
	}
	node := &importLink{id: id}
	l.ids[key] = node
	return node
}

func (l *importLinks) add(x *Exchange, id string, index int) (*importLink, error) {
	if l.ids == nil {
		l.ids, l.session = make(map[string]*importLink), x.Session
	}
	if !validImportID(x.ID) || !validImportID(x.Session) || x.Session != l.session ||
		x.Parent != "" && !validImportID(x.Parent) || l.ids[x.ID] != nil && l.ids[x.ID].defined {
		return nil, fmt.Errorf("第 %d 条记录的标识无效、重复或不属于本次会话", index)
	}
	if err := x.validateJSON(); err != nil {
		return nil, fmt.Errorf("第 %d 条记录%s", index, err)
	}
	node := l.link(x.ID, id)
	node.defined = true
	if x.Parent != "" {
		node.parent = l.link(x.Parent, "")
	}
	return node, nil
}

// Iterative traversal bounds both time and stack usage for long chains.
func (l *importLinks) validate() error {
	for _, start := range l.ids {
		n := start
		for n != nil && n.state == 0 {
			n.state = 1
			n = n.parent
		}
		if n != nil && n.state == 1 {
			return errors.New("会话中存在循环重放关系")
		}
		for n = start; n != nil && n.state == 1; n = n.parent {
			n.state = 2
		}
	}
	return nil
}

func (b *sessionImport) parseJSON(in *archiveInput) error {
	var format string
	var version int
	var links importLinks
	err := in.fields('{', func(key string) error {
		switch strings.ToLower(key) {
		case "format":
			return in.metadata(&format)
		case "version":
			return in.metadata(&version)
		case "export":
			return in.metadata(&b.Export)
		case "moments":
			return in.metadata(&b.marks)
		case "rows":
			return in.fields('[', func(string) error { return b.jsonRow(in, &links) })
		default:
			return in.metadata(nil)
		}
	})
	if err != nil {
		return err
	}
	if format != "" && format != "AxiomCap" || version == 0 || b.Count == 0 {
		return errors.New("请选择 AxiomCap 导出的 .axcap 或 .json 会话文件。HAR 文件请切换到 HAR 1.2")
	}
	if version != 1 {
		return fmt.Errorf("不支持的 AxiomCap 会话版本 %d", version)
	}
	if err := validateMoments(b.marks); err != nil {
		return err
	}
	for i := range b.marks {
		b.marks[i].ID = uid()
	}
	return links.validate()
}

func (b *sessionImport) jsonRow(in *archiveInput, links *importLinks) error {
	id := uid()
	var request, response importedBody
	err := in.entry(false, func(side string, text io.Reader) error {
		body, err := b.readBody(id, side, decodeBody(text))
		var corrupt base64.CorruptInputError
		if errors.As(err, &corrupt) || err == io.ErrUnexpectedEOF {
			return fmt.Errorf("第 %d 条记录正文的 Base64 无效", b.Count+1)
		}
		if side == "req" {
			request = body
		} else {
			response = body
		}
		return err
	})
	if err != nil {
		return err
	}
	var x Exchange
	if checkJSON(in.raw, 1024) != nil || json.Unmarshal(in.raw, &x) != nil {
		return fmt.Errorf("第 %d 条记录的 JSON 无效", b.Count+1)
	}
	node, err := links.add(&x, id, b.Count+1)
	if err != nil {
		return err
	}
	// A forward reference may have allocated the final ID before this
	// record was seen. Neither filename is ever taken from the input.
	for side, data := range map[string]importedBody{"req": request, "res": response} {
		if data.preview == nil {
			continue
		}
		m := x.Request
		if side == "res" {
			m = x.Response
		}
		if m == nil {
			return errArchiveJSON
		}
		m.Body = data.preview
		if data.size > bodyLimit {
			if b.root == "" {
				return errReadScope
			}
			m.Size = max(m.Size, int64(data.size))
			if w := b.writer; w != nil && id != node.id {
				if err := os.Rename(filepath.Join(w.dir, id+"."+side), filepath.Join(w.dir, node.id+"."+side)); err != nil {
					return err
				}
			}
		}
	}
	x.prepareJSON(request.size, response.size)
	x.ID, x.Session = node.id, b.session
	if node.parent != nil {
		x.Parent = node.parent.id
	}
	if x.Method != "" {
		b.HTTP++
	}
	if x.Partial {
		b.Partial++
	}
	if x.Comment != "" {
		b.Comments++
	}
	if x.RequestAction == "修改放行" || x.ResponseAction == "修改放行" {
		b.Modified++
	}
	b.Messages += len(x.Messages)
	return b.add(x)
}

func validateMoments(marks []moment) error {
	if len(marks) > maxMoments {
		return errors.New("会话时间标记超过 128 个")
	}
	for _, m := range marks {
		if m.At < 0 || m.At > lastTimestamp || strings.TrimSpace(m.Label) == "" ||
			utf8.RuneCountInString(m.Label) > 60 || strings.ContainsAny(m.Label, "\r\n\x00") {
			return errors.New("会话时间标记无效")
		}
	}
	return nil
}

func validImportID(id string) bool {
	return strings.TrimSpace(id) != "" && len(id) <= 128 && !strings.ContainsAny(id, "\r\n\x00")
}

func (x *Exchange) validateJSON() error {
	if x.At < 0 || x.At > lastTimestamp || x.Protocol == "" || x.Port < 0 || x.Port > 65535 ||
		x.Duration < 0 || x.Duration > lastTimestamp || x.WaitMs < 0 || x.WaitMs > lastTimestamp ||
		x.PreparationMs < 0 || x.PreparationMs > lastTimestamp || x.UpstreamMs < 0 || x.UpstreamMs > lastTimestamp || x.Size < -1 ||
		!validHighlight(x.Highlight) || utf8.RuneCountInString(x.Comment) > 500 {
		return errors.New("的协议、时间或标注无效")
	}
	if len(x.Messages) > 64 || x.MessageCount < 0 || x.MessageCount > 1<<31-1 ||
		len(x.Findings) > maxFindings || len(x.Hits) > 256 || len(x.ScriptRuns) > 256 {
		return errors.New("的消息、规则或检查项过多")
	}
	// Summary metadata crosses JNI in one snapshot and much of it is not
	// included in Exchange.weight. Bound it independently of body bytes.
	summary := x.Summary
	summary.Path, summary.Origin, summary.ResponseType = "", "", ""
	summary.Findings, summary.ScriptRuns = nil, nil
	if data, err := json.Marshal(summary); err != nil || len(data) > 16<<10 {
		return errors.New("的摘要过大")
	}
	if x.Request == nil && (x.Sent != nil || x.Method != "") {
		return errors.New("缺少原始请求")
	}
	if x.DNS != nil && len(x.DNS.Answers) > 1024 {
		return errors.New("的 DNS 应答过多")
	}
	for _, m := range []*Message{x.Request, x.Sent, x.Response, x.Delivered} {
		if m == nil {
			continue
		}
		// Original strings are validated separately by readBody. Every
		// inline body, including byte arrays, must fit in a preview frame.
		if len(m.Body) > bodyLimit || m.Size < -1 || len(m.URL) > 64<<10 || len(m.Method) > 1024 ||
			!validJSONHeaders(m.Headers) || !validJSONHeaders(m.Trailers) {
			return errors.New("的报文无效或正文超过存储上限")
		}
	}
	for i := range x.Messages {
		m := &x.Messages[i]
		if m.At < 0 || m.At > lastTimestamp || m.Size < 0 || len(m.Body) > bodyLimit {
			return errors.New("的长连接消息无效")
		}
	}
	return nil
}

func (x *Exchange) prepareJSON(request, response int) {
	for _, m := range []*Message{x.Request, x.Sent, x.Response, x.Delivered} {
		if m == nil {
			continue
		}
		size := len(m.Body)
		switch m {
		case x.Request:
			size = max(size, request)
		case x.Response:
			size = max(size, response)
		}
		m.Partial = m.Partial || m.Size > int64(size)
	}
	for i := range x.Messages {
		x.Messages[i].CloseInfo = ""
	}
	x.MessageCount = max(x.MessageCount, len(x.Messages))
	x.Partial = x.Partial || x.incomplete()
	if x.Source == "离线明文" {
		x.TimingMissing = true
	}
	if x.Source != jsonSource {
		x.OriginalSource = x.Source
	}
	x.Source, x.ReadOnly, x.CanReplay = jsonSource, true, false
	x.RepeaterID, x.RepeaterTemporary = "", false
	x.Ticket, x.Deadline = "", 0
	if x.Scan == "pending" {
		x.Scan = "skipped"
	}
	switch x.State {
	case "等待请求", "等待响应", "等待上游", "发送中", "连接中", "已连接", "传输中", "模拟延迟":
		x.State, x.Partial = "导出时未完成", true
	}
}

func validJSONHeaders(fields http.Header) bool {
	if len(fields) > 1024 {
		return false
	}
	for name, values := range fields {
		if len(values) > 1024 || !httpguts.ValidHeaderFieldName(name) {
			return false
		}
		for _, value := range values {
			if !httpguts.ValidHeaderFieldValue(value) {
				return false
			}
		}
	}
	return true
}

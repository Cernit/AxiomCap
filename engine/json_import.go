package main

import (
	"cmp"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"slices"
	"strings"
	"unicode/utf8"

	"golang.org/x/net/http/httpguts"
)

const (
	jsonSource = "离线 JSON"
	// The 16 MiB retained-content budget does not include Base64 overhead,
	// JSON syntax or the metadata needed to describe the captured exchanges.
	sessionFileLimit = 32 << 20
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

type jsonReport struct {
	importReport
	HTTP, Messages, Modified, MomentCount int
	Export                                *jsonSharing `json:",omitempty"`
	Moments                               []moment     `json:",omitempty"`
}

func (e *Engine) importJSON(cmd command) (jsonReport, error) {
	var report jsonReport
	data, err := report.readFile(cmd, "AxiomCap JSON", sessionFileLimit)
	if err != nil {
		return report, err
	}
	var file sessionFile
	if checkJSON(data, 1024) != nil || json.Unmarshal(data, &file) != nil ||
		(file.Format != "" && file.Format != "AxiomCap") || file.Version == 0 {
		return report, errors.New("请选择 AxiomCap 导出的 .axcap 或 .json 会话文件。HAR 文件请切换到 HAR 1.2")
	}
	if err := file.validateSession(); err != nil {
		return report, err
	}
	for i := range file.Moments {
		file.Moments[i].ID = uid()
	}

	// External files never have authority over local sessions, record IDs,
	// pending tickets, replay eligibility or background checks. A selection
	// may include replays without their parent. Keep their shared ancestry
	// under a fresh, unresolved ID, never a reference to a local record.
	session := uid()
	ids := make(map[string]string, len(file.Rows))
	for i := range file.Rows {
		ids[file.Rows[i].ID] = uid()
	}
	hosts := make(map[string]struct{})
	for i := range file.Rows {
		x := &file.Rows[i]
		x.prepareJSON()
		x.ID, x.Session = ids[x.ID], session
		if x.Parent != "" {
			if ids[x.Parent] == "" {
				ids[x.Parent] = uid()
			}
			x.Parent = ids[x.Parent]
		}
		if x.Host != "" {
			hosts[x.Host] = struct{}{}
		}
		if x.Method != "" {
			report.HTTP++
		}
		if x.Partial {
			report.Partial++
		}
		if x.Comment != "" {
			report.Comments++
		}
		if x.RequestAction == "修改放行" || x.ResponseAction == "修改放行" {
			report.Modified++
		}
		report.Messages += len(x.Messages)
	}
	report.Hosts, report.MomentCount, report.Export = len(hosts), len(file.Moments), file.Export
	slices.SortStableFunc(file.Rows, func(a, b Exchange) int { return cmp.Compare(a.At, b.At) })
	err = e.applyImport(cmd.Path, &report.importReport, file.Rows, file.Moments, cmd.Op == "importJSON", cmd.JSON.importConfirmation, cmd.importPeer)
	if err == nil && report.Session != "" {
		report.Moments = file.Moments
	}
	return report, err
}

// Check both directions against the same schema. A selected replay may
// have an absent parent. A cycle cannot represent a captured replay chain.
func (file *archiveData) validateSession() error {
	if file.Version != 1 {
		return fmt.Errorf("不支持的 AxiomCap 会话版本 %d", file.Version)
	}
	if len(file.Rows) == 0 || len(file.Rows) > rowLimit {
		return errors.New("AxiomCap 会话应包含 1 至 500 条记录，请检查文件或分批导出")
	}
	if len(file.Moments) > maxMoments {
		return errors.New("会话时间标记超过 128 个")
	}
	for _, m := range file.Moments {
		if m.At < 0 || m.At > lastTimestamp || strings.TrimSpace(m.Label) == "" ||
			utf8.RuneCountInString(m.Label) > 60 || strings.ContainsAny(m.Label, "\r\n\x00") {
			return errors.New("会话时间标记无效")
		}
	}

	parents := make(map[string]string, len(file.Rows))
	for i := range file.Rows {
		x := &file.Rows[i]
		_, duplicate := parents[x.ID]
		if !validImportID(x.ID) || !validImportID(x.Session) || x.Session != file.Rows[0].Session ||
			duplicate || x.Parent != "" && !validImportID(x.Parent) {
			return fmt.Errorf("第 %d 条记录的标识无效、重复或不属于本次会话", i+1)
		}
		if err := x.validateJSON(); err != nil {
			return fmt.Errorf("第 %d 条记录%s", i+1, err)
		}
		parents[x.ID] = x.Parent
	}
	visited := make(map[string]string, len(parents))
	for start := range parents {
		for id := start; id != ""; id = parents[id] {
			if visited[id] == start {
				return errors.New("会话中存在循环重放关系")
			}
			if visited[id] != "" {
				break
			}
			visited[id] = start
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
		if len(m.Body) > bodyLimit || m.Size < -1 || len(m.URL) > 64<<10 || len(m.Method) > 1024 ||
			!validJSONHeaders(m.Headers) || !validJSONHeaders(m.Trailers) {
			return errors.New("的报文无效或单侧正文超过 64 KiB")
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

func (x *Exchange) prepareJSON() {
	for _, m := range []*Message{x.Request, x.Sent, x.Response, x.Delivered} {
		if m != nil && m.Size > int64(len(m.Body)) {
			m.Partial = true
		}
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

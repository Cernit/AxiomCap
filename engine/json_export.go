package main

import (
	"encoding/json"
	"errors"
	"strings"
)

type jsonExportReport struct {
	Digest                                 string
	Bytes, Count, Partial, Comments, Marks int
	ExceedsImportLimits                    bool `json:",omitempty"`
}

func (e *Engine) exportJSON(cmd command) (any, error) {
	if cmd.isHistory() || cmd.Op == "exportJSON" && cmd.FD > 0 {
		return e.exportHistoryJSON(cmd)
	}
	o := cmd.JSON
	source, err := e.exportSource(cmd, o)
	if err != nil {
		return nil, err
	}
	if len(source.Rows) == 0 {
		return nil, errors.New("没有可导出的记录")
	}
	if len(source.Rows) > rowLimit {
		return nil, errors.New("会话超过 500 条记录，请在列表中分批导出")
	}
	report := jsonExportReport{Count: len(source.Rows), Marks: len(source.Moments)}
	if !o.IncludeComments {
		source.Moments = nil
	}
	weight := 0
	for i := range source.Rows {
		x := &source.Rows[i]
		o.shareExchange(x, &report)
		weight += x.weight()
	}
	if weight > byteLimit {
		return nil, errors.New("记录内容超过 16 MiB，请关闭正文或分批导出")
	}
	if err := source.validateSession(); err != nil {
		return nil, err
	}
	data, err := json.Marshal(sessionFile{
		Format:      "AxiomCap",
		archiveData: source,
		Export:      o.sharing(),
	})
	if err != nil {
		return nil, err
	}
	if len(data) > sessionFileLimit {
		return nil, errors.New("JSON 超过 32 MiB，请关闭正文或分批导出")
	}
	report.Bytes, report.Digest = len(data), fileDigest(data)
	if cmd.Op == "previewJSON" {
		if cmd.exportSink != nil {
			_, err := cmd.exportSink.Write(data)
			return report, err
		}
		return report, nil
	}
	if o.Digest != report.Digest {
		return nil, errors.New("记录已变化，请重新预览后再导出")
	}
	return json.RawMessage(data), nil
}

func (o fileOptions) shareMessage(original *Message) *Message {
	if original == nil {
		return nil
	}
	m := *original
	if !o.IncludeQuery {
		m.URL, _, _ = strings.Cut(m.URL, "?")
	}
	if !o.IncludeBodies && len(m.Body) > 0 {
		m.Body, m.Partial = nil, true
	}
	return &m
}

func (o fileOptions) sharing() *jsonSharing {
	return &jsonSharing{
		IncludeQuery:    o.IncludeQuery,
		IncludeBodies:   o.IncludeBodies,
		IncludeComments: o.IncludeComments,
	}
}

// Apply identical sharing choices to a memory snapshot and each disk row.
func (o fileOptions) shareExchange(x *Exchange, report *jsonExportReport) {
	if x.Comment != "" {
		report.Comments++
		if !o.IncludeComments {
			x.Comment = ""
		}
	}
	if !o.IncludeQuery {
		x.Path, _, _ = strings.Cut(x.Path, "?")
	}
	if !o.IncludeBodies {
		x.Partial = x.Partial || len(x.Messages) > 0 || x.DNS != nil
		x.DNS, x.Messages = nil, nil
	}
	x.Ticket, x.Deadline = "", 0
	x.Request = o.shareMessage(x.Request)
	x.Sent = o.shareMessage(x.Sent)
	x.Response = o.shareMessage(x.Response)
	x.Delivered = o.shareMessage(x.Delivered)
	x.describeHistory()
	x.Partial = x.Partial || x.incomplete()
	if x.Partial {
		report.Partial++
	}
}

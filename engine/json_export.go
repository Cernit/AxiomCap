package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"strings"
)

func (o exportRequest) writeJSON(out io.Writer, s exportSource, report *exportReport) error {
	report.Marks = len(s.marks)
	w := bufio.NewWriterSize(out, 64<<10)
	sharing, err := json.Marshal(jsonSharing{
		IncludeQuery: o.Query, IncludeBodies: o.Bodies, IncludeComments: o.Comments,
	})
	if err != nil {
		return err
	}
	if _, err := fmt.Fprintf(w, `{"Format":"AxiomCap","Export":%s,"Version":1,"Rows":[`, sharing); err != nil {
		return err
	}
	enc := json.NewEncoder(w)
	enc.SetEscapeHTML(false)
	weight := 0
	err = s.walk(o.Bodies, func(x *Exchange) error {
		report.Count++
		o.shareExchange(x, report)
		// Full disk archives may be bigger than a portable import. Warn in
		// the preview instead of silently clipping bodies or dropping rows.
		weight += x.weight()
		if weight > byteLimit || report.Count > rowLimit ||
			x.Request != nil && len(x.Request.Body) > bodyLimit ||
			x.Response != nil && len(x.Response.Body) > bodyLimit {
			report.ExceedsImportLimits = true
		}
		if report.Count > 1 {
			if err := w.WriteByte(','); err != nil {
				return err
			}
		}
		return enc.Encode(x)
	})
	if err != nil {
		return err
	}
	if report.Count == 0 {
		return errors.New("没有可导出的记录")
	}
	// Working sets must round-trip through the portable importer. Validate
	// the shared rows while the output is still private to the preview or
	// staged commit. Saved recordings may legitimately exceed these limits.
	if s.history == nil {
		if weight > byteLimit {
			return errors.New("记录内容超过 16 MiB，请关闭正文或分批导出")
		}
		file := archiveData{Version: 1, Rows: s.rows}
		if err := file.validateSession(); err != nil {
			return err
		}
	}
	if err := w.WriteByte(']'); err != nil {
		return err
	}
	if o.Comments && len(s.marks) > 0 {
		raw, err := json.Marshal(s.marks)
		if err != nil {
			return err
		}
		if _, err := fmt.Fprintf(w, `,"Moments":%s`, raw); err != nil {
			return err
		}
	}
	if err := w.WriteByte('}'); err != nil {
		return err
	}
	return w.Flush()
}

func (o exportRequest) shareMessage(original *Message) *Message {
	if original == nil {
		return nil
	}
	m := *original
	if !o.Query {
		m.URL, _, _ = strings.Cut(m.URL, "?")
	}
	if !o.Bodies && len(m.Body) > 0 {
		m.Body, m.Partial = nil, true
	}
	return &m
}

// Apply identical sharing choices to a memory snapshot and each disk row.
func (o exportRequest) shareExchange(x *Exchange, report *exportReport) {
	if x.Comment != "" {
		report.Comments++
		if !o.Comments {
			x.Comment = ""
		}
	}
	if !o.Query {
		x.Path, _, _ = strings.Cut(x.Path, "?")
	}
	if !o.Bodies {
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

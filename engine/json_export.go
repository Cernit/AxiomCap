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
	var links importLinks
	// Inspect suffix lengths first. Large original bodies are written
	// through a streaming Base64 encoder after the metadata is known.
	err = s.walk(func(x *Exchange) error {
		report.Count++
		// Older response-only frames can lack a protocol or the original
		// request. Preserve the available facts and mark omissions explicitly.
		if x.Protocol == "" {
			x.Protocol = "未知"
		}
		if x.Request == nil && x.Method != "" && x.Response != nil && x.Sent == nil {
			x.Request = &Message{Method: x.Method, Partial: true}
		}
		o.shareExchange(x, report)
		if report.Count > maxFrames {
			return errors.New("超过 150000 条记录，请分批导出")
		}
		if _, err := links.add(x, x.ID, report.Count); err != nil {
			return err
		}
		if report.Count > 1 {
			if err := w.WriteByte(','); err != nil {
				return err
			}
		}
		if o.Bodies && s.history != nil && x.hasLargeBody() {
			return s.history.writeLargeJSON(w, x)
		}
		return enc.Encode(x)
	})
	if err != nil {
		return err
	}
	if report.Count == 0 {
		return errors.New("没有可导出的记录")
	}
	if err := links.validate(); err != nil {
		return err
	}
	if err := w.WriteByte(']'); err != nil {
		return err
	}
	if o.Comments && len(s.marks) > 0 {
		if err := validateMoments(s.marks); err != nil {
			return err
		}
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

func (r *recordingView) writeLargeJSON(w *bufio.Writer, x *Exchange) error {
	if err := writeObjectPrefix(w, struct {
		*Exchange
		Request, Response *Message `json:",omitempty"`
	}{Exchange: x}); err != nil {
		return err
	}
	for _, original := range []struct {
		key, side string
		m         *Message
	}{{"Request", "req", x.Request}, {"Response", "res", x.Response}} {
		if _, err := fmt.Fprintf(w, `,"%s":`, original.key); err != nil {
			return err
		}
		m := original.m
		if m == nil || m.Size <= bodyLimit || len(m.Body) != bodyLimit {
			enc := json.NewEncoder(w)
			enc.SetEscapeHTML(false)
			if err := enc.Encode(m); err != nil {
				return err
			}
			continue
		}
		if err := writeObjectPrefix(w, struct {
			*Message
			Body []byte `json:",omitempty"`
		}{Message: m}); err != nil {
			return err
		}
		if _, err := w.WriteString(`,"Body":"`); err != nil {
			return err
		}
		if err := r.encodeBody(w, x.ID, original.side, m); err != nil {
			return err
		}
		if _, err := w.WriteString(`"}`); err != nil {
			return err
		}
	}
	return w.WriteByte('}')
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

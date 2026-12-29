package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"io"
	"unicode/utf8"
)

type bodyQuery struct {
	recordLookup
	Direction string `json:"direction"`
	Actual    bool   `json:"actual,omitempty"`
	Offset    int    `json:"offset,omitempty"`
	Limit     int    `json:"limit,omitempty"`
	Encoding  string `json:"encoding,omitempty"`
}

type bodyPage struct {
	recordLookup
	Message    string `json:"message"`
	Offset     int    `json:"offset"`
	Bytes      int    `json:"bytes"`
	Next       *int   `json:"nextOffset,omitempty"`
	Retained   int    `json:"retainedBytes"`
	Size       int64  `json:"size"`
	Partial    bool   `json:"partial"`
	Incomplete bool   `json:"incomplete"`
	Decoded    bool   `json:"decoded"`
	Encoding   string `json:"encoding"`
	Data       string `json:"data"`
}

// A live suffix can grow independently of traffic. Pin its byte boundary
// to the complete chunks ahead of the same checkpoint as the record.
func (r *recordingView) readBody(id, side string, m *Message, offset, limit int, w io.Writer) (int, error) {
	if r.live == nil {
		return r.recordStore.readBody(id, side, m, offset, limit, w)
	}
	key := id + "." + side
	p, streaming := r.live.streams[key]
	if streaming {
		view := *m
		view.Size = min(view.Size, p.received)
		m = &view
	}
	n, err := r.recordStore.readBodyAt(id, side, m, offset, limit, w, r.live.tails[key])
	if err != nil {
		return 0, err
	}
	return p.writePending(w, n, offset, limit)
}

func (r *recordingView) lookup(id string) (Exchange, error) {
	pos, err := r.index.locate(id)
	if err != nil {
		return Exchange{}, errReadMissing
	}
	x, err := r.exchangeAt(pos)
	if err != nil || x.ID != id {
		return Exchange{}, errReadDamaged
	}
	return x, nil
}

// For captured traffic Partial may refer only to the in-memory preview.
// In imported files it also records omissions declared by the producer.
func (x *Exchange) retainedPartial(m *Message, retained int) bool {
	return int64(retained) < m.Size || m.Partial &&
		(retained <= len(m.Body) || x.Source == jsonSource || x.Source == harSource ||
			x.State != "已完成" && x.State != "已修改")
}

func (c readClient) body(ctx context.Context, q bodyQuery) (bodyPage, error) {
	var out bodyPage
	if q.Version == "" || q.Direction != "request" && q.Direction != "response" ||
		q.Offset < 0 || q.Offset > maxStoredBody || q.Limit < 0 || q.Limit > bodyLimit ||
		q.Encoding != "" && q.Encoding != "base64" && q.Encoding != "utf8" {
		return out, errReadInvalid
	}
	if q.Ref.InstanceID != c.e.reads.instance || !c.visible(q.Ref.SessionID) || q.Ref.RecordID == "" {
		return out, errReadMissing
	}
	if q.Limit == 0 {
		q.Limit = bodyLimit
	}
	if err := c.e.reads.acquire(ctx); err != nil {
		return out, err
	}
	defer c.e.reads.release()
	var x Exchange
	var history *recordingView
	var err error
	if q.Source == workingSet {
		x, _, out.Incomplete, err = c.messageRows(ctx, messageQueryOptions{Source: q.Source, Version: q.Version}, q.Ref, q.Ref)
	} else {
		history, err = c.openHistoryView(ctx, q.Ref.SessionID, q.Source, q.Version, "")
		if err != nil {
			return out, err
		}
		defer history.close()
		if history.version != q.Version {
			return out, errReadRevision
		}
		out.Incomplete = history.coverage().Incomplete
		x, err = history.lookup(q.Ref.RecordID)
	}
	if err != nil {
		return out, err
	}
	key, m := x.message(q.Direction == "response", q.Actual)
	if m == nil {
		return out, errReadMissing
	}
	out.recordLookup, out.Message, out.Offset, out.Size, out.Decoded = q.recordLookup, key, q.Offset, m.Size, m.Decoded
	data := m.Body
	out.Retained = len(data)
	// Sent/Delivered are independent messages. They must never inherit
	// an original body's suffix, even when lengths happen to agree.
	if history != nil && (key == "Request" || key == "Response") {
		side := "req"
		if key == "Response" {
			side = "res"
		}
		var buf bytes.Buffer
		out.Retained, err = history.readBody(x.ID, side, m, q.Offset, q.Limit, &buf)
		if err != nil {
			return bodyPage{}, errReadDamaged
		}
		data = buf.Bytes()
	} else {
		data = data[min(len(data), q.Offset):min(len(data), q.Offset+q.Limit)]
	}
	if q.Offset > out.Retained {
		return bodyPage{}, errReadInvalid
	}
	if history != nil {
		if err := history.check(ctx); err != nil {
			return bodyPage{}, err
		}
	}
	out.Partial = x.retainedPartial(m, out.Retained)
	out.Incomplete = out.Incomplete || out.Partial
	out.Encoding = "base64"
	if q.Encoding == "utf8" {
		// A page can end inside a UTF-8 code point. Back up at most
		// three bytes. Binary content falls back to lossless Base64.
		text := data
		if q.Offset+len(data) < out.Retained {
			for n := len(data) - 1; n >= max(0, len(data)-utf8.UTFMax+1); n-- {
				if utf8.RuneStart(data[n]) {
					if !utf8.FullRune(data[n:]) {
						text = data[:n]
					}
					break
				}
			}
		}
		if (len(text) > 0 || len(data) == 0) && utf8.Valid(text) {
			data, out.Encoding, out.Data = text, "utf8", string(text)
		}
	}
	if out.Encoding == "base64" {
		out.Data = base64.StdEncoding.EncodeToString(data)
	}
	out.Bytes = len(data)
	if next := q.Offset + len(data); next < out.Retained {
		out.Next = &next
	}
	return out, ctx.Err()
}

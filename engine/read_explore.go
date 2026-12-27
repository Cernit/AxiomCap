package main

import (
	"cmp"
	"context"
	"net"
	"regexp"
	"strconv"
	"strings"

	"dev.axiomcap/engine/internal/inspect"
)

// Local, display-only projection. The Android view joins its existing
// summaries by ID and RowVersion. It never sends a body to build the index.
// A comparison can read a closed session without loading it into e.rows.
type exploreQuery struct {
	Session string           `json:"sessionId"`
	Rows    map[string]int64 `json:"rows,omitempty"`
	Archive bool             `json:"archive,omitempty"`
}

type exploreReport struct {
	Rows                        []exploreRow
	Total, Missing, Connections int
	Limited                     bool
}

type exploreRow struct {
	ID, Origin, Method, Path, Protocol string
	Pattern                            string `json:",omitempty"`
	At                                 int64
	Offset                             int64            `json:",omitempty"`
	Code                               int              `json:",omitempty"`
	GRPC                               string           `json:",omitempty"`
	Partial                            bool             `json:",omitempty"`
	Fields                             []exploreField   `json:",omitempty"`
	Messages                           []exploreMessage `json:",omitempty"`
}

type exploreMessage struct {
	Index    int
	At       int64
	Kind     string
	Outgoing bool
	Fields   []exploreField `json:",omitempty"`
}

type exploreField struct {
	Name, Source, Kind string
	Value              string `json:",omitempty"`
	Response           bool   `json:",omitempty"`
	Hidden             bool   `json:",omitempty"`
}

const (
	exploreMaxFields   = 8192
	exploreMaxMessages = 2048
	exploreMaxText     = 1 << 20
)

type explorer struct {
	exploreReport
	schema                 *protoSchema
	fields, messages, text int
}

func (c readClient) explore(ctx context.Context, q exploreQuery) (exploreReport, error) {
	if !c.local || q.Session == "" || q.Archive == (q.Rows != nil) || len(q.Rows) > rowLimit {
		return exploreReport{}, errReadInvalid
	}
	if err := c.e.reads.acquire(ctx); err != nil {
		return exploreReport{}, err
	}
	defer c.e.reads.release()
	b := explorer{schema: c.e.schemas.active.Load()}
	if q.Archive {
		r, err := c.openRecording(ctx, q.Session)
		if err != nil {
			return exploreReport{}, err
		}
		defer r.f.Close()
		b.Total = len(r.index.order)
		b.Limited = r.index.partial || r.meta.Missed > 0 || b.Total > rowLimit
		used := 0
		for i := b.Total - 1; i >= max(0, b.Total-rowLimit); i-- {
			if err := ctx.Err(); err != nil {
				return exploreReport{}, err
			}
			offset := r.index.order[i]
			x, err := r.exchange(r.f, offset)
			if err != nil {
				b.Missing++
				continue
			}
			used += x.weight()
			if used > byteLimit {
				b.Limited = true
				break
			}
			b.add(&x, offset)
		}
		if err := r.check(ctx); err != nil {
			return exploreReport{}, err
		}
	} else {
		// Every published exchange and message tail is immutable. Copy
		// references under the capture lock and do all decoding outside it.
		rows := make([]Exchange, 0, len(q.Rows))
		c.e.mu.Lock()
		for i := len(c.e.order) - 1; i >= 0; i-- {
			id := c.e.order[i]
			if v := q.Rows[id]; v > 0 {
				if x := c.e.rows[id]; x.Session == q.Session && x.changedAt == v {
					rows = append(rows, x)
				}
			}
		}
		c.e.mu.Unlock()
		b.Total, b.Missing = len(q.Rows), len(q.Rows)-len(rows)
		for i := range rows {
			if err := ctx.Err(); err != nil {
				return exploreReport{}, err
			}
			b.add(&rows[i], 0)
		}
	}
	if c.e.schemas.active.Load() != b.schema {
		return exploreReport{}, errReadRevision
	}
	return b.exploreReport, ctx.Err()
}

func exploreProtocol(x *Exchange) string {
	if protocol := streamProtocol(x); protocol != "" {
		return protocol
	}
	switch x.Application {
	case "gRPC", "gRPC-Web", "Connect":
		return "gRPC"
	}
	media := x.ResponseType
	if strings.HasPrefix(media, "image/") || strings.HasPrefix(media, "font/") ||
		strings.HasPrefix(media, "audio/") || strings.HasPrefix(media, "video/") {
		return "static"
	}
	switch media {
	case "text/css", "text/javascript", "application/javascript", "application/wasm":
		return "static"
	}
	return "HTTP"
}

// Only complete decimal segments or UUIDs become path parameters. Never
// decode the escaped path or collapse consecutive/trailing slashes.
var variableSegment = regexp.MustCompile(`^(?:[0-9]{1,32}|(?i:[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}))$`)

func (b *explorer) path(r *exploreRow) {
	if strings.Contains(r.Path, "{id}") || strings.Count(r.Path, "/") > 128 {
		return
	}
	parts := strings.Split(r.Path, "/")
	dynamic := 0
	for i, part := range parts {
		if !variableSegment.MatchString(part) {
			continue
		}
		dynamic++
		name := "id"
		if dynamic > 1 {
			name += "#" + strconv.Itoa(dynamic)
		}
		b.field(r, &r.Fields, exploreField{Name: name, Source: "Path", Kind: "string", Value: part})
		parts[i] = "{id}"
	}
	if dynamic != 0 {
		r.Pattern = strings.Join(parts, "/")
	}
}

func (b *explorer) add(x *Exchange, offset int64) {
	if x.Origin == "" || x.ResponseType == "" {
		x.describeHistory()
	}
	path, _, _ := strings.Cut(x.Path, "?")
	r := exploreRow{ID: x.ID, At: x.At, Offset: offset, Method: x.Method, Path: path, Origin: x.Origin,
		Protocol: exploreProtocol(x), Code: x.Code, GRPC: x.GRPCStatus, Partial: x.Partial}
	if r.Protocol == "MQTT" {
		r.Origin = "mqtt://" + net.JoinHostPort(cmp.Or(x.Host, x.IP), strconv.Itoa(x.Port))
		r.Method, r.Path = "MQTT", "/"
	} else if r.Origin == "" || r.Method == "" {
		b.Connections++
		return
	}
	if r.Path == "" {
		r.Path = "/"
	}
	if len(r.Method)+len(r.Origin)+len(r.Path) > 4096 {
		b.Missing++
		return
	}
	if r.Code == 0 {
		r.Code = x.DeliveredCode
	}
	b.path(&r)
	for _, response := range []bool{false, true} {
		_, m := x.message(response, false)
		if m != nil {
			b.message(&r, x, m.retainedPreview(), response)
		}
	}
	if len(x.Messages) < x.MessageCount {
		r.Partial = true
	}
	start := max(0, len(x.Messages)-(exploreMaxMessages-b.messages))
	if start > 0 {
		b.Limited, r.Partial = true, true
	}
	for i := start; i < len(x.Messages); i++ {
		m := x.Messages[i]
		event := exploreMessage{Index: x.MessageCount - len(x.Messages) + i + 1, At: m.At, Kind: clipMessage(m.Kind, 40), Outgoing: m.Outgoing}
		if m.Partial || m.Encoding != "" || m.Size > int64(len(m.Body)) || len(m.Body) > bodyLimit {
			r.Partial = true
		} else if b.room() {
			b.docs(&r, &event.Fields, (&inspect.Message{Raw: m.Body}).Index(false), !m.Outgoing, "JSON")
		} else {
			r.Partial, b.Limited = true, true
		}
		b.messages++
		r.Messages = append(r.Messages, event)
	}
	b.Rows = append(b.Rows, r)
}

func (b *explorer) room() bool {
	return b.fields < exploreMaxFields && b.text < exploreMaxText
}

var compactField = strings.NewReplacer("-", "", "_", "", " ", "")

// Aggregate views intentionally do not copy headers, cookies, raw
// parameter spellings, or likely credential values. Do not create an
// equality link for a truncated value, placeholder, or missing value.
func privateField(name string) bool {
	key := strings.ToLower(compactField.Replace(name))
	for _, term := range []string{"authorization", "cookie", "password", "passwd", "secret", "token", "apikey", "sessionid", "credential", "signature", "privatekey"} {
		if strings.Contains(key, term) {
			return true
		}
	}
	for _, part := range strings.FieldsFunc(key, func(r rune) bool { return strings.ContainsRune(".[]\"#", r) }) {
		if part == "pwd" || part == "auth" || part == "sid" {
			return true
		}
	}
	return false
}

func (b *explorer) field(r *exploreRow, into *[]exploreField, f exploreField) {
	if !b.room() {
		b.Limited, r.Partial = true, true
		return
	}
	if len(f.Name) > 256 {
		r.Partial = true
		return
	}
	if privateField(f.Name) || len(f.Value) > 256 {
		f.Hidden, f.Value = true, ""
	}
	b.fields++
	b.text += len(f.Name) + len(f.Value)
	*into = append(*into, f)
}

func (b *explorer) docs(r *exploreRow, into *[]exploreField, docs []inspect.Document, response bool, bodySource string) {
	for _, doc := range docs {
		r.Partial = r.Partial || doc.Incomplete
		source := bodySource
		switch doc.Kind {
		case "query":
			source = "Query"
		case "form":
			source = "Form"
		}
		for _, f := range doc.Fields {
			kind := f.Kind
			if kind == "query" || kind == "form" {
				kind = "string"
				if f.Flag {
					kind = "flag"
				}
			}
			b.field(r, into, exploreField{Name: f.Name, Value: f.Value, Kind: kind, Response: response, Source: source})
		}
	}
}

func (b *explorer) message(r *exploreRow, x *Exchange, m *Message, response bool) {
	if !b.room() {
		b.Limited, r.Partial = true, true
		return
	}
	r.Partial = r.Partial || m.Partial
	headers := canonicalHeaders(m.Headers)
	application := httpApplication(headers)
	if application != "gRPC" && application != "gRPC-Web" && application != "Protobuf" &&
		!strings.HasPrefix(mediaTypeOf(headers), "application/connect+") {
		msg := inspectionMessage(m, "inspector")
		r.Partial = r.Partial || msg.Issue != ""
		b.docs(r, &r.Fields, msg.Index(!response), response, "JSON")
		return
	}
	if !response {
		b.docs(r, &r.Fields, (&inspect.Message{URL: m.URL}).Index(true), false, "JSON")
	}
	if m.Partial || len(m.Body) == 0 {
		return
	}
	preview := bodyPreview(m)
	r.Partial = r.Partial || preview.Notice != ""
	frames := preview.Frames
	if application == "Protobuf" {
		data := preview.Body
		if data == nil {
			data = m.Body
		}
		frames = []rpcFrame{{Kind: "消息", Protobuf: true, Body: data}}
	}
	for _, frame := range frames {
		r.Partial = r.Partial || frame.Partial
		if frame.Partial || frame.Kind != "消息" {
			continue
		}
		data, source := frame.Body, "JSON"
		if frame.Protobuf {
			target := x.protoTarget(m, response)
			if b.schema == nil || b.schema.methods[rpcPath(target)] == nil {
				r.Partial = true
				continue
			}
			decodeMu.Lock()
			v := b.schema.decode(data, target, response, "")
			decodeMu.Unlock()
			r.Partial = r.Partial || v.JSON == "" || v.Unknown || v.Truncated
			data, source = []byte(v.JSON), "Protobuf"
		}
		b.docs(r, &r.Fields, (&inspect.Message{Raw: data, Media: "application/json"}).Index(false), response, source)
	}
}

package main

import (
	"cmp"
	"context"
)

// A large schema can contain 4096 long names. Plugin descriptions can also
// contain forms. Page both by item count and by actual JSON size.
// The revision describes only the active descriptors. No directory reads,
// group names, source or inactive types are needed for message inspection.
func (s *protoSchema) typeVersion() string {
	if s == nil {
		return readDigest("")
	}
	return s.version
}

func (c readClient) protoTypes(ctx context.Context, q pageRequest) (toolPage[string], error) {
	if !c.canRead("bodies") {
		return toolPage[string]{}, errReadForbidden
	}
	s := c.e.schemas.active.Load()
	var names []string
	if s != nil {
		names = s.names
	}
	version := s.typeVersion()
	page, err := pageTools(ctx, c, q, "protobuf_types", version, names)
	if c.e.schemas.active.Load().typeVersion() != version {
		return toolPage[string]{}, errReadRevision
	}
	return page, err
}

type protobufQuery struct {
	recordLookup
	Direction     string `json:"direction"`
	Actual        bool   `json:"actual,omitempty"`
	Frame         *int   `json:"frame,omitempty"`
	SchemaVersion string `json:"schemaVersion"`
	Type          string `json:"type,omitempty"`
}

type protoFrameInfo struct {
	Index    int    `json:"index"`
	Kind     string `json:"kind"`
	Protobuf bool   `json:"protobuf"`
	Partial  bool   `json:"partial"`
}

type protobufResult struct {
	protobufQuery
	Message     string           `json:"message"`
	Incomplete  bool             `json:"incomplete"`
	Frames      []protoFrameInfo `json:"frames,omitempty"`
	Notice      string           `json:"notice,omitempty"`
	Unavailable string           `json:"unavailable,omitempty"`
	View        *protoView       `json:"view,omitempty"`
}

// Match the phone's request/response target choice. Do not expose a method
// or even a path match through the schema when URL access is absent.
func (x *Exchange) protoTarget(m *Message, response bool) string {
	if response {
		m = x.Sent
	}
	if m != nil && m.URL != "" {
		return m.URL
	}
	if x.Path != "" {
		return x.Path
	}
	if x.Request != nil {
		return x.Request.URL
	}
	return ""
}

func (c readClient) recordProtobuf(ctx context.Context, q protobufQuery) (protobufResult, error) {
	var out protobufResult
	if !c.canRead("bodies") {
		return out, errReadForbidden
	}
	if q.SchemaVersion == "" || q.Direction != "request" && q.Direction != "response" ||
		q.Frame != nil && (*q.Frame < 0 || *q.Frame >= rpcFrameLimit) {
		return out, errReadInvalid
	}
	s := c.e.schemas.active.Load()
	if s.typeVersion() != q.SchemaVersion {
		return out, errReadRevision
	}
	if q.Type != "" && (s == nil || s.messages[q.Type] == nil) {
		return out, errReadInvalid
	}
	x, gap, err := c.sample(ctx, q.recordLookup)
	if err != nil {
		return out, err
	}
	response := q.Direction == "response"
	key, msg := x.message(response, q.Actual)
	out = protobufResult{protobufQuery: q, Message: key, Incomplete: gap}
	if msg == nil {
		out.Unavailable = "message_missing"
		return out, nil
	}
	m := msg.retainedPreview()
	out.Incomplete = gap || m.Partial
	// bodyPreview understands compressed content, gRPC-Web text segments,
	// compressed frames and Connect ends. Never serialize its raw metadata,
	// trailer fields, or unselected frames.
	preview := bodyPreview(m)
	out.Notice = preview.Notice
	out.Incomplete = out.Incomplete || preview.Notice != ""
	data := m.Body
	if preview.Body != nil {
		data = preview.Body
	}
	switch mediaTypeOf(canonicalHeaders(m.Headers)) {
	case "application/protobuf", "application/x-protobuf", "application/proto":
		if q.Frame != nil {
			return protobufResult{}, errReadInvalid
		}
		if m.Partial || preview.Notice != "" {
			out.Unavailable = "incomplete_message"
			return out, nil
		}
	default:
		if len(preview.Frames) == 0 {
			out.Unavailable = "not_protobuf"
			return out, nil
		}
		for i, f := range preview.Frames {
			out.Frames = append(out.Frames, protoFrameInfo{i, f.Kind, f.Protobuf, f.Partial})
		}
		out.Frame = cmp.Or(q.Frame, new(0))
		if *out.Frame >= len(preview.Frames) {
			out.Unavailable = "frame_missing"
			return out, nil
		}
		frame := preview.Frames[*out.Frame]
		if frame.Partial {
			out.Incomplete, out.Unavailable = true, "incomplete_frame"
			return out, nil
		}
		if !frame.Protobuf {
			out.Unavailable = "not_protobuf"
			return out, nil
		}
		data = frame.Body
	}
	var target string
	if c.canRead("url") {
		target = x.protoTarget(msg, response)
	}
	decodeMu.Lock()
	defer decodeMu.Unlock()
	if err := ctx.Err(); err != nil {
		return protobufResult{}, err
	}
	out.View = new(s.decode(data, target, response, q.Type))
	return out, ctx.Err()
}

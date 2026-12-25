package main

import (
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"golang.org/x/net/http/httpguts"
)

const rpcFrameLimit = 32

type rpcFrame struct {
	Kind, Encoding, Fields string
	Size                   uint32
	Body                   []byte
	Partial                bool
	Protobuf               bool        `json:",omitempty"`
	Trailers               http.Header `json:",omitempty"`
}

func grpcStatus(value string) string {
	s := strings.TrimSpace(value)
	n, err := strconv.ParseUint(s, 10, 8)
	if err != nil || n > 16 {
		return ""
	}
	return strconv.Itoa(int(n))
}

// grpc-web-text may have base64 padding at any flush boundary, even in
// the middle of a frame. Decode each padded group independently.
func webBinary(data []byte) ([]byte, bool) {
	out := make([]byte, 0, base64.StdEncoding.DecodedLen(len(data)))
	for len(data) > 0 {
		n := len(data)
		if i := bytes.IndexByte(data, '='); i >= 0 {
			n = i + 1
			if n < len(data) && data[n] == '=' {
				n++
			}
		}
		b, err := base64.StdEncoding.AppendDecode(out, data[:n])
		if err != nil {
			return b, false
		}
		data, out = data[n:], b
	}
	return out, true
}

func webStatus(m *Message) string {
	if m.Partial || len(m.Body) > bodyLimit || !m.Decoded && m.Headers.Get("Content-Encoding") != "" {
		return ""
	}
	raw := webTrailer(m.Headers, m.Body)
	return grpcStatus(trailerValue(raw, "grpc-status"))
}

// The terminal frame may come after the 32 messages retained for display.
func webTrailer(h http.Header, data []byte) []byte {
	if strings.HasPrefix(mediaTypeOf(h), "application/grpc-web-text") {
		var ok bool
		data, ok = webBinary(data)
		if !ok {
			return nil
		}
	}
	for len(data) >= 5 {
		flags, size := data[0], binary.BigEndian.Uint32(data[1:])
		data = data[5:]
		if uint64(size) > uint64(len(data)) {
			return nil
		}
		if flags == 0x80 && int(size) == len(data) {
			return data
		}
		if flags > 1 {
			return nil
		}
		data = data[size:]
	}
	return nil
}

func trailerValue(raw []byte, key string) string {
	for line := range bytes.SplitSeq(raw, []byte("\r\n")) {
		name, value, found := bytes.Cut(line, []byte(":"))
		if found && strings.EqualFold(string(name), key) {
			return strings.TrimSpace(string(value))
		}
	}
	return ""
}

func webTrailerFields(raw []byte) (http.Header, bool) {
	fields := make(http.Header)
	count := 0
	for line := range bytes.SplitSeq(raw, []byte("\r\n")) {
		if len(line) == 0 {
			continue
		}
		name, value, found := bytes.Cut(line, []byte(":"))
		if !found || count == 64 || !httpguts.ValidHeaderFieldName(string(name)) ||
			!httpguts.ValidHeaderFieldValue(string(value)) {
			return fields, false
		}
		fields.Add(string(name), strings.TrimSpace(string(value)))
		count++
	}
	return fields, true
}

// Keep server-supplied text in the detail preview only. Unlike form data,
// grpc-message percent-encodes bytes and uses a literal plus sign.
func (v *bodyView) describeGRPC(h http.Header, m *Message, data []byte) {
	t := canonicalHeaders(m.Trailers)
	status, message := grpcStatus(t.Get("Grpc-Status")), t.Get("Grpc-Message")
	if status == "" {
		status = grpcStatus(h.Get("Grpc-Status"))
	}
	if message == "" {
		message = h.Get("Grpc-Message")
	}
	if !m.Partial && httpApplication(h) == "gRPC-Web" && len(v.Frames) > 0 {
		last := v.Frames[len(v.Frames)-1]
		var webCode, webMessage string
		if v.Notice == "" && last.Trailers != nil && !last.Partial {
			webCode, webMessage = last.Trailers.Get("Grpc-Status"), last.Trailers.Get("Grpc-Message")
		} else if len(v.Frames) == rpcFrameLimit || last.Partial {
			raw := webTrailer(h, data)
			webCode, webMessage = trailerValue(raw, "grpc-status"), trailerValue(raw, "grpc-message")
		}
		if status == "" {
			status = grpcStatus(webCode)
		}
		if message == "" {
			message = webMessage
		}
	}
	if decoded, err := url.PathUnescape(message); err == nil {
		message = decoded
	}
	v.GRPCStatus, v.GRPCMessage = status, clipMessage(strings.ToValidUTF8(message, "�"), 2048)
}

// Parse only the defined envelope. A schema is required to assign field
// names to arbitrary protobuf payloads. No frame length is used to allocate.
func framePreview(h http.Header, data []byte) ([]rpcFrame, string) {
	media := mediaTypeOf(h)
	protobuf := !strings.Contains(media, "+") || strings.HasSuffix(media, "+proto")
	encoding := h.Get("Grpc-Encoding")
	var end byte
	var notice string
	switch httpApplication(h) {
	case "gRPC":
	case "gRPC-Web":
		end = 0x80
		if strings.HasPrefix(media, "application/grpc-web-text") {
			var ok bool
			data, ok = webBinary(data)
			if !ok {
				// A truncated Base64 suffix need not hide earlier whole frames.
				notice = "gRPC-Web 文本编码不完整"
			}
		}
	case "Connect":
		if !strings.HasPrefix(media, "application/connect+") {
			return nil, "" // unary Connect has no envelope
		}
		end, encoding = 2, h.Get("Connect-Content-Encoding")
	default:
		return nil, ""
	}
	var frames []rpcFrame
	budget := bodyLimit
	for len(data) > 0 {
		if len(frames) == rpcFrameLimit {
			return frames, "仅展示前 32 条 RPC 消息"
		}
		if len(data) < 5 || data[0] & ^(end|1) != 0 {
			return frames, "消息头不完整或标志无效"
		}
		flags, size := data[0], binary.BigEndian.Uint32(data[1:])
		data = data[5:]
		f := rpcFrame{Kind: "消息", Size: size}
		if flags&end != 0 {
			f.Kind = "流结束"
			if end == 0x80 {
				f.Kind = "尾部字段"
			}
		}
		if uint64(size) > uint64(len(data)) {
			f.Partial = true
			return append(frames, f), "最后一条消息不完整"
		}
		payload := data[:size]
		data = data[size:]
		if flags&1 != 0 {
			f.Encoding = strings.ToLower(strings.TrimSpace(encoding))
			if f.Encoding == "" || f.Encoding == "identity" {
				f.Encoding = "未知压缩编码"
			}
			// Bound work and avoid multi-megabyte windows per frame.
			switch f.Encoding {
			case "gzip", "deflate":
				if decoded, err := decompress(payload, f.Encoding, int64(budget)); err == nil && len(decoded) <= budget {
					payload = decoded
				} else {
					f.Partial = true
				}
			default:
				f.Partial = true
			}
		}
		if !f.Partial && flags&0x80 != 0 {
			var ok bool
			f.Trailers, ok = webTrailerFields(payload)
			f.Partial = !ok
		} else if !f.Partial {
			f.Body = payload[:min(len(payload), budget)]
			f.Partial = len(f.Body) != len(payload)
			if protobuf && !f.Partial && flags&end == 0 {
				f.Protobuf = true
				f.Fields = protobufFields(f.Body)
			}
			budget -= len(f.Body)
		}
		frames = append(frames, f)
		if flags&end != 0 && len(data) > 0 {
			return frames, "流结束后仍有数据"
		}
	}
	return frames, notice
}

package main

import (
	"fmt"
	"strconv"
	"strings"
	"unicode/utf8"

	"google.golang.org/protobuf/encoding/protowire"
)

// All numeric values cross the Android bridge as strings, including uint64.
type protoField struct {
	Number   int          `json:",omitempty"`
	Name     string       `json:",omitempty"`
	Type     string       `json:",omitempty"`
	Value    string       `json:",omitempty"`
	Guess    bool         `json:",omitempty"`
	Children []protoField `json:",omitempty"`
}

type protoView struct {
	Type, Method, Stream, Notice, JSON string
	Fields                             []protoField
	Truncated, Unknown                 bool
}

const (
	protoDepth = 8
	protoNodes = 256
)

// Never allocate from untrusted lengths. A length-delimited field can be
// text, bytes, a packed array or another message. Preserve the wire value
// even when displaying a possible interpretation.
func wireField(data []byte) (f protoField, payload, rest []byte, ok bool) {
	id, wire, n := protowire.ConsumeTag(data)
	if n < 0 || !id.IsValid() {
		return
	}
	f.Number = int(id)
	data = data[n:]
	switch wire {
	case protowire.VarintType:
		var v uint64
		v, n = protowire.ConsumeVarint(data)
		f.Type, f.Value = "varint", strconv.FormatUint(v, 10)
	case protowire.Fixed32Type:
		var v uint32
		v, n = protowire.ConsumeFixed32(data)
		f.Type, f.Value = "fixed32", fmt.Sprintf("0x%08x", v)
	case protowire.Fixed64Type:
		var v uint64
		v, n = protowire.ConsumeFixed64(data)
		f.Type, f.Value = "fixed64", fmt.Sprintf("0x%016x", v)
	case protowire.BytesType:
		payload, n = protowire.ConsumeBytes(data)
		f.Type = fmt.Sprintf("bytes[%d]", len(payload))
		if len(payload) <= 96 && utf8.Valid(payload) {
			f.Value = strconv.Quote(string(payload))
		} else {
			f.Value = protoHex(payload)
		}
	default:
		return
	}
	if n < 0 {
		return
	}
	return f, payload, data[n:], true
}

func protoHex(b []byte) string {
	s := fmt.Sprintf("0x%x", b[:min(len(b), 32)])
	if len(b) > 32 {
		s += "…"
	}
	return s
}

// Lightweight text for search, copy and the full-screen body reader.
// Recursive decoding only runs when the user inspects a single message.
func protobufFields(data []byte) string {
	var out strings.Builder
	for i := 0; len(data) > 0; i++ {
		if i == 32 || out.Len() >= 2048 {
			out.WriteString("… 仅预览前面的字段")
			break
		}
		f, _, rest, ok := wireField(data)
		if !ok {
			return ""
		}
		fmt.Fprintf(&out, "#%d  %s  %s\n", f.Number, f.Type, f.Value)
		data = rest
	}
	return strings.TrimSuffix(out.String(), "\n")
}

func printableBytes(b []byte) bool {
	for len(b) > 0 {
		r, n := utf8.DecodeRune(b)
		if r == utf8.RuneError && n == 1 || !strconv.IsPrint(r) {
			return false
		}
		b = b[n:]
	}
	return true
}

type protoBudget struct {
	nodes int
	cut   bool
}

func (b *protoBudget) take() bool {
	if b.nodes >= protoNodes {
		b.cut = true
		return false
	}
	b.nodes++
	return true
}

// Validate the entire candidate before labelling it as a possible message.
// Failed guesses also spend the shared work budget, including across siblings.
func (b *protoBudget) wire(data []byte, depth int) ([]protoField, bool) {
	var fields []protoField
	for len(data) > 0 {
		if !b.take() {
			return fields, false
		}
		f, payload, rest, ok := wireField(data)
		if !ok {
			return nil, false
		}
		if len(payload) >= 2 && !printableBytes(payload) {
			if depth == protoDepth {
				b.cut = true
			} else if children, valid := b.wire(payload, depth+1); valid {
				f.Children = children
				f.Guess = true
			}
		}
		fields = append(fields, f)
		data = rest
	}
	return fields, true
}

func wireView(data []byte, notice string) protoView {
	b := protoBudget{}
	fields, ok := b.wire(data, 0)
	if !ok && !b.cut {
		notice = "无法解析完整的 Protobuf 消息，请查看原始内容。"
	}
	return protoView{Fields: fields, Notice: notice, Truncated: b.cut}
}

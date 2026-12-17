package main

import (
	"fmt"
	"strconv"
	"strings"
	"unicode/utf8"

	"google.golang.org/protobuf/encoding/protowire"
)

// Render only top-level wire values. Without a schema an integer's sign,
// a length-delimited value's type, and field names cannot be inferred.
// Never descend into attacker-controlled nested byte strings or groups.
func protobufFields(data []byte) string {
	var out strings.Builder
	for i := 0; len(data) > 0; i++ {
		if i == 32 || out.Len() >= 2048 {
			out.WriteString("… 仅预览前面的字段")
			break
		}
		id, wire, n := protowire.ConsumeTag(data)
		if n < 0 || !id.IsValid() {
			return ""
		}
		data = data[n:]
		fmt.Fprintf(&out, "#%d  ", id)
		switch wire {
		case protowire.VarintType:
			var v uint64
			v, n = protowire.ConsumeVarint(data)
			fmt.Fprintf(&out, "varint  %d\n", v)
		case protowire.Fixed32Type:
			var v uint32
			v, n = protowire.ConsumeFixed32(data)
			fmt.Fprintf(&out, "fixed32  0x%08x\n", v)
		case protowire.Fixed64Type:
			var v uint64
			v, n = protowire.ConsumeFixed64(data)
			fmt.Fprintf(&out, "fixed64  0x%016x\n", v)
		case protowire.BytesType:
			var v []byte
			v, n = protowire.ConsumeBytes(data)
			fmt.Fprintf(&out, "bytes[%d]  ", len(v))
			if len(v) <= 96 && utf8.Valid(v) {
				out.WriteString(strconv.Quote(string(v)))
			} else {
				fmt.Fprintf(&out, "0x%x", v[:min(len(v), 32)])
				if len(v) > 32 {
					out.WriteString("…")
				}
			}
			out.WriteByte('\n')
		default:
			return ""
		}
		if n < 0 {
			return ""
		}
		data = data[n:]
	}
	return strings.TrimSuffix(out.String(), "\n")
}

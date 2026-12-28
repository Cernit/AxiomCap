package packets

import (
	"bufio"
	"encoding/binary"
	"errors"
	"io"
)

// The selected packet supplies a known message boundary. Never guess a new
// one across a capture pause, a missing segment or an out-of-order segment.
type Framing struct {
	Offset, Width, Header  int
	Little, IncludesHeader bool
}

type Messages struct {
	Frames [][]byte
	Notice string
}

func (r *Reader) Frames(id int, start int64, rule Framing) (Messages, error) {
	var result Messages
	if rule.Offset < 0 || rule.Offset > 255 || rule.Width != 1 && rule.Width != 2 && rule.Width != 4 ||
		rule.Header < rule.Offset+rule.Width || rule.Header > 256 {
		return result, errors.New("请检查长度字段的位置、宽度和消息头长度")
	}
	if start < 1 || id < 1 || id > len(r.flows) || start > r.flows[id-1].Tail {
		return result, invalid
	}
	var order binary.ByteOrder = be
	if rule.Little {
		order = le
	}
	var up bool
	var expected uint32
	var buf []byte
	const maxBytes = 256 << 10
	used := 0
	src := bufio.NewReaderSize(io.NewSectionReader(r.file, start-1, r.size-start+1), 64<<10)
	for pos := start; pos <= r.flows[id-1].Tail; {
		if pos-start >= 8<<20 {
			result.Notice = "已扫描 8 MiB，可选后续数据包继续"
			return result, nil
		}
		a, err := r.readFrom(src, pos)
		if err != nil {
			return Messages{}, err
		}
		if pos == start {
			if a.id != id || a.d.Proto != tcp || a.d.offset == a.d.end {
				return result, errors.New("请选择含 TCP 载荷的起始包")
			}
			up = a.up
			expected = a.d.seq
			if a.d.flags&2 != 0 {
				expected++
			}
		} else if a.id == id && a.gap {
			result.Notice = "此处记录中断，已停止拼接"
			return result, nil
		}
		pos += int64(header + len(a.data))
		if a.id != id || a.up != up {
			continue
		}
		data := a.data[a.d.offset:a.d.end]
		if len(data) == 0 {
			continue
		}
		seq := a.d.seq
		if a.d.flags&2 != 0 {
			seq++
		}
		diff := int64(int32(seq - expected))
		if diff > 0 {
			result.Notice = "TCP 序号不连续，已停止拼接"
			return result, nil
		}
		if -diff >= int64(len(data)) {
			continue
		}
		data = data[-diff:]
		expected += uint32(len(data))
		buf = append(buf, data...)
		for len(buf) >= rule.Header {
			field := buf[rule.Offset:]
			n := int64(field[0])
			switch rule.Width {
			case 2:
				n = int64(order.Uint16(field))
			case 4:
				n = int64(order.Uint32(field))
			}
			if rule.IncludesHeader {
				n -= int64(rule.Header)
			}
			if n < 0 || n > maxBytes {
				result.Notice = "长度字段超出范围，请检查起始包与分帧规则"
				return result, nil
			}
			end := rule.Header + int(n)
			if end > len(buf) {
				break
			}
			if used+int(n) > maxBytes || len(result.Frames) >= 32 {
				result.Notice = "本次最多展示 32 帧、256 KiB 消息体"
				return result, nil
			}
			frame := make([]byte, n)
			copy(frame, buf[rule.Header:end])
			result.Frames = append(result.Frames, frame)
			used += int(n)
			buf = buf[end:]
		}
	}
	if len(buf) != 0 {
		result.Notice = "末尾消息不完整，请检查起始包、分帧规则或稍后刷新"
	}
	return result, nil
}

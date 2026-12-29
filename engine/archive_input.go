package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"io"
	"strings"
	"unicode/utf8"
)

var errArchiveJSON = errors.New("会话文件的 JSON 或 UTF-8 编码无效")

// The standard decoder buffers a complete value, including every Base64
// string in it. Frame only the envelope, entries and original HTTP messages
// here. encoding/json still decodes and validates the bounded metadata.
// The reader can be a provider pipe. Never seek or read past the file limit.
type archiveInput struct {
	*bufio.Reader
	raw, key []byte
}

func newArchiveInput(r io.Reader) *archiveInput {
	in := &archiveInput{Reader: bufio.NewReaderSize(r, 64<<10)}
	if b, _ := in.Peek(3); bytes.Equal(b, []byte{0xef, 0xbb, 0xbf}) {
		in.Discard(3)
	}
	return in
}

func (in *archiveInput) next() (byte, error) {
	for {
		c, err := in.ReadByte()
		if err != nil {
			return 0, err
		}
		switch c {
		case ' ', '\n', '\r', '\t':
		default:
			return c, nil
		}
	}
}

// Consume one object or array. The callback consumes exactly one value.
// Reject ambiguous structural keys, including escaped and case variants.
func (in *archiveInput) fields(open byte, visit func(string) error) error {
	c, err := in.next()
	if err != nil || c != open {
		return errArchiveJSON
	}
	end, limit := byte(']'), maxFrames
	var keys map[string]bool
	var keyBytes int
	if open == '{' {
		end, limit = '}', 1024
		keys = make(map[string]bool)
	}
	c, err = in.next()
	if err == nil && c == end {
		return nil
	}
	for i := 0; ; i++ {
		if err != nil || c == end {
			return errArchiveJSON
		}
		if i >= limit {
			if open == '[' {
				return errors.New("会话超过 150000 条记录，请拆分后导入")
			}
			return errArchiveJSON
		}
		if err := in.UnreadByte(); err != nil {
			return err
		}
		var key string
		if open == '{' {
			// Envelope keys must not count towards the previous row, even
			// when that row used the entire metadata budget.
			in.key = in.key[:0]
			if c != '"' || in.value(&in.key) != nil {
				return errArchiveJSON
			}
			keyBytes += len(in.key)
			if keyBytes > maxFrame || !utf8.Valid(in.key) || json.Unmarshal(in.key, &key) != nil {
				return errArchiveJSON
			}
			name := strings.ToUpper(key)
			if keys[name] {
				return errArchiveJSON
			}
			keys[name] = true
			if c, err = in.next(); err != nil || c != ':' {
				return errArchiveJSON
			}
		}
		if err := visit(key); err != nil {
			return err
		}
		c, err = in.next()
		if err != nil {
			return errArchiveJSON
		}
		if c == end {
			return nil
		}
		if c != ',' {
			return errArchiveJSON
		}
		c, err = in.next()
	}
}

// Copy one ordinary (non-body) value, stopping at the enclosing separator.
// Bound allocations even for an unterminated string or an unknown field.
// Syntax, type, nesting and duplicate keys are checked before using the row.
func (in *archiveInput) value(dst *[]byte) error {
	c, err := in.next()
	if c == ',' || c == '}' || c == ']' {
		return errArchiveJSON
	}
	quoted, escaped, depth := false, false, 0
	for err == nil && len(*dst) < maxFrame {
		if quoted {
			if escaped {
				escaped = false
			} else if c == '\\' {
				escaped = true
			} else if c == '"' {
				quoted = false
			}
		} else {
			switch c {
			case '"':
				quoted = true
			case '{', '[':
				depth++
				if depth > 32 {
					return errArchiveJSON
				}
			case ',', '}', ']':
				if depth == 0 {
					return in.UnreadByte()
				}
				if c != ',' {
					depth--
				}
			case ' ', '\t', '\n', '\r':
				if depth == 0 {
					return nil
				}
			}
		}
		*dst = append(*dst, c)
		if !quoted && depth == 0 && (c == '"' || c == '}' || c == ']') {
			return nil
		}
		c, err = in.ReadByte()
	}
	if len(*dst) >= maxFrame {
		return errors.New("单条记录的元数据过大")
	}
	return errArchiveJSON
}

func (in *archiveInput) metadata(dest any) error {
	in.raw = in.raw[:0]
	if err := in.value(&in.raw); err != nil {
		return err
	}
	if checkJSON(in.raw, 1024) != nil || dest != nil && json.Unmarshal(in.raw, dest) != nil {
		return errArchiveJSON
	}
	return nil
}

// Rebuild an ordinary entry with original body strings taken out. A field
// outside the exact message path (for example Headers.Body or Sent.Body)
// remains ordinary JSON. HAR allows encoding to occur after content.text.
func (in *archiveInput) entry(har bool, body func(side string, text io.Reader) error) error {
	in.raw = in.raw[:0]
	if c, err := in.next(); err != nil {
		return errArchiveJSON
	} else if err := in.UnreadByte(); err != nil {
		return err
	} else if c != '{' {
		return in.value(&in.raw)
	}
	var object func(level int, side string) error
	object = func(level int, side string) error {
		in.raw = append(in.raw, '{')
		first := true
		err := in.fields('{', func(key string) error {
			if !first {
				in.raw = append(in.raw, ',')
			}
			first = false
			in.raw = append(in.raw, in.key...)
			in.raw = append(in.raw, ':')
			if len(in.raw) > maxFrame {
				return errArchiveJSON
			}
			c, err := in.next()
			if err != nil {
				return errArchiveJSON
			}
			if c == '"' && (!har && level == 1 && strings.EqualFold(key, "body") || har && level == 2 && strings.EqualFold(key, "text")) {
				if err := body(side, &archiveString{in: in.Reader}); err != nil {
					return err
				}
				// Preserve the distinction between an absent and an empty body.
				in.raw = append(in.raw, '"', '"')
				return nil
			}
			if err := in.UnreadByte(); err != nil {
				return err
			}
			if c == '{' {
				switch {
				case level == 0 && strings.EqualFold(key, "request"):
					return object(1, "req")
				case level == 0 && strings.EqualFold(key, "response"):
					return object(1, "res")
				case har && level == 1 && (side == "req" && strings.EqualFold(key, "postdata") || side == "res" && strings.EqualFold(key, "content")):
					return object(2, side)
				}
			}
			return in.value(&in.raw)
		})
		in.raw = append(in.raw, '}')
		return err
	}
	return object(0, "")
}

// Expose a single JSON string as decoded UTF-8 bytes. The opening quote has
// already been consumed. Copy plain runs directly (including Base64), and
// let encoding/json interpret escapes, including UTF-16 surrogate pairs.
type archiveString struct {
	in      *bufio.Reader
	pending string
	done    bool
}

func (s *archiveString) Read(p []byte) (int, error) {
	n := copy(p, s.pending)
	s.pending = s.pending[n:]
	for n < len(p) {
		if s.done {
			return n, io.EOF
		}
		if _, err := s.in.Peek(1); err != nil {
			return n, errArchiveJSON
		}
		b, _ := s.in.Peek(min(len(p)-n, s.in.Buffered()))
		i := 0
		for i < len(b) && b[i] >= 0x20 && b[i] != '"' && b[i] != '\\' {
			if b[i] < utf8.RuneSelf {
				i++
			} else {
				_, width := utf8.DecodeRune(b[i:])
				if width == 1 {
					break
				}
				i += width
			}
		}
		if i != 0 {
			n += copy(p[n:], b[:i])
			s.in.Discard(i)
			continue
		}
		switch b[0] {
		case '"':
			s.in.Discard(1)
			s.done = true
		case '\\':
			esc, err := s.in.Peek(2)
			if err != nil {
				return n, errArchiveJSON
			}
			size := 2
			if esc[1] == 'u' {
				size = 6
				// Consume the next escape only for a high surrogate. A
				// preceding ordinary escape must not break a later pair.
				if first, _ := s.in.Peek(6); len(first) == 6 && (first[2] == 'd' || first[2] == 'D') &&
					strings.ContainsRune("89abAB", rune(first[3])) {
					if pair, _ := s.in.Peek(12); len(pair) == 12 && pair[6] == '\\' && pair[7] == 'u' &&
						(pair[8] == 'd' || pair[8] == 'D') && strings.ContainsRune("cdefCDEF", rune(pair[9])) {
						size = 12
					}
				}
			}
			esc, err = s.in.Peek(size)
			var quoted [14]byte
			quoted[0], quoted[size+1] = '"', '"'
			copy(quoted[1:], esc)
			if err != nil || json.Unmarshal(quoted[:size+2], &s.pending) != nil {
				return n, errArchiveJSON
			}
			s.in.Discard(size)
		default:
			r, width, err := s.in.ReadRune()
			if err != nil || width == 1 {
				return n, errArchiveJSON
			}
			s.pending = string(r)
		}
		k := copy(p[n:], s.pending)
		n += k
		s.pending = s.pending[k:]
	}
	return n, nil
}

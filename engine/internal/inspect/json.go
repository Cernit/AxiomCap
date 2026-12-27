// Package inspect projects retained HTTP previews into ordered fields and
// compares them. It doesn't own exchanges, storage, authorization or UI state.
package inspect

import (
	"bytes"
	"encoding/json"
	"io"
	"strconv"
	"strings"
	"unicode"
	"unicode/utf16"
	"unicode/utf8"
)

const (
	fieldLimit = 500
	maxDepth   = 64
	pathBudget = 256 << 10 // UTF-16 code units, including intermediate paths
)

func quote(s string) string {
	// Match Android JSONObject.quote, including escaped slashes. A quoted
	// string literal must remain distinct from a number, null or a flag.
	var b bytes.Buffer
	e := json.NewEncoder(&b)
	e.SetEscapeHTML(false)
	_ = e.Encode(s)
	return strings.ReplaceAll(strings.TrimSuffix(b.String(), "\n"), "/", `\/`)
}

func fieldName(s string) string {
	if s != "" && strings.IndexFunc(s, func(r rune) bool {
		return r != '-' && r != '_' && !unicode.IsLetter(r) && !unicode.IsNumber(r)
	}) < 0 {
		return s
	}
	return "[" + quote(s) + "]"
}

func jsonPrefix(text string) bool {
	text = strings.TrimLeftFunc(strings.TrimPrefix(text, "\uFEFF"), unicode.IsSpace)
	return strings.HasPrefix(text, "{") || strings.HasPrefix(text, "[")
}

type parser struct {
	*json.Decoder
	fields      []Field
	budget      int
	groupArrays bool
}

// encoding/json replaces unmatched UTF-16 surrogate escapes with U+FFFD.
// Distinct invalid strings or keys would then compare equal. Fall back to
// the retained text for those documents and keep literal \\u sequences.
func validSurrogates(text string) bool {
	for {
		i := strings.IndexByte(text, '\\')
		if i < 0 || i+1 >= len(text) {
			return true
		}
		text = text[i+1:]
		if text[0] != 'u' || len(text) < 5 {
			text = text[1:]
			continue
		}
		unit, _ := strconv.ParseUint(text[1:5], 16, 16)
		text = text[5:]
		if !utf16.IsSurrogate(rune(unit)) {
			continue
		}
		if len(text) < 6 || !strings.HasPrefix(text, `\u`) {
			return false
		}
		low, _ := strconv.ParseUint(text[2:6], 16, 16)
		if utf16.DecodeRune(rune(unit), rune(low)) == utf8.RuneError {
			return false
		}
		text = text[6:]
	}
}

// Token traversal preserves duplicate members, encounter order and the
// original decimal spelling. Never publish a prefix of a failed parse.
func leaves(text string) []Field {
	return parseLeaves(text, false)
}

func parseLeaves(text string, groupArrays bool) []Field {
	text = strings.TrimPrefix(text, "\uFEFF")
	if !jsonPrefix(text) || !utf8.ValidString(text) || !validSurrogates(text) {
		return nil
	}
	p := parser{Decoder: json.NewDecoder(strings.NewReader(text)), budget: pathBudget, groupArrays: groupArrays}
	p.UseNumber()
	if !p.visit("", 0) {
		return nil
	}
	if _, err := p.Token(); err != io.EOF {
		return nil
	}
	return p.fields
}

func (p *parser) visit(path string, depth int) bool {
	for _, r := range path {
		p.budget -= utf16.RuneLen(r)
	}
	if p.budget < 0 || depth > maxDepth || len(p.fields) >= fieldLimit {
		return false
	}
	token, err := p.Token()
	if err != nil {
		return false
	}
	f := Field{Name: path}
	switch t := token.(type) {
	case json.Delim:
		if !p.More() {
			if path == "" {
				f.Name = "$"
			}
			if t == '{' {
				f.Kind, f.Value = "object", "{}"
			} else {
				f.Kind, f.Value = "array", "[]"
			}
			p.fields = append(p.fields, f)
		} else if t == '{' {
			counts := make(map[string]int)
			for p.More() {
				key, err := p.Token()
				name, ok := key.(string)
				if err != nil || !ok {
					return false
				}
				counts[name]++
				child := fieldName(name)
				if path != "" && child[0] != '[' {
					child = "." + child
				}
				if n := counts[name]; n > 1 {
					child += "#" + strconv.Itoa(n)
				}
				if !p.visit(path+child, depth+1) {
					return false
				}
			}
		} else {
			for i := 0; p.More(); i++ {
				index := "[]"
				if !p.groupArrays {
					index = "[" + strconv.Itoa(i) + "]"
				}
				if !p.visit(path+index, depth+1) {
					return false
				}
			}
		}
		_, err = p.Token() // the decoder validates the matching closing delimiter
		return err == nil
	case string:
		f.Kind, f.Value = "string", t
	case json.Number:
		f.Kind, f.Value = "number", t.String()
	case bool:
		f.Kind, f.Value = "boolean", strconv.FormatBool(t)
	case nil:
		f.Kind, f.Value = "null", "null"
	}
	p.fields = append(p.fields, f)
	return true
}

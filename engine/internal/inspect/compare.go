package inspect

import (
	"context"
	"fmt"
	"maps"
	"net/http"
	"slices"
	"strconv"
	"strings"
)

type Difference struct {
	Name      string  `json:"name"`
	A         *string `json:"a"`
	B         *string `json:"b"`
	Changed   bool    `json:"changed"`
	Truncated bool    `json:"truncated,omitempty"`
}

type Differences struct {
	Kind        string       `json:"kind"`
	Fields      []Difference `json:"fields"`
	Notices     []string     `json:"notices,omitempty"`
	ByteChanges *int         `json:"byteChanges,omitempty"`
	Incomplete  bool         `json:"incomplete"`
}

func (d *Differences) note(s string) {
	if s != "" && !slices.Contains(d.Notices, s) {
		d.Notices = append(d.Notices, s)
	}
}

func (d *Differences) Add(name string, a, b *string) {
	changed := (a == nil) != (b == nil) || a != nil && b != nil && *a != *b
	d.Fields = append(d.Fields, Difference{Name: name, A: a, B: b, Changed: changed})
}

// Keep the left order, then append right-only keys in their original order.
// Keys are already disambiguated by occurrence within each group.
func (d *Differences) align(a, b []Field) {
	right := make(map[string]*string, len(b))
	for i := range b {
		right[b[i].Name] = &b[i].Value
	}
	for i := range a {
		d.Add(a[i].Name, &a[i].Value, right[a[i].Name])
		delete(right, a[i].Name)
	}
	for i := range b {
		if value := right[b[i].Name]; value != nil {
			d.Add(b[i].Name, nil, value)
		}
	}
}

func headers(m *Message) []Field {
	if m == nil {
		return nil
	}
	var result []Field
	for i, group := range []http.Header{m.Headers, m.Trailers} {
		// Multiple differently cased keys can coexist in imported data.
		// Join their individual lines only for comparison.
		var order []string
		values := make(map[string][]string)
		for _, key := range slices.Sorted(maps.Keys(group)) {
			if group[key] == nil {
				continue
			}
			name := strings.ToLower(key)
			if i == 1 {
				name = "尾部 · " + name
			}
			if _, ok := values[name]; !ok {
				order = append(order, name)
			}
			values[name] = append(values[name], group[key]...)
		}
		for _, name := range order {
			result = append(result, Field{Name: name, Value: strings.Join(values[name], "\n")})
		}
	}
	return result
}

func (d *Differences) parameters(m *Message) []Field {
	if m == nil {
		return nil
	}
	var result []Field
	add := func(k, v string) { result = append(result, Field{Name: k, Value: v}) }
	group := func(kind, label string) {
		doc, rest := m.params(kind)
		if kind == "form" && m.Media == formType {
			if m.Issue != "" {
				d.note(m.Issue)
			}
			if _, ok := m.text(); !ok {
				d.note("无法按 UTF-8 解析表单，请对比原始字节。")
				d.Incomplete = true
			}
			d.decoded(m)
		}
		counts := make(map[string]int)
		for _, p := range doc.Fields {
			name := fieldName(p.Name)
			counts[name]++
			key := label + " · " + name
			if n := counts[name]; n > 1 {
				key += " #" + strconv.Itoa(n)
			}
			if p.Flag {
				add(key, "（无等号）")
			} else {
				add(key, quote(p.Value))
			}
		}
		if rest != nil {
			add(label+"（其余原文）", *rest)
			d.note(label + "参数超过 512 项，其余部分按原文比较。")
		}
	}
	if d.Kind != "form" {
		add("方法", m.Method)
		base, _, _ := strings.Cut(m.URL, "#")
		base, _, _ = strings.Cut(base, "?")
		add("地址", base)
		group("query", "查询")
	}
	if d.Kind != "query" {
		group("form", "表单")
	}
	return result
}

func (d *Differences) decoded(m *Message) {
	if m != nil && m.Decoded != nil {
		d.note("正文按解压后的文本比较，原始字节保留传输编码。")
	}
}

func literals(fields []Field) []Field {
	for i := range fields {
		if fields[i].Kind == "string" {
			fields[i].Value = quote(fields[i].Value)
		}
	}
	return fields
}

func Compare(ctx context.Context, a, b *Message, part string) (Differences, error) {
	d, _, err := Window{}.Compare(ctx, a, b, part)
	return d, err
}

// Compare always operates on the entire retained preview, before paging
// or clipping any displayed field. Only complete documents can use JSON.
func (w Window) Compare(ctx context.Context, a, b *Message, part string) (Differences, Counts, error) {
	d := Differences{Kind: part}
	if a == nil || b == nil {
		d.note("部分记录缺少此消息，缺失的值以 — 显示。")
		d.Incomplete = true
	}
	if part != "headers" && part != "query" && (a != nil && a.Partial || b != nil && b.Partial) {
		d.note("内容不完整，仅比较已采集部分。")
		d.Incomplete = true
	}
	if part == "body" || part == "bytes" {
		// A known empty payload and an unavailable preview are different.
		if a != nil && a.Partial && len(a.Raw) == 0 {
			a = nil
		}
		if b != nil && b.Partial && len(b.Raw) == 0 {
			b = nil
		}
		if a == nil && b == nil {
			d.Kind = "missing"
			return d, Counts{}, ctx.Err()
		}
	}
	switch part {
	case "query", "form", "parameters":
		d.align(d.parameters(a), d.parameters(b))
	case "headers":
		d.align(headers(a), headers(b))
	case "body":
		left, okA := a.text()
		right, okB := b.text()
		for _, m := range []*Message{a, b} {
			if m != nil {
				d.note(m.Issue)
			}
		}
		if a != nil && !okA || b != nil && !okB {
			d.note("正文无法按文本比较，已切换到原始字节。")
			d.Kind = "bytes"
			break
		}
		d.decoded(a)
		d.decoded(b)
		if !d.Incomplete && jsonPrefix(left) && jsonPrefix(right) {
			before, after := leaves(left), leaves(right)
			if before != nil && after != nil {
				d.Kind = "json"
				d.align(literals(before), literals(after))
				break
			}
		}
		if jsonPrefix(left) || jsonPrefix(right) {
			d.note("无法同时展开为 JSON 字段，按完整的已采集文本比较。")
		}
		d.Kind = "text"
		d.lines(ctx, optional(left, okA), optional(right, okB))
	}
	if d.Kind == "bytes" {
		counts := w.bytes(&d, raw(a), raw(b))
		return d, counts, ctx.Err()
	}
	counts := w.Select(&d)
	return d, counts, ctx.Err()
}

func optional(value string, present bool) *string {
	if !present {
		return nil
	}
	return &value
}

func raw(m *Message) []byte {
	if m == nil {
		return nil
	}
	return m.Raw
}

func offsetName(off int) string { return fmt.Sprintf("0x%04x", off) }

func block(data []byte, off int) *string {
	if off >= len(data) {
		return nil
	}
	return new(fmt.Sprintf("% x", data[off:min(len(data), off+8)]))
}

// Count every changed offset and block, including unequal tails. Only
// convert blocks in the selected window to hex, including binary fallback.
func (w Window) bytes(d *Differences, left, right []byte) Counts {
	length := max(len(left), len(right))
	counts := Counts{Total: (length + 7) / 8}
	start, end := w.bounds(counts.Total)
	d.Fields = make([]Difference, 0, end-start)
	changed, visible := 0, 0
	for off := 0; off < length; off += 8 {
		before := changed
		for i := off; i < min(length, off+8); i++ {
			if i >= len(left) || i >= len(right) || left[i] != right[i] {
				changed++
			}
		}
		if changed != before {
			counts.Changed++
		} else if w.OnlyChanged {
			continue
		}
		visible++
		if visible <= start || visible > end {
			continue
		}
		d.Add(offsetName(off), block(left, off), block(right, off))
	}
	d.ByteChanges = &changed
	return counts
}

// Use the same deterministic longest-common-subsequence tie break as the
// Android baseline. Bound both dimensions before allocating the table.
func (d *Differences) lines(ctx context.Context, a, b *string) {
	if a == nil || b == nil || !strings.Contains(*a, "\n") && !strings.Contains(*b, "\n") ||
		strings.Count(*a, "\n") >= 500 || strings.Count(*b, "\n") >= 500 {
		d.Add("正文", a, b)
		return
	}
	left, right := strings.Split(*a, "\n"), strings.Split(*b, "\n")
	n, m := len(left), len(right)
	width := m + 1
	lcs := make([]uint16, (n+1)*width)
	for i := n - 1; i >= 0; i-- {
		if ctx.Err() != nil {
			return
		}
		for j := m - 1; j >= 0; j-- {
			k := i*width + j
			if left[i] == right[j] {
				lcs[k] = 1 + lcs[k+width+1]
			} else {
				lcs[k] = max(lcs[k+width], lcs[k+1])
			}
		}
	}
	index := func(lines []string, at, end int) (string, *string) {
		if at >= end {
			return "—", nil
		}
		return strconv.Itoa(at + 1), &lines[at]
	}
	i, j := 0, 0
	for i < n || j < m {
		startI, startJ := i, j
		if i < n && j < m && left[i] == right[j] {
			i++
			j++
		} else {
			for i < n || j < m {
				if i < n && j < m && left[i] == right[j] {
					break
				}
				k := i*width + j
				if j == m || i < n && lcs[k+width] >= lcs[k+1] {
					i++
				} else {
					j++
				}
			}
		}
		for k := range max(i-startI, j-startJ) {
			x, av := index(left, startI+k, i)
			y, bv := index(right, startJ+k, j)
			d.Add("行  "+x+" → "+y, av, bv)
		}
	}
}

package inspect

import (
	"context"
	"encoding/json"
	"net/http"
	"reflect"
	"slices"
	"strings"
	"testing"
)

func TestChoices(t *testing.T) {
	for _, tc := range []struct {
		has  [4]bool
		want [4]string
	}{
		{[4]bool{}, [4]string{}},
		{[4]bool{true, false, false, true}, [4]string{"Request", "Request", "Delivered", "Delivered"}},
		{[4]bool{true, true, false, true}, [4]string{"Request", "Sent", "Delivered", "Delivered"}},
		{[4]bool{true, true, true, false}, [4]string{"Request", "Sent", "Response", "Response"}},
		{[4]bool{false, true, true, true}, [4]string{"", "Sent", "Response", "Delivered"}},
	} {
		h := tc.has
		v := Choices(h[0], h[1], h[2], h[3])
		for i, want := range tc.want {
			if got := v.Select(i >= 2, i%2 == 1); got != want {
				t.Fatal(v, i, got, want)
			}
		}
	}
}

func compare(t *testing.T, part string, a, b *Message) Differences {
	t.Helper()
	result, err := Compare(t.Context(), a, b, part)
	if err != nil {
		t.Fatal(err)
	}
	return result
}

func fullView(m *Message, part string, response bool) Document {
	doc, _ := Window{}.Inspect(m, part, response)
	return doc
}

func changes(d Differences) []string {
	var names []string
	for _, f := range d.Fields {
		if f.Changed {
			names = append(names, f.Name)
		}
	}
	return names
}

func TestParametersAndHeaders(t *testing.T) {
	m := &Message{Method: "POST", URL: "https://shop.test/p?q=+&q=%2B&flag&flag=&=1&x.y=A=B&&#frag?x=1",
		Media: formType, Raw: []byte("q=a+b&q=%2B&flag&empty=&name=%E4%B8%AD"),
		Headers:  http.Header{"Cookie": {"a=%2B; b=x=y", "c=+"}, "X-Foo": {"one", "two"}, "x-foo": {"three"}},
		Trailers: http.Header{"X-Foo": {"last"}}}
	r := &Message{Headers: http.Header{"sEt-CooKie": {"a=1; Expires=Thu, 01 Jan 1970 00:00:00 GMT", "b=2; Path=/"}}}
	result := InspectPair(m, r)
	if len(result.Groups) != 4 || result.Request != nil || result.Response != nil {
		t.Fatal(result)
	}
	q, form, cookie, set := result.Groups[0].Fields, result.Groups[1].Fields, result.Groups[2].Fields, result.Groups[3].Fields
	if len(q) != 8 || q[0].Value != "+" || q[1].Value != "+" || *q[1].Raw != "q=%2B" || !q[2].Flag || q[3].Flag || q[4].Name != "" || q[5].Value != "A=B" || !q[7].Flag || *q[7].Raw != "" {
		t.Fatal(q)
	}
	if form[0].Value != "a b" || form[1].Value != "+" || form[4].Value != "中" || !form[2].Flag {
		t.Fatal(form)
	}
	if len(cookie) != 3 || cookie[0].Value != "%2B" || cookie[1].Value != "x=y" || cookie[2].Value != "+" || len(set) != 2 || set[1].Value != "2; Path=/" {
		t.Fatal(cookie, set)
	}
	if query("https://shop.test/#foo?x") != "" || decode("%ZZ", false) != "%ZZ" {
		t.Fatal("query")
	}
	qDoc := fullView(m, "query", false)
	if qDoc.Fields[0].Value != m.URL || !reflect.DeepEqual(qDoc.Fields[1:], q) {
		t.Fatal(qDoc)
	}
	if got := fullView(r, "headers", true); got.Fields[0].Kind != "header" || got.Fields[1].Value != "b=2; Path=/" || got.Fields[3].Kind != "setCookie" {
		t.Fatal(got)
	}
	if got := fullView(m, "headers", false); got.Fields[5].Kind != "trailer" {
		t.Fatal(got)
	}
	if got := fullView(m, "form", false); !reflect.DeepEqual(got.Fields, form) {
		t.Fatal(got)
	}
	if got := fullView(r, "form", false); got.Notice == "" || len(got.Fields) != 0 {
		t.Fatal(got)
	}
	n := *m
	n.Raw = []byte("q=a%20b&q=X&flag=&empty&name=%E4%B8%AD")
	n.URL = strings.Replace(m.URL, "x.y=A=B", "x.y=1", 1)
	diff := compare(t, "parameters", m, &n)
	if !slices.Equal(changes(diff), []string{`查询 · ["x.y"]`, "表单 · q #2", "表单 · flag", "表单 · empty"}) {
		t.Fatal(diff, changes(diff))
	}
	if len(changes(compare(t, "query", m, &n))) != 1 || len(changes(compare(t, "form", m, &n))) != 3 {
		t.Fatal("field families overlapped")
	}
	n.Headers = http.Header{"cookie": m.Headers["Cookie"], "x-foo": {"one", "two", "three"}, "X-Nil": nil}
	n.Trailers = nil
	h := compare(t, "headers", m, &n)
	if !slices.Equal(changes(h), []string{"尾部 · x-foo"}) || *h.Fields[1].A != "one\ntwo\nthree" || h.Fields[2].B != nil {
		t.Fatal(h)
	}
}

func TestParameterBoundsAndMissing(t *testing.T) {
	if PreviewQuery("/?").Count != 0 {
		t.Fatal("empty preview")
	}
	long := strings.Repeat("x", 1023) + "🍊"
	preview := PreviewQuery("/?flag&flag=&" + long + "=" + long + "&q=a+b&q=%2B&&" + strings.Repeat("q=0&", 600))
	if preview.Count != 607 || len(preview.Fields) != 6 || !preview.Fields[0].Flag || preview.Fields[1].Flag ||
		preview.Fields[2].Value != strings.Repeat("x", 1023)+"…" || preview.Fields[3].Value != "a+b" || preview.Fields[4].Value != "+" {
		t.Fatal(preview)
	}
	prefix := strings.Repeat("q=1&", 512)
	m := &Message{Media: formType, Raw: []byte(prefix), Headers: http.Header{"Cookie": {strings.Repeat("x=1;", 512)}}}
	n := &Message{Media: formType, Raw: []byte(prefix + "q=2")}
	a := InspectPair(m, nil)
	if len(a.Groups) != 2 || len(a.Groups[0].Fields) != 512 || !a.Groups[0].Incomplete || !a.Groups[1].Incomplete {
		t.Fatal("parameter limit")
	}
	d := compare(t, "form", m, n)
	if d.Incomplete || len(d.Notices) != 1 || len(changes(d)) != 1 || *d.Fields[512].A != "" || *d.Fields[512].B != "q=2" {
		t.Fatal("lost suffix")
	}
	m.Partial = true
	m.Raw = []byte("p=a")
	if !fullView(m, "form", false).Incomplete {
		t.Error("partial form")
	}
	m.Raw = []byte{255}
	if !fullView(m, "form", false).Incomplete || !compare(t, "form", m, n).Incomplete {
		t.Error("binary form")
	}
	m.Issue = "decode failed"
	if fullView(m, "form", false).Notice != m.Issue || !slices.Contains(compare(t, "form", m, nil).Notices, m.Issue) {
		t.Error("decode issue")
	}
	if !fullView(nil, "query", false).Incomplete || !compare(t, "headers", m, nil).Incomplete {
		t.Error("missing")
	}
}

func TestJSONPathsAndExactNumbers(t *testing.T) {
	s := "\uFEFF" + `{"items":[{"id":9007199254740993,"id":9007199254740994}],"a.b":"line\nbreak","a":{"b":-1.00e+30},"other":[{},[],null,false],"a":{"":"ok"},"中文-_٢":0}`
	want := []string{"items[0].id", "items[0].id#2", `["a.b"]`, "a.b", "other[0]", "other[1]", "other[2]", "other[3]", `a#2[""]`, "中文-_٢"}
	m := &Message{Raw: []byte(s)}
	doc := fullView(m, "body", true)
	if doc.Kind != "json" || len(doc.Fields) != len(want) {
		t.Fatal(doc)
	}
	for i, f := range doc.Fields {
		if f.Name != want[i] {
			t.Error(i, f)
		}
	}
	if doc.Fields[0].Value != "9007199254740993" || doc.Fields[2].Value != "line\nbreak" || doc.Fields[3].Value != "-1.00e+30" {
		t.Fatal(doc)
	}
	r := &Message{Raw: []byte(`{"items":[{"id":"9007199254740993"}]}`)}
	d := compare(t, "body", m, r)
	if d.Kind != "json" || *d.Fields[0].A != "9007199254740993" || *d.Fields[0].B != `"9007199254740993"` || *d.Fields[2].A != `"line\nbreak"` || d.Fields[1].B != nil {
		t.Fatal(d)
	}
	if got := changes(compare(t, "body", &Message{Raw: []byte("{}")}, &Message{Raw: []byte(`{"正文":{}}`)})); !slices.Equal(got, []string{"$", "正文"}) {
		t.Fatal(got)
	}
}

func TestInvalidTextIsNotCollapsed(t *testing.T) {
	if decode("%FF", false) != "%FF" || decode("%FE", false) != "%FE" {
		t.Fatal("different invalid query values collapsed")
	}
	m := func(s string) *Message { return &Message{Raw: []byte(s)} }
	left, right := m(`{"x":"\ud810"}`), m(`{"x":"\ud811"}`)
	if d := compare(t, "body", left, right); d.Kind != "text" || !d.Fields[0].Changed {
		t.Fatal(d)
	}
	if leaves(`{"\ud800\u0000":false}`) != nil || leaves(`["\uDF00"]`) != nil {
		t.Fatal("unpaired surrogate")
	}
	fields := leaves(`["\uD83C\uDF4A","\\ud800","\u002f","\n"]`)
	if len(fields) != 4 || fields[0].Value != "🍊" || fields[1].Value != `\ud800` || fields[2].Value != "/" {
		t.Fatal(fields)
	}
}

func TestUnavailablePreviewIsNotEmpty(t *testing.T) {
	missing, empty := &Message{Partial: true}, &Message{}
	for _, part := range []string{"body", "bytes"} {
		for _, m := range []*Message{nil, missing} {
			if doc := fullView(m, part, true); !doc.Incomplete || doc.Kind != "missing" || len(doc.Fields) != 0 {
				t.Fatal(doc)
			}
			if d := compare(t, part, m, m); !d.Incomplete || d.Kind != "missing" || len(d.Fields) != 0 {
				t.Fatal(d)
			}
		}
	}
	if d := compare(t, "body", missing, empty); !d.Incomplete || d.Fields[0].A != nil || *d.Fields[0].B != "" {
		t.Fatal(d)
	}
	if d := compare(t, "body", empty, missing); !d.Incomplete || d.Fields[0].B != nil || *d.Fields[0].A != "" {
		t.Fatal(d)
	}
}

func TestJSONLimitsFallbackAndPartial(t *testing.T) {
	depth := func(n int) string { return strings.Repeat("[", n) + "0" + strings.Repeat("]", n) }
	items := func(n int) string { return "[" + strings.Repeat("1,", n-1) + "2]" }
	long := func(n int) string { return `{"` + strings.Repeat("🍊", n) + `":[1,2,3]}` }
	for _, s := range []string{depth(64), items(500), long(31000), "  []"} {
		if leaves(s) == nil {
			t.Errorf("rejected valid document length %d", len(s))
		}
	}
	for _, s := range []string{depth(65), items(501), long(33000), "{", `{"a":1} {}`, `{"a":}`, `{"a":1,}`, "[1", "[true,,1]", "1", "\xff"} {
		if leaves(s) != nil {
			t.Errorf("accepted invalid document length %d", len(s))
		}
	}
	large := items(6000)
	d := compare(t, "body", &Message{Raw: []byte(large)}, &Message{Raw: []byte(large + "x")})
	if d.Kind != "text" || len(d.Fields) != 1 || !d.Fields[0].Changed || len(d.Notices) != 1 {
		t.Fatal("structured cutoff hid tail")
	}
	m := &Message{Raw: []byte(`{"ok":true}`), Partial: true}
	n := *m
	n.Partial = false
	if got := fullView(m, "body", true); !got.Incomplete || got.Kind != "text" || got.Notice == "" {
		t.Fatal(got)
	}
	if got := compare(t, "body", m, &n); !got.Incomplete || got.Kind != "text" {
		t.Fatal(got)
	}
	m.Media, m.Partial, m.Raw = "application/json", false, nil
	if m.JSON() != nil {
		t.Fatal("empty")
	}
	m.Raw = []byte{255}
	if !m.JSON().Incomplete {
		t.Fatal("binary JSON")
	}
	m.Raw = []byte("{")
	if !m.JSON().Incomplete {
		t.Fatal("invalid JSON")
	}
	m.Issue = "bad"
	if m.JSON().Notice != "bad" {
		t.Fatal("bad encoding")
	}
}

func TestTextAndRawBytes(t *testing.T) {
	m := func(s string) *Message { return &Message{Raw: []byte(s)} }
	d := compare(t, "body", m("a\nb\nc"), m("a\nnew\nb\nc"))
	if !slices.Equal(changes(d), []string{"行  — → 2"}) || *d.Fields[1].B != "new" || d.Fields[1].A != nil {
		t.Fatal(d)
	}
	d = compare(t, "body", m("a\nb\nc\n"), m("A\nb"))
	if !slices.Equal(changes(d), []string{"行  1 → 1", "行  3 → —", "行  4 → —"}) {
		t.Fatal(d)
	}
	many := strings.Repeat("line\n", 500)
	if len(compare(t, "body", m(many), m(many+"tail")).Fields) != 1 {
		t.Fatal("large LCS")
	}
	d = compare(t, "body", nil, m(""))
	if !d.Incomplete || d.Fields[0].A != nil || *d.Fields[0].B != "" {
		t.Fatal(d)
	}
	d = compare(t, "body", m("\x00a"), m("\x00bc"))
	if d.Kind != "bytes" || *d.ByteChanges != 2 || *d.Fields[0].A != "00 61" || *d.Fields[0].B != "00 62 63" {
		t.Fatal(d)
	}
	d = compare(t, "bytes", nil, m("0123456789"))
	if d.Fields[1].Name != "0x0008" || *d.ByteChanges != 10 || d.Fields[1].A != nil {
		t.Fatal(d)
	}
	packed := &Message{Raw: []byte("packed"), Decoded: []byte("text")}
	if got := compare(t, "body", packed, m("text")); len(got.Notices) != 1 || got.Fields[0].Changed {
		t.Fatal(got)
	}
	if got := compare(t, "bytes", packed, m("text")); *got.ByteChanges != 6 {
		t.Fatal(got)
	}
	packed.Issue = "invalid"
	if got := fullView(packed, "body", true); got.Kind != "bytes" || !strings.Contains(got.Notice, packed.Issue) {
		t.Fatal(got)
	}
	packed.Partial = true
	if !fullView(packed, "bytes", true).Incomplete {
		t.Fatal("partial bytes")
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := Compare(ctx, m("a\nb"), m("a"), "body"); err != context.Canceled {
		t.Fatal(err)
	}
}

func TestWindowDoesNotChangeResults(t *testing.T) {
	a := &Message{Raw: make([]byte, 8*53+3),
		Headers: http.Header{"Cookie": {"a=1; b=2"}, "X-Tag": {"one", "two"}}, Trailers: http.Header{"X-Tag": {"last"}}}
	b := &Message{Raw: make([]byte, 8*52+1),
		Headers: http.Header{"Cookie": {"a=1; b=2"}, "X-Tag": {"one", "three"}}, Trailers: http.Header{"Other": {"last"}}}
	for _, at := range []int{0, 1, 8, 87, 168, 320, 415, 416} {
		a.Raw[at] = 255
	}
	for _, part := range []string{"bytes", "body", "headers", "query"} {
		all := fullView(a, part, false)
		diff := compare(t, part, a, b)
		if (part == "body" || part == "bytes") && (*diff.ByteChanges != 18 || len(changes(diff)) != 8) {
			t.Fatal(part, diff)
		}
		for _, limit := range []int{1, 2, 7, 40, 80} {
			for offset := 0; offset < len(all.Fields)+limit; offset += limit {
				page, total := (Window{Offset: offset, Limit: limit}).Inspect(a, part, false)
				want := all.Fields[min(offset, len(all.Fields)):min(offset+limit, len(all.Fields))]
				if total != len(all.Fields) || len(page.Fields) != len(want) ||
					len(want) > 0 && !reflect.DeepEqual(page.Fields, want) || page.Kind != all.Kind {
					t.Fatalf("%s offset=%d limit=%d: %+v", part, offset, limit, page)
				}
			}
			for _, only := range []bool{false, true} {
				want := slices.Clone(diff.Fields)
				if only {
					want = slices.DeleteFunc(want, func(f Difference) bool { return !f.Changed })
				}
				for offset := 0; offset < len(want)+limit; offset += limit {
					w := Window{Offset: offset, Limit: limit, OnlyChanged: only}
					page, counts, err := w.Compare(t.Context(), a, b, part)
					batch := want[min(offset, len(want)):min(offset+limit, len(want))]
					if err != nil || counts.Total != len(diff.Fields) || counts.Changed != len(changes(diff)) ||
						counts.Visible(only) != len(want) || !reflect.DeepEqual(page.ByteChanges, diff.ByteChanges) ||
						!reflect.DeepEqual(page.Fields, batch) {
						t.Fatalf("%s %+v: %+v %+v %v", part, w, counts, page, err)
					}
				}
			}
		}
	}
}

// Raw parameters must round-trip even with malformed escapes or a display
// limit. Distinct JSON paths must never collapse when aligned by name.
func FuzzRetainedFields(f *testing.F) {
	for _, s := range []string{
		`{"a.b":0,"a":{"b":1},"a":false,"a#2":null,"":[{},[]]}`,
		`[{"items[0]":"\ud83c\udf4a","items":[2]}]`,
		`{"k":"\ud800"}`, "\uFEFF{}", "q=&q=+&q=%2B&flag&&x=%ff&", strings.Repeat("x&", parameterLimit),
		"\x00\xff", "a\nb\n\n",
	} {
		f.Add(s)
	}
	f.Fuzz(func(t *testing.T, raw string) {
		if len(raw) > 64<<10 {
			return
		}
		params, rest := parameters("form", raw)
		var original []string
		for _, p := range params {
			original = append(original, *p.Raw)
		}
		if rest != nil {
			original = append(original, *rest)
		}
		if len(params) > parameterLimit || strings.Join(original, "&") != raw {
			t.Fatal("lost parameter spelling or suffix")
		}
		m := &Message{Raw: []byte(raw), Media: "application/json"}
		doc := fullView(m, "body", false)
		if doc.Kind == "json" && (len(doc.Fields) == 0 || len(doc.Fields) > fieldLimit ||
			!json.Valid([]byte(strings.TrimPrefix(raw, "\uFEFF")))) {
			t.Fatal("invalid structured preview")
		}
		for _, part := range []string{"body", "form"} {
			if part == "form" {
				m.Media = formType
			}
			_, counts, err := (Window{OnlyChanged: true, Limit: 1}).Compare(t.Context(), m, m, part)
			if err != nil || counts.Changed != 0 {
				t.Fatalf("%s aligned identical input to different fields: %+v, %v", part, counts, err)
			}
		}
	})
}

package query

import (
	"context"
	"errors"
	"slices"
	"strings"
	"testing"
)

func selected(t *testing.T, rows []Row, filter Filter, results Results, want ...uint32) {
	t.Helper()
	plan, err := Compile(filter, results)
	if err != nil {
		t.Fatal(err)
	}
	result, err := plan.Select(t.Context(), rows, "demo", nil)
	if err != nil || !slices.Equal(result.Positions, want) {
		t.Fatalf("filter %+v: got %v, want %v, err %v", filter, result.Positions, want, err)
	}
}

func TestOrderAndClock(t *testing.T) {
	rows := []Row{
		{Session: "demo", At: 60001, Size: 70, Duration: 5},
		{Session: "demo", At: 60003, Size: 90, Duration: 2},
		{Session: "demo", At: 60001, Size: 90, Duration: 5},
		{Session: "demo", At: 60002, Size: 70, Duration: 2},
		{Session: "other", At: 60002, Size: 140, Duration: 100},
	}
	selected(t, rows, Filter{}, Results{}, 1, 3, 2, 0)
	selected(t, rows, Filter{Order: "oldest"}, Results{}, 0, 2, 3, 1)
	selected(t, rows, Filter{Order: "duration"}, Results{}, 2, 0, 1, 3)
	selected(t, rows, Filter{Order: "size"}, Results{}, 1, 2, 3, 0)
	selected(t, rows, Filter{SinceMs: 60001, UntilMs: 60003}, Results{}, 3, 2, 0)
	selected(t, rows, Filter{Minutes: 1, NowMs: 120002}, Results{}, 1, 3)
	selected(t, rows, Filter{Minutes: 1, NowMs: 120002, SinceMs: 60001, UntilMs: 60002}, Results{})
	selected(t, rows, Filter{Minutes: 1, NowMs: 120001, SinceMs: 60003}, Results{}, 1)
	selected(t, rows, Filter{Query: "08:01:00", TimeZone: "Asia/Shanghai"}, Results{}, 1, 3, 2, 0)
	selected(t, rows, Filter{Query: "08:01:00", TimeZone: "UTC"}, Results{})
	selected(t, rows, Filter{Query: "05:31:00", TimeZone: "GMT+05:30"}, Results{}, 1, 3, 2, 0)
	selected(t, rows, Filter{Query: "20:01:00", TimeZone: "UTC-04:00"}, Results{}, 1, 3, 2, 0)
}

func TestProtocolLayers(t *testing.T) {
	for _, tc := range []struct {
		row       Row
		want      []string
		encrypted bool
	}{
		{Row{Method: "POST", Protocol: "HTTPS/3", Application: "DoH"}, []string{"HTTP", "HTTP/3", "QUIC", "DoH", "DNS"}, false},
		{Row{Method: "GET", Protocol: "HTTP/2.0", Application: "gRPC"}, []string{"HTTP", "HTTP/2", "gRPC"}, false},
		{Row{Method: "GET", Protocol: "HTTP/1.1", Application: "WebSocket"}, []string{"HTTP", "HTTP/1.x", "WebSocket"}, false},
		{Row{Protocol: "QUIC", Application: "DoQ"}, []string{"QUIC", "DoQ", "DNS"}, true},
		{Row{Protocol: "TLS", Application: "DoT"}, []string{"TLS", "DoT", "DNS"}, true},
		{Row{Protocol: "DTLS"}, []string{"DTLS"}, true},
		{Row{Source: "离线明文", Protocol: "TLS"}, []string{"HTTP"}, false},
		{Row{Protocol: "mDNS/1", Application: "mDNS"}, []string{"mDNS", "DNS"}, false},
		{Row{Protocol: "UDP", Application: "LLMNR"}, []string{"UDP", "LLMNR", "DNS"}, false},
		{Row{}, nil, false},
	} {
		if !slices.Equal(tc.row.Protocols(), tc.want) || tc.row.Encrypted() != tc.encrypted {
			t.Errorf("%+v: %v", tc.row, tc.row.Protocols())
		}
	}
}

func TestCombinedFiltersAndKeywords(t *testing.T) {
	x := Row{Session: "demo", ID: "a", At: 1, App: "app.example", Host: "Api.Test", IP: "192.0.2.1", Protocol: "HTTPS/3",
		Method: "POST", Path: "/v1/checkout?ref=.js", State: "已修改", Code: 503, DeliveredCode: 202, Application: "DoH",
		Origin: "https://api.test", ResponseType: "application/json", Comment: "用户备注", Highlight: "blue", StreamID: "12345",
		Duration: 150, Size: 128, HasParameters: true, Breakpoint: true, CanReplay: true, ResponseAction: "修改放行"}
	rows := []Row{x, {Session: "demo", ID: "b", At: 2, Protocol: "TLS", State: "已阻断", DeliveredCode: 403},
		{Session: "demo", ID: "c", At: 3, Protocol: "HTTPS/2", Method: "GET", Path: "/bundle.MJS?v=2",
			Code: 200, Application: "gRPC", GRPCStatus: "7", Parent: "a", Partial: true}}
	filter := Filter{Category: "http", Query: "HTTP/3", Target: "app.example", Host: "API.TEST", ExactHost: true,
		Methods: []string{"GET", "POST"}, Protocols: []string{"DNS", "TLS"}, Status: 2, MinBytes: 128, MinMillis: 150,
		Content: "modified", Breakpoint: true, WithResponse: true, WithParameters: true, HideStatic: true,
		UpstreamCode: new(503), ClientCode: new(202), IsFailure: new(true), Mime: "application/json", Annotation: "any",
		Site: &Site{Origin: x.Origin, Method: "POST", Path: "/v1/checkout"}}
	selected(t, rows, filter, Results{}, 0)
	for _, change := range []func(*Filter){
		func(f *Filter) { f.Host = x.IP }, func(f *Filter) { f.Target = "other" }, func(f *Filter) { f.Status = 5 },
		func(f *Filter) { f.MinBytes++ }, func(f *Filter) { f.MinMillis++ }, func(f *Filter) { f.Mime = "text/plain" },
		func(f *Filter) { f.Query = "outside" }, func(f *Filter) { f.Annotation = "red" }, func(f *Filter) { f.Content = "replay" },
		func(f *Filter) { f.Protocols = []string{"HTTP/2"} }, func(f *Filter) { f.Methods = []string{"PATCH"} },
		func(f *Filter) { f.Site = &Site{Origin: x.Origin, Method: x.Method, Path: "/v1/checkout/"} },
	} {
		bad := filter
		change(&bad)
		selected(t, rows, bad, Results{})
	}
	for _, term := range []string{"  aPi.TesT ", "192.0.2", "DoH", "QUIC", "DNS", "POST", "已修改", "checkout?", "application/JSON", "备注", "12345", "503", "202"} {
		selected(t, rows[:1], Filter{Query: term}, Results{}, 0)
	}
	for _, annotation := range []string{"any", "note", "color", "blue"} {
		selected(t, rows, Filter{Annotation: annotation}, Results{}, 0)
	}
	for name, position := range map[string]uint32{"replayable": 0, "blocked": 1, "encrypted": 1, "modified": 0, "partial": 2, "replay": 2} {
		selected(t, rows, Filter{Content: name}, Results{}, position)
	}
	selected(t, rows, Filter{Host: "192.0"}, Results{}, 0)
	selected(t, rows, Filter{Category: "connections"}, Results{}, 1)
	selected(t, rows, Filter{Category: "failures"}, Results{}, 2, 0)
	selected(t, rows, Filter{Status: 4}, Results{}, 1)
	selected(t, rows, Filter{GRPCStatus: new(7)}, Results{}, 2)
	selected(t, rows, Filter{HideStatic: true}, Results{}, 1, 0)
	selected(t, rows, Filter{Site: &Site{Origin: x.Origin, Path: "/v1/"}}, Results{}, 0)
}

func TestPointInTimeSearchAndTags(t *testing.T) {
	rows := []Row{{Session: "demo", ID: "a", Method: "GET"}, {Session: "demo", ID: "b", Method: "GET"},
		{Session: "demo", ID: "c", Method: "POST"}, {Session: "demo", ID: "d", Method: "POST"}}
	key := TagKey{"catalog", "标签"}
	input := Results{Tags: map[string]RowTags{
		"a": {Labels: []Tag{{TagKey: key, Source: "供应商"}}}, "b": {}, "c": {Failed: true},
	}}
	selected(t, rows, Filter{Tags: &TagFilter{Tagged: false}}, input, 1)
	selected(t, rows, Filter{Tags: &TagFilter{Tagged: true}}, input, 0)
	selected(t, rows, Filter{Tags: &TagFilter{Keys: []TagKey{key}}}, input, 0)
	selected(t, rows, Filter{Tags: &TagFilter{Keys: []TagKey{{"other", "标签"}}}}, input)
	selected(t, rows, Filter{Query: "供应商"}, input, 0)
	input.InlineIDs = []string{"a", "d"}
	selected(t, rows, Filter{Query: "POST"}, input, 3, 2, 0)
	input.TextIDs = []string{"c", "b", "a"}
	selected(t, rows, Filter{Query: "POST"}, input, 2, 0)
	input.WithinIDs = []string{"b", "a"}
	selected(t, rows, Filter{Query: "POST"}, input, 0)
	input.TextIDs = []string{}
	selected(t, rows, Filter{Query: "POST"}, input)
}

func TestScopeAddressAndSegments(t *testing.T) {
	s, err := compileScope([]Rule{
		{Address: "api.example.test/v1/orders", Excluded: true},
		{Address: "HTTPS://Example.Test./v1", Subdomains: true},
		{Address: "api.example.test/v1/new", Excluded: true, Enabled: new(false)},
		{Address: "http://[::1]:8080/orders", Exact: true},
		{Address: "例子.test/商品"},
	})
	if err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		origin, path string
		want         bool
	}{
		{"https://api.example.test:443", "/v1", true},
		{"https://ab--gateway.example.test", "/v1/items", true},
		{"https://api.example.test", "/v1/new", true},
		{"https://api.example.test", "/v1/orders/1", false},
		{"https://api.example.test", "/v1/orders-old", true},
		{"https://example.test", "/v10", false},
		{"https://example.test", "/v1%2Fnew", false},
		{"https://badexample.test", "/v1", false},
		{"https://example.test.bad", "/v1", false},
		{"http://example.test", "/v1", false},
		{"https://example.test:80", "/v1", false},
		{"http://[0:0:0:0:0:0:0:1]:8080", "/orders", true},
		{"http://[::1]:8080", "/orders/", false},
		{"https://xn--fsqu00a.test:8443", "/%E5%95%86%E5%93%81/1", true},
		{"https://xn--fsqu00a.test", "/%E5%95%86%E5%93%81%2F1", false},
		{"", "/v1", false},
	} {
		if s.contains(tc.origin, tc.path) != tc.want {
			t.Errorf("%+v", tc)
		}
	}
	s, err = compileScope([]Rule{{Address: "other.test", Excluded: true}})
	if err != nil || !s.contains("https://example.test", "") || s.contains("", "") || s.contains("http://other.test", "/") {
		t.Fatal("exclude-only scope", err)
	}
	if validHyphens("xn--aaa.test") || validHyphens("xn----lb7ap09a.test") {
		t.Fatal("invalid ACE label or encoded leading hyphen")
	}
	for _, bad := range []string{"", "https://", "ftp://local", "x:0", "x:", "x:65536", "u:p@host", "https://x/?q",
		"*.example.test", "example.test#x", "example.test/%", "[::1", "[fe80::1%25eth0]", "a b", "x:abc", "a..b", "abc/%FG",
		"-foo.test", "a.foo-.test", "-例子.test", "例子-.test", "xn--aaa.test", strings.Repeat("a", 2049)} {
		if _, err := ParseAddress(bad); err == nil {
			t.Errorf("accepted %q", bad)
		}
	}
	for _, rules := range [][]Rule{
		{{Address: "127.0.0.1", Subdomains: true}}, {{Address: "[::1]", Subdomains: true}},
		{{Address: "https://a.test"}, {Address: "HTTPS://A.TEST:443/", Enabled: new(false)}}, make([]Rule, 65),
	} {
		if _, err := compileScope(rules); err == nil {
			t.Error("invalid rules", rules)
		}
	}
}

func TestCancelAndSkipUnneededText(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	p, err := Compile(Filter{Methods: []string{"GET"}, Text: &TextQuery{Scope: "all", Term: "sample"}}, Results{})
	if err != nil {
		t.Fatal(err)
	}
	rows := []Row{{Session: "demo", Method: "PUT"}, {Session: "demo", Method: "GET"}, {Session: "demo", Method: "GET"}}
	calls := 0
	_, err = p.Select(ctx, rows, "demo", func(i int, _ *TextQuery) bool {
		if i != 1 {
			t.Fatal("unexpected row", i)
		}
		calls++
		cancel()
		return true
	})
	if !errors.Is(err, context.Canceled) || calls != 1 {
		t.Fatal(err, calls)
	}
}

func TestUnicodeAndPreset(t *testing.T) {
	rows := []Row{{Session: "demo", App: "ΔΡΌΜΟΣ", Host: "ı.example.test", At: -1}}
	selected(t, rows, Filter{Host: "I.EXAMPLE.TEST", ExactHost: true, Query: "δρόμος"}, Results{}, 0)
	// U+023A folds to the longer UTF-8 encoding of U+2C65. A field
	// that grows past the scratch buffer must still match at its end.
	rows[0].Comment = strings.Repeat("Ⱥ", 60) + "尾"
	rows[0].Path = strings.Repeat("/Ab", 80) + "/END"
	selected(t, rows, Filter{Query: "ⱥ尾"}, Results{}, 0)
	selected(t, rows, Filter{Query: "ab/end"}, Results{}, 0)
	selected(t, rows, Filter{Query: "/endⱥ"}, Results{})
	f := Filter{Category: "connections", Order: "oldest", Content: "blocked", SinceMs: 10, UntilMs: 11, Minutes: 15,
		NowMs: 99, Scope: &[]Rule{{Address: "example.test"}}, Site: &Site{Origin: "https://example.test"},
		Tags: &TagFilter{Keys: []TagKey{{"p", "本地标签"}}}, Text: &TextQuery{Term: "term", Scope: "tags", Negative: true}}
	saved, err := f.Preset(strings.Repeat("🚀", 16))
	if err != nil || saved.Category != 2 || saved.Content != 6 || saved.Order != "OLDEST" || saved.Minutes != 15 || !saved.Scope ||
		saved.Site.Origin != f.Site.Origin || !saved.Text.Negative || saved.Tags.Keys[0].Plugin != "p" {
		t.Fatal(saved, err)
	}
	for _, name := range []string{" ", strings.Repeat("🚀", 17)} {
		if _, err := f.Preset(name); err == nil {
			t.Fatal(name)
		}
	}
	if _, err := (Filter{Order: "bad"}).Preset("name"); err == nil {
		t.Fatal("invalid order")
	}
	base, err := (Filter{}).Preset("name")
	if err != nil || base.Order != "NEWEST" || base.Category != 0 || base.Scope || base.Methods == nil || base.Protocols == nil {
		t.Fatal(base, err)
	}
}

func TestInvalidAndEmptyScopes(t *testing.T) {
	for _, f := range []Filter{
		{Query: "12:23", TimeZone: "Local"}, {Query: "12:23", TimeZone: "../bad"},
		{Scope: &[]Rule{{Address: "bad:0"}}}, {Content: "unknown"}, {Order: "random"},
		{Status: 6}, {Annotation: "invalid"}, {Minutes: 5}, {NowMs: -1}, {Minutes: -5},
		{Site: &Site{Origin: "https://example.test", Path: "/a?x"}}, {Inline: true, Query: " "},
		{MinBytes: -1}, {MinMillis: -1}, {Category: "unknown"}, {Methods: []string{""}},
	} {
		if _, err := Compile(f, Results{}); err == nil {
			t.Fatalf("accepted %+v", f)
		}
	}
	row := []Row{{Session: "demo", Origin: "https://api.example.test", Path: "/a/b"}}
	selected(t, row, Filter{Scope: &[]Rule{}}, Results{})
	selected(t, row, Filter{Scope: &[]Rule{{Address: "example.test", Excluded: true, Enabled: new(false)}}}, Results{})
	selected(t, row, Filter{Scope: &[]Rule{{Address: "example.test/a/", Subdomains: true}}}, Results{}, 0)
	selected(t, row, Filter{Scope: &[]Rule{{Address: "example.test/a/", Subdomains: true, Exact: true}}}, Results{})
}

func TestMissingFactsAreNotSuccessfulOrInScope(t *testing.T) {
	rows := []Row{
		{Session: "demo", ID: "invalid", Origin: "ftp://example.test", Path: "/sample.json", At: 1},
		{Session: "demo", ID: "rpc", Origin: "https://example.test", Application: "gRPC", Code: 200, At: 2},
		{Session: "demo", ID: "ok", Origin: "https://example.test", Code: 200, At: 3},
		{Session: "demo", ID: "failed", Origin: "https://example.test", State: "响应不完整", At: 4},
	}
	for _, tc := range []struct {
		filter   Filter
		coverage bool
		want     []uint32
	}{
		{Filter{HideStatic: true}, false, []uint32{3, 2, 1, 0}},
		{Filter{Scope: &[]Rule{{Address: "excluded.example.test", Excluded: true}}}, false, []uint32{3, 2, 1}},
		{Filter{IsFailure: new(false)}, true, []uint32{2}},
		{Filter{Category: "failures"}, true, []uint32{3}},
		{Filter{IsFailure: new(true)}, true, []uint32{3}},
	} {
		if tc.filter.NeedsOutcome() != tc.coverage {
			t.Fatal("wrong coverage flag", tc.filter)
		}
		p, err := Compile(tc.filter, Results{})
		if err != nil {
			t.Fatal(err)
		}
		result, err := p.Select(t.Context(), rows, "demo", nil)
		if err != nil || result.UnknownFailures != 2 || !slices.Equal(result.Positions, tc.want) {
			t.Fatal(tc.filter, result, err)
		}
	}
}

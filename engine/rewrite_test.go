package main

import (
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
)

func generated(t *testing.T, stage string, changes ...rewrite) Script {
	t.Helper()
	source, err := generateScript(stage, changes)
	if err != nil {
		t.Fatal(err)
	}
	s := Script{Rule: Rule{Action: stage, Path: "/v2/items"}, Source: source}
	if err := checkScript(s); err != nil {
		t.Fatal(err, source)
	}
	return s
}

func TestGeneratedResponse(t *testing.T) {
	value := "$&$1`\n\"; response.status = 404; // 你好\u2028"
	s := generated(t, "response",
		rewrite{Kind: "status", Value: "201"},
		rewrite{Kind: "header", Key: "X-Example", Value: "new"},
		rewrite{Kind: "removeHeader", Key: "CONTENT-Type"},
		rewrite{Kind: "replace", Key: "stock", Value: "count"},
		rewrite{Kind: "json", Key: "items[1].count", Value: "9"},
		rewrite{Kind: "json", Key: "items[0].name", Value: jsLiteral(value)})
	run, err := newEngine().testScript(s, "")
	if err != nil || !run.Changed || !run.Matches || run.After.Status != 201 ||
		run.After.Headers["x-example"][0] != "new" || len(run.After.Headers) != 1 {
		t.Fatalf("result %+v, %v", run, err)
	}
	var data struct {
		Items []struct {
			Name  string
			Count int
		}
	}
	if err = json.Unmarshal([]byte(*run.After.Body), &data); err != nil || len(data.Items) != 2 ||
		data.Items[0].Name != value || data.Items[0].Count != 4 || data.Items[1].Count != 9 {
		t.Fatal(*run.After.Body, err)
	}
	if strings.Count(s.Source, "function setJSON(") != 1 {
		t.Fatal("duplicated helper")
	}
}

func TestGeneratedLiveCapture(t *testing.T) {
	r := setup(t)
	req := generated(t, "request", rewrite{Kind: "query", Key: "page", Value: "2"})
	resp := generated(t, "response", rewrite{Kind: "json", Key: "[0]", Value: `"pine"`}, rewrite{Kind: "status", Value: "201"})
	req.Enabled, resp.Enabled = true, true
	r.rules(nil, req, resp)
	got := <-r.fetch(t.Context(), "/v2/items?page=1")
	if got.code != 201 || got.body != `["pine"]` || <-r.origin != "/v2/items?page=2" {
		t.Fatal(got)
	}
	x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已修改" })
	if len(x.ScriptRuns) != 2 || x.Request.URL != "http://api.test/v2/items?page=1" ||
		string(x.Response.Body) != `["oak"]` || string(x.Delivered.Body) != got.body {
		t.Fatal(x)
	}
}

func TestGeneratedRequest(t *testing.T) {
	s := generated(t, "request",
		rewrite{Kind: "method", Value: "post"},
		rewrite{Kind: "query", Key: "page", Value: "2 &+"},
		rewrite{Kind: "query", Key: "新", Value: "?"},
		rewrite{Kind: "path", Value: "/other/$1"},
		rewrite{Kind: "body", Value: "a.a."},
		rewrite{Kind: "replace", Key: ".", Value: "$&\n\"; throw Error(); //"})
	x := Exchange{Request: &Message{Method: "GET", URL: "https://a.test:8000/items?%70age=1&flag&x=+&page=2"}}
	edit := x.applyScript(context.Background(), &s, "")
	if edit == nil || edit.Method != "POST" || edit.URL != "https://a.test:8000/other/$1?%70age=2%20%26%2B&flag&x=+&page=2%20%26%2B&%E6%96%B0=%3F" ||
		string(edit.Body) != strings.Repeat("a$&\n\"; throw Error(); //", 2) {
		t.Fatal(edit, x.ScriptRuns)
	}
}

func TestGeneratedJSON(t *testing.T) {
	x := Exchange{Request: &Message{Method: "POST", URL: "https://a.test/",
		Body: []byte(`[{"a.b":false, "id":9223372036854775807}]`)}}
	for _, path := range []string{"[0].constructor", "[0].__proto__.x", "[0].id.rawJSON", "[1].a", "length", "[0].a.b"} {
		s := generated(t, "request", rewrite{Kind: "json", Key: path, Value: "0"})
		if edit, _, err := x.runScript(context.Background(), s, false); err != nil || edit != nil {
			t.Fatal(path, edit, err)
		}
	}
	s := generated(t, "request", rewrite{Kind: "json", Key: `[0]["a.b"]`, Value: `{"big":9223372036854775806}`})
	edit, _, err := x.runScript(context.Background(), s, false)
	if err != nil || edit == nil || string(edit.Body) != `[{"a.b":{"big":9223372036854775806},"id":9223372036854775807}]` {
		t.Fatal(edit, err)
	}
	x.Request.Headers = http.Header{"Content-Encoding": {"gzip"}}
	s = generated(t, "request", rewrite{Kind: "body", Value: "text"}, rewrite{Kind: "replace", Key: "text", Value: "x"})
	if edit, _, err = x.runScript(context.Background(), s, false); err != nil || edit != nil {
		t.Fatal("opaque body modified", edit, err)
	}
}

func TestInvalidRewrites(t *testing.T) {
	for _, change := range []rewrite{
		{Kind: "header", Key: "X Y"}, {Kind: "header", Key: "CoOkie", Value: "x"}, {Kind: "removeHeader", Key: "Host"},
		{Kind: "header", Key: "x", Value: "\r\ny: z"}, {Kind: "replace", Value: "x"}, {Kind: "json", Key: "a..b", Value: "9"},
		{Kind: "json", Key: "[0]x", Value: "0"}, {Kind: "json", Key: "foo", Value: "1; throw Error()"},
		{Kind: "body", Value: strings.Repeat("字", scriptSourceLimit/3)}, {Kind: "status", Value: "101"},
		{Kind: "status", Value: "200; throw Error()"}, {Kind: "query", Key: "p", Value: "x"}, {Kind: "unknown"},
	} {
		if _, err := generateScript("response", []rewrite{change}); err == nil {
			t.Errorf("accepted invalid %s", change.Kind)
		}
	}
	for _, change := range []rewrite{
		{Kind: "status", Value: "201"}, {Kind: "method", Value: "CONNECT"}, {Kind: "path", Value: "https://other.test/"},
		{Kind: "path", Value: "/test?q=1"}, {Kind: "query", Value: "2"},
	} {
		if _, err := generateScript("request", []rewrite{change}); err == nil {
			t.Errorf("accepted invalid %s", change.Kind)
		}
	}
}

func TestPacketPlugin(t *testing.T) {
	e := newEngine()
	x := Exchange{Summary: Summary{ID: "sample"}, Request: &Message{
		Method: "POST", URL: "https://api.test/v2/items",
		Headers: http.Header{"X-Tag": {"first", "second"}, "Cookie": {"hidden"}, "X-Keep": {"old"}},
		Body:    []byte("original"),
	}, Response: &Message{Code: 200, Partial: true}}
	e.putLocked(x)
	view, err := e.scriptSample("sample")
	if err != nil || len(view) != 1 || view["request"].Headers["cookie"] != nil ||
		*view["request"].Body != "original" || view["request"].Headers["x-tag"][1] != "second" {
		t.Fatal(view, err)
	}
	if _, err = e.scriptSample("missing"); err == nil {
		t.Fatal("missing sample fell back to demo")
	}
	s := generated(t, "request", rewrite{Kind: "headerLine", Key: "X-Tag", Index: 1, Value: "changed"})
	x.Request = &Message{Method: "POST", URL: "https://api.test/v2/items",
		Headers: http.Header{"X-Tag": {"one", "two", "three"}, "X-Keep": {"new"}}, Body: []byte("different")}
	edit := x.applyScript(context.Background(), &s, "")
	if edit == nil || strings.Join(edit.Headers.Values("X-Tag"), ",") != "one,changed,three" ||
		edit.Headers.Get("X-Keep") != "new" || string(edit.Body) != "different" {
		t.Fatal(edit)
	}
	x.Request.Headers.Set("X-Tag", "only")
	if edit = x.applyScript(context.Background(), &s, ""); edit != nil {
		t.Fatal("rewrote missing occurrence", edit)
	}
	s = generated(t, "request", rewrite{Kind: "headerLine", Key: "x-tag", Value: "first"},
		rewrite{Kind: "headerLine", Key: "x-missing", Value: "skip"}, rewrite{Kind: "body", Value: ""})
	edit = x.applyScript(context.Background(), &s, "")
	if edit == nil || edit.Headers.Get("X-Tag") != "first" || edit.Headers.Get("X-Missing") != "" || len(edit.Body) != 0 {
		t.Fatal(edit)
	}
	for _, change := range []rewrite{{Kind: "headerLine", Key: "Cookie"}, {Kind: "headerLine", Key: "X-Tag", Index: -1},
		{Kind: "headerLine", Key: "X-Tag", Value: "a\nb"}} {
		if _, err := generateScript("request", []rewrite{change}); err == nil {
			t.Fatal(change)
		}
	}
}

func TestPacketPluginLive(t *testing.T) {
	r := setup(t)
	s := generated(t, "response",
		rewrite{Kind: "body", Value: `{"items":[]}`},
		rewrite{Kind: "headerLine", Key: "X-Original", Value: "edited"})
	s.Enabled = true
	r.rules(nil, s)
	got := <-r.fetch(t.Context(), "/v2/items?page=4")
	if got.code != 200 || got.body != `{"items":[]}` || <-r.origin != "/v2/items?page=4" {
		t.Fatal(got)
	}
	x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已修改" })
	if len(x.ScriptRuns) != 1 || x.Sent != nil || string(x.Response.Body) != `["oak"]` ||
		x.Response.Headers.Get("X-Original") != "yes" || x.Delivered.Headers.Get("X-Original") != "edited" {
		t.Fatal(x)
	}
}

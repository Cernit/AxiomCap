package main

import (
	"bytes"
	"net/http"
	"strings"
	"sync"
	"testing"
	"unicode/utf8"
)

// Use the same revision, validation and receipt handling as the Android caller.
func (c readClient) testLabels(session string, ids []string, highlight string, comment *string) annotationRequest {
	q := annotationRequest{ID: uid(), Source: workingSet, Session: session, Highlight: &highlight, Comment: comment}
	for _, id := range ids {
		q.Targets = append(q.Targets, recordTarget{id, c.rowRevision(session, id, c.e.rows[id].changedAt)})
	}
	return q
}

func (e *Engine) changeLabels(session string, ids []string, highlight string, comment *string) (int, error) {
	c := e.localReader("")
	e.mu.Lock()
	q := c.testLabels(session, ids, highlight, comment)
	e.mu.Unlock()
	r, err := c.annotateRecords(nil, q)
	if err != nil {
		return 0, err
	}
	return *r.Changed, nil
}

func (e *Engine) annotate(session, id, highlight, comment string) error {
	_, err := e.changeLabels(session, []string{id}, highlight, &comment)
	return err
}

// Some tests deliberately pause the disk worker or race incoming updates.
// Apply just the locked portion so the test controls when to drain the writes.
func (e *Engine) annotateInFlight(session, id, highlight, comment string) error {
	e.mu.Lock()
	defer e.mu.Unlock()
	c := e.localReader("")
	q := c.testLabels(session, []string{id}, highlight, &comment)
	if err := c.validateAnnotation(&q); err != nil {
		return err
	}
	_, err := c.annotateLocked(q)
	return err
}

func TestMarkSelectionIsAtomicAndKeepsNotes(t *testing.T) {
	e := newEngine()
	for _, id := range []string{"a", "b", "c"} {
		x := e.record(flow{}, "s")
		x.ID, x.Comment, x.Highlight = id, "note "+id, "blue"
		e.put(x)
	}
	other := e.record(flow{}, "other")
	other.ID = "d"
	e.put(other)
	before := e.rev
	for _, ids := range [][]string{nil, {"a", "a"}, {"a", "d"}, {"b", "missing"}, make([]string, rowLimit+1)} {
		if n, err := e.changeLabels("s", ids, "orange", nil); n != 0 || err == nil || e.rev != before {
			t.Fatal("unexpected partial mark")
		}
	}
	if n, err := e.changeLabels("s", []string{"a"}, "gray", nil); n != 0 || err == nil || e.rev != before {
		t.Fatal("invalid color accepted")
	}
	if n, err := e.changeLabels("s", []string{"a", "b"}, "green", nil); n != 2 || err != nil {
		t.Fatal(n, err)
	}
	for _, id := range []string{"a", "b"} {
		x, _ := e.lookup(id)
		if x.Highlight != "green" || x.Comment != "note "+id || x.changedAt != before+1 {
			t.Fatalf("bad metadata for %s", id)
		}
	}
	if n, err := e.changeLabels("s", []string{"a"}, "green", nil); n != 0 || err != nil || e.rev != before+1 {
		t.Fatal("mark should be idempotent")
	}
	if n, err := e.changeLabels("s", []string{"b"}, "", nil); n != 1 || err != nil {
		t.Fatal(n, err)
	}
	if e.rows["c"].Highlight != "blue" || e.rows["b"].Comment != "note b" || e.rows["b"].Highlight != "" {
		t.Fatal("unrelated color or note changed")
	}
}

func TestHistoryAnnotations(t *testing.T) {
	e := newEngine()
	x := e.record(flow{}, uid())
	x.Ticket, x.Note = "pending", "来自引擎"
	x.Method = "GET"
	x.Request = &Message{URL: "https://Example.test:443/items?a=1"}
	x.Response = &Message{Headers: http.Header{"Content-Type": {"text/html; charset=utf-8"}}}
	e.put(x)
	rev := e.rev
	if err := e.annotate(x.Session, x.ID, "blue", "  复测 🧪  "); err != nil {
		t.Fatal(err)
	}
	delta := e.snapshot(rev).(map[string]any)["Rows"].([]Summary)
	if len(delta) != 1 || delta[0].Comment != "复测 🧪" || delta[0].Ticket != x.Ticket ||
		delta[0].Origin != "https://example.test" || delta[0].ResponseType != "text/html" {
		t.Fatalf("snapshot: %+v", delta)
	}
	// A later socket callback must preserve user metadata. The delivered
	// type, if different, drives the filter seen by the client.
	x.Ticket = ""
	x.Delivered = &Message{Headers: http.Header{"Content-Type": {"Application/JSON"}}}
	e.put(x)
	root := persistWorkingSession(t, e, x.Session)
	reopened := newEngine()
	diskCall(t, reopened, command{Op: "recordOpen", Session: x.Session, Path: root})
	y, ok := reopened.lookup(x.ID)
	if !ok || y.Highlight != "blue" || y.Comment != "复测 🧪" || y.Note != x.Note || y.ResponseType != "application/json" {
		t.Fatalf("archive: %+v", y)
	}
	if e.annotate("other", x.ID, "", "") == nil || e.annotate(x.Session, "missing", "", "") == nil ||
		e.annotate(x.Session, x.ID, "unknown", "") == nil || e.annotate(x.Session, x.ID, "", strings.Repeat("一", 501)) == nil {
		t.Fatal("invalid annotation accepted")
	}
	if err := e.annotate(x.Session, x.ID, "", strings.Repeat("🧪", 500)); err != nil {
		t.Fatal(err)
	}
	if err := e.annotate(x.Session, x.ID, "", ""); err != nil {
		t.Fatal(err)
	}
	if y, _ = e.lookup(x.ID); y.Comment != "" || y.Highlight != "" || y.Note != x.Note {
		t.Fatalf("clear: %+v", y)
	}
}

func TestHistoryOrigin(t *testing.T) {
	for raw, want := range map[string]string{
		"http://ExAmple.test:80/a":        "http://example.test",
		"https://EXAMPLE.test:8443/b":     "https://example.test:8443",
		"https://u:p@[2001:db8::1]:443/a": "https://[2001:db8::1]",
		"https://[2001:db8::2]:8443/a":    "https://[2001:db8::2]:8443",
		"/items":                          "",
		"file:///items":                   "",
	} {
		x := Exchange{Request: &Message{URL: raw}}
		x.Method = "POST"
		x.describeHistory()
		if x.Origin != want {
			t.Errorf("origin(%q)=%q want %q", raw, x.Origin, want)
		}
	}
}

func TestSessionTextSearch(t *testing.T) {
	e := newEngine()
	const s = "history"
	x := e.record(flow{Host: "api.test"}, s)
	x.Method, x.Path, x.Comment = "POST", "/path?v=1", "这里有备注"
	x.Request = &Message{URL: "http://api.test/path?v=1", Body: []byte("request=orange"),
		Headers:  http.Header{"aUthORIZATION": {"secret-token"}, "Accept": {"plain", "text/html"}, "X-AUTH-token": {"secret-auth"}},
		Trailers: http.Header{"X-Api-Key": {"secret-api"}, "X-Count": {"72"}}}
	compressed, err := transform("gzip.encode", []byte(strings.Repeat("🍊", 100)+"PiNe42"+strings.Repeat("松", 120)))
	if err != nil {
		t.Fatal(err)
	}
	x.Response = &Message{Code: 201, Body: compressed, Headers: http.Header{"Content-Encoding": {"gzip"}, "Set-Cookie": {"secret-cookie"}}}
	x.Sent = &Message{Body: []byte("new-request"), Headers: http.Header{"Cookie": {"secret-original"}}}
	x.Delivered = &Message{Body: []byte("local result"), Trailers: http.Header{"Proxy-Authorization": {"secret-proxy"}}}
	x.MessageCount = 3
	x.Messages = []StreamMessage{{Topic: "room/topic", Body: []byte("chat greeting")}}
	e.put(x)
	y := x
	y.Session, y.ID = "unrelated", uid()
	e.put(y)
	for _, test := range []struct {
		scope, term      string
		regex, sensitive bool
		area             string
	}{
		{"headers", "secret-token", false, false, "请求头"},
		{"all", "secret-auth", false, false, "请求头"},
		{"request", "secret-api", false, false, "请求尾部字段"},
		{"headers", "secret-cookie", false, false, "响应头"},
		{"headers", "secret-original", false, false, "修改后请求头"},
		{"response", "secret-proxy", false, false, "交付响应尾部字段"},
		{"headers", "••••••", false, false, ""},
		{"headers", "x-count: 72", false, false, "请求尾部字段"},
		{"request", "Accept: text/html", false, false, "请求头"},
		{"request", "path?v=1", false, false, "请求地址"},
		{"requestBody", "orange", false, false, "请求正文"},
		{"requestBody", "new-request", false, false, "修改后请求正文"},
		{"response", "201", false, false, "响应状态"},
		{"responseBody", "pine[0-9]+", true, false, "响应正文"},
		{"responseBody", "pine", false, true, ""},
		{"responseBody", "local result", false, false, "交付响应正文"},
		{"responseBody", "orange", false, false, ""},
		{"messages", "greeting", false, false, "消息 #3"},
		{"messages", "room/topic", false, false, "消息 #3 · 主题"},
		{"comment", "备注", false, false, "备注"},
		{"comment", "path", false, false, ""},
	} {
		got, err := e.search(s, searchOptions{Term: test.term, Scope: test.scope, Regex: test.regex, CaseSensitive: test.sensitive})
		if err != nil || got.Count != 1 || got.Partial != 1 {
			t.Fatalf("%q: %+v %v", test.term, got, err)
		}
		if test.area == "" {
			if len(got.Matches) > 0 {
				t.Fatalf("%q: unexpected hit: %+v", test.term, got)
			}
			continue
		}
		if len(got.Matches) != 1 || got.Matches[0].ID != x.ID || got.Matches[0].Area != test.area {
			t.Fatalf("%q: %+v", test.term, got)
		}
		h := got.Matches[0]
		if test.scope == "messages" && h.MessageIndex != 3 ||
			test.term == "local result" && (h.Version != "Delivered" || h.Field != "body") ||
			test.term == "new-request" && h.Version != "Sent" ||
			test.scope == "headers" && h.Field != "headers" {
			t.Fatalf("wrong navigation target: %+v", h)
		}
		if test.regex {
			if !utf8.ValidString(h.Before+h.Match+h.After) || h.Match != "PiNe42" ||
				utf8.RuneCountInString(h.Before) != 33 || utf8.RuneCountInString(h.After) != 49 {
				t.Fatalf("excerpt: %+v", h)
			}
		}
	}
	if !bytes.Equal(x.Response.Body, compressed) {
		t.Fatal("search changed wire data")
	}
	for _, o := range []searchOptions{
		{Term: "x", Scope: "unknown"}, {Scope: "all"}, {Scope: "all", Term: strings.Repeat("a", 257)},
		{Term: "[", Scope: "all", Regex: true}, {Term: "a{999}", Scope: "all", Regex: true},
	} {
		if _, err := e.search(s, o); err == nil {
			t.Fatalf("accepted %+v", o)
		}
	}
}

func TestHistorySearchAtCapacity(t *testing.T) {
	e := newEngine()
	body := []byte(strings.Repeat("序", 8192) + "found" + strings.Repeat("后", 200))
	first := ""
	for i := 0; i <= rowLimit; i++ {
		x := e.record(flow{}, "full")
		if i == 0 {
			first = x.ID
		}
		x.Response = &Message{Body: body, Partial: i == rowLimit}
		e.put(x)
	}
	result, err := e.search("full", searchOptions{Scope: "responseBody", Term: "found", CaseSensitive: true})
	if err != nil || result.Count != rowLimit || result.Partial != 1 || len(result.Matches) != rowLimit {
		t.Fatalf("count=%d partial=%d matches=%d err=%v", result.Count, result.Partial, len(result.Matches), err)
	}
	for _, h := range result.Matches {
		if h.ID == first || h.Version != "Response" || h.Match != "found" ||
			utf8.RuneCountInString(h.Before) != 33 || utf8.RuneCountInString(h.After) != 49 {
			t.Fatalf("unexpected excerpt after eviction: %+v", h)
		}
	}
}

func TestHistorySearchIncludesReadableOfflineFragmentsOnly(t *testing.T) {
	e := newEngine()
	for _, body := range []string{"\x00needle", "needle\xff", "Cookie: needle"} {
		x := e.record(flow{}, "mixed")
		x.Request = &Message{Body: []byte(body)}
		if strings.HasPrefix(body, "Cookie") {
			x.Source = "离线明文"
		}
		e.put(x)
	}
	x := e.record(flow{}, "mixed")
	x.Response = &Message{Body: []byte("needle"), Headers: http.Header{"Content-Encoding": {"gzip"}}}
	x.Messages = []StreamMessage{{Body: []byte("needle"), Encoding: "compressed"}}
	e.put(x)
	result, err := e.search("mixed", searchOptions{Scope: "all", Term: "needle"})
	if err != nil || result.Count != 4 || len(result.Matches) != 1 || result.Matches[0].Before != "Cookie: " || result.Matches[0].Field != "body" {
		t.Fatal(result, err)
	}
}

func TestHistorySearchConcurrentUpdates(t *testing.T) {
	e := newEngine()
	x := e.record(flow{}, "live")
	x.Request = &Message{Body: []byte("first")}
	e.put(x)
	var wg sync.WaitGroup
	wg.Go(func() {
		for range 100 {
			if err := e.annotateInFlight("live", x.ID, "orange", "keep"); err != nil {
				t.Error(err)
			}
		}
	})
	wg.Go(func() {
		for range 100 {
			e.put(x)
		}
	})
	for range 100 {
		found, err := e.search("live", searchOptions{Scope: "all", Term: "first"})
		if err != nil || len(found.Matches) != 1 {
			t.Fatal(err, found)
		}
	}
	wg.Wait()
	if current, _ := e.lookup(x.ID); current.Comment != "keep" {
		t.Fatal("stale callback lost annotation")
	}
}

func TestPluginTagSearchSnapshot(t *testing.T) {
	e := newEngine()
	for _, id := range []string{"a", "b", "late", "other"} {
		x := e.record(flow{}, "s")
		x.ID = id
		if id == "other" {
			x.Session = "other"
		}
		if id == "b" {
			x.Comment = "Cache HIT"
		}
		e.put(x)
	}
	o := searchOptions{Scope: "tags", Term: "^cache (hit|miss)$", Regex: true, Tags: map[string][]string{
		"a": {"延迟", "Cache HIT", "Cache MISS"}, "b": {}, "other": {"Cache HIT"},
	}}
	got, err := e.search("s", o)
	if err != nil || got.Count != 2 || len(got.Matches) != 1 || got.Matches[0].Field != "tags" ||
		got.Matches[0].Match != "Cache HIT" || got.Matches[0].ID != "a" ||
		len(got.Unmatched) != 1 || got.Unmatched[0] != "b" {
		t.Fatalf("tag search: %+v %v", got, err)
	}
	o.Scope = "all"
	if got, err = e.search("s", o); err != nil || len(got.Matches) != 2 {
		t.Fatalf("combined: %+v %v", got, err)
	}
	o.CaseSensitive = true
	if got, err = e.search("s", o); err != nil || len(got.Matches) != 0 {
		t.Fatalf("case: %+v %v", got, err)
	}
	if got, err = e.search("s", searchOptions{Term: "延迟", Scope: "all"}); err != nil || len(got.Matches) != 0 || got.Count != 3 {
		t.Fatalf("tags leaked beyond query: %+v %v", got, err)
	}
}

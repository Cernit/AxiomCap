package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func waitReplayReceipt(t *testing.T, e *Engine, token string) mutationResult {
	t.Helper()
	deadline := time.Now().Add(4 * time.Second)
	for {
		r, err := e.localOperation(token)
		if err != nil || time.Now().After(deadline) {
			t.Fatal("waiting for replay receipt", r, err)
		}
		if r.State != "executing" {
			return r
		}
		time.Sleep(time.Millisecond)
	}
}

func TestRepeaterComposeThenEdit(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	defer e.switchMode(Config{Mode: "off"})
	var calls atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n := calls.Add(1)
		body, _ := io.ReadAll(r.Body)
		if r.Method != "POST" || string(body) != "库存" || r.ContentLength != 6 ||
			!slices.Equal(r.Header.Values("X-Demo"), []string{"a", "b"}) || r.Host == "example.test" {
			t.Errorf("unexpected request %s, body %q, headers %v", r.Method, body, r.Header)
		}
		if n == 1 {
			if r.URL.RequestURI() != "/first?q=1&q=2" {
				t.Error(r.URL.RequestURI())
			}
			w.Header().Set("Location", "/no-redirect")
			w.WriteHeader(http.StatusFound)
		} else if r.URL.Path != "/second" {
			t.Error(r.URL.Path)
		}
		io.WriteString(w, "ok")
	}))
	defer server.Close()
	fields, _ := json.Marshal(editorFields{
		Method: "POST", URL: server.URL + "/first?q=1&q=2", Body: "库存",
		Headers: "X-Demo: a\nHost: example.test\nContent-Length: 888\nX-Demo: b",
	})
	cmd := command{Action: "compose", Read: fields}
	edit, err := e.buildEdit(cmd)
	if err != nil {
		t.Fatal(err)
	}
	cmd.Edit = edit
	plan, err := e.previewReplay(cmd)
	if err != nil || plan.Session == "" || plan.Session == e.session || plan.Bytes != 6 ||
		calls.Load() != 0 || len(e.rows) != 0 {
		t.Fatal(plan, err)
	}
	cmd.Token = uid()
	if _, err = e.replayLocal(cmd); err != errConfirmation {
		t.Fatal("no review", err)
	}
	cmd.Token = plan.Operation
	bad := cmd
	bad.Session = e.session
	if _, err := e.replayLocal(bad); err != errReadRevision {
		t.Fatal("changed session", err)
	}
	bad = cmd
	bad.Edit = &Message{Method: "GET", URL: server.URL + "/other"}
	if _, err := e.replayLocal(bad); err != errReadRevision || calls.Load() != 0 {
		t.Fatal("changed contents", err)
	}
	rootID, err := e.replayLocal(cmd)
	if err != nil {
		t.Fatal(err)
	}
	r := waitReplayReceipt(t, e, cmd.Token)
	root, ok := e.lookup(rootID)
	if !ok || r.Record != rootID || r.SourceRecord != "" || r.Session != plan.Session || r.State != "succeeded" ||
		root.Session != plan.Session || root.Parent != "" || root.Source != "重发器" || !root.replayable() ||
		root.Code != 302 || string(root.Response.Body) != "ok" || calls.Load() != 1 {
		t.Fatal(r, root, calls.Load())
	}
	if id, err := e.replayLocal(cmd); err != nil || id != rootID || calls.Load() != 1 {
		t.Fatal("duplicate commit", err, id)
	}
	next := *root.Request
	next.URL = server.URL + "/second"
	cmd = command{Action: "repeater", Session: root.Session, ID: rootID, Rev: root.changedAt, Edit: &next}
	plan, err = e.previewReplay(cmd)
	if err != nil || plan.Session != root.Session {
		t.Fatal(err, plan)
	}
	cmd.Token = plan.Operation
	childID, err := e.replayLocal(cmd)
	if err != nil {
		t.Fatal(err)
	}
	r = waitReplayReceipt(t, e, cmd.Token)
	child, ok := e.lookup(childID)
	if !ok || child.Parent != rootID || child.Session != root.Session || child.Code != 200 ||
		r.SourceRecord != rootID || r.State != "succeeded" || calls.Load() != 2 {
		t.Fatal(r, child, calls.Load())
	}
}

func TestRepeaterRejectsUnsafeOrAmbiguousNewRequests(t *testing.T) {
	e := newEngine()
	const url = "http://127.0.0.1:8080/"
	m := &Message{Method: "GET", URL: url}
	for _, cmd := range []command{
		{Edit: m},
		{Action: "compose", Edit: m, ID: uid()},
		{Action: "compose", Edit: m, Session: uid()},
		{Action: "compose", Edit: m, Rev: 1},
		{Action: "compose"},
		{Action: "repeater", Edit: m},
		{Action: "compose", Edit: &Message{Method: "GET", URL: "https://example.test/"}},
		{Action: "compose", Edit: &Message{Method: "GET", URL: "https://127.0.0.1.example.test/"}},
		{Action: "compose", Edit: &Message{Method: "GET", URL: "https://127.0.0.1:65536/"}},
		{Action: "compose", Edit: &Message{Method: "GET", URL: url, Headers: http.Header{"Cookie": {"test"}}}},
		{Action: "compose", Edit: &Message{Method: "GET", URL: url, Headers: http.Header{"authorization": {"test"}}}},
		{Action: "compose", Edit: &Message{Method: "CONNECT", URL: url}},
		{Action: "compose", Edit: &Message{Method: "GET", URL: url, Body: []byte{0, 255}}},
		{Action: "compose", Edit: &Message{Method: "GET", URL: url, Trailers: http.Header{"X-End": {"x"}}}},
		{Action: "compose", Edit: &Message{Method: "GET", URL: url, Headers: http.Header{"upgrade": {"websocket"}}}},
		{Action: "compose", Edit: &Message{Method: "GET", URL: url, Partial: true}},
		{Action: "compose", Edit: &Message{Method: "POST", URL: url, Body: []byte(strings.Repeat("x", bodyLimit+1))}},
	} {
		if _, err := e.previewReplay(cmd); err == nil {
			t.Fatal("accepted invalid request", cmd.Action, cmd.ID)
		}
	}
	if len(e.localWrites) != 0 || len(e.rows) != 0 {
		t.Fatal("invalid requests created state")
	}
}

func TestRepeaterPickerMatchesDetailAndEditor(t *testing.T) {
	e := newEngine()
	var rev int64
	for _, tc := range []struct {
		url      string
		readOnly bool
		headers  http.Header
		want     bool
	}{
		{"http://127.0.0.1:8080/items", false, nil, true},
		{"http://127.0.0.1:8080/items", true, nil, false},
		{"http://127.0.0.1:8080/items", false, http.Header{"Cookie": {"example"}}, false},
		{"https://example.test/items", false, nil, false},
		{"https://" + repeaterDemo + "/items", false, nil, true},
	} {
		x := e.record(flow{}, uid())
		x.CanReplay, x.State, x.ReadOnly = true, "已完成", tc.readOnly
		x.Request = &Message{Method: "GET", URL: tc.url, Headers: tc.headers}
		e.put(x)
		x, _ = e.lookup(x.ID)
		delta := e.snapshotFor(rev, true).(map[string]any)
		rev = delta["Rev"].(int64)
		rows := delta["Rows"].([]androidSummary)
		if len(rows) != 1 || rows[0].ID != x.ID || rows[0].RepeaterEditable != tc.want {
			t.Fatal("unexpected picker eligibility", rows)
		}
		var detail struct {
			RepeaterEditable    bool
			RepeaterUnavailable string
		}
		data, err := json.Marshal(x.localDetail("view"))
		if err != nil || json.Unmarshal(data, &detail) != nil || detail.RepeaterEditable != tc.want {
			t.Fatal("detail does not agree with picker", detail, err)
		}
		if (detail.RepeaterUnavailable == "") != tc.want || strings.Contains(detail.RepeaterUnavailable, "example") || strings.Contains(detail.RepeaterUnavailable, tc.url) {
			t.Fatal("eligibility explanation missing or exposed request data", detail)
		}
		read, _ := json.Marshal(editorFields{Method: "GET", URL: tc.url})
		cmd := command{Action: "repeater", ID: x.ID, Session: x.Session, Rev: x.changedAt, Read: read, Edit: x.Request}
		if _, err := e.buildEdit(cmd); (err == nil) != tc.want {
			t.Fatal("editor", err)
		}
		if _, err := e.previewReplay(cmd); (err == nil) != tc.want {
			t.Fatal("preview", err)
		}
	}
}

func TestRepeaterHistoryReadOnlyReasons(t *testing.T) {
	for _, tc := range []struct {
		reason string
		change func(*Exchange)
	}{
		{"closed_history", func(x *Exchange) { x.changedAt = 0 }},
		{"closed_history", func(x *Exchange) { x.changedAt = -1 }},
		{"imported_session", func(x *Exchange) { x.Source, x.ReadOnly = harSource, true }},
		{"imported_session", func(x *Exchange) { x.Source, x.ReadOnly = jsonSource, true }},
		{"read_only_source", func(x *Exchange) { x.ReadOnly = true }},
		{"unsupported_scope", func(x *Exchange) { x.CanReplay = false }},
		{"no_request", func(x *Exchange) { x.Request = nil }},
		{"in_progress", func(x *Exchange) { x.State = "发送中" }},
		{"incomplete_request", func(x *Exchange) { x.Request.Partial = true }},
		{"incomplete_request", func(x *Exchange) { x.Request.Size = 1 }},
		{"incomplete_request", func(x *Exchange) { x.Request.Body = make([]byte, bodyLimit+1) }},
		{"protocol_upgrade", func(x *Exchange) { x.Code = 101 }},
		{"non_loopback", func(x *Exchange) { x.Request.URL = "https://shop.example.test/items" }},
		{"non_loopback", func(x *Exchange) { x.Request.URL = "http://localhost/items" }},
		{"", func(x *Exchange) { x.Request.URL = "http://[::1]/items" }},
	} {
		x := Exchange{Summary: Summary{State: "已完成", CanReplay: true}, changedAt: 1,
			Request: &Message{Method: "GET", URL: "http://127.0.0.1/items"}}
		tc.change(&x)
		if got := x.repeaterUnavailable(); got != tc.reason || x.repeaterEditable() != (got == "") {
			t.Errorf("got %q, want %q", got, tc.reason)
		}
	}
}

func TestRepeaterOfflineExampleAndOriginBinding(t *testing.T) {
	e := newEngine()
	var second string
	cmd := command{Action: "compose", Edit: &Message{Method: "GET", URL: "https://" + repeaterDemo + "/items?page=1"}}
	for i, want := range []struct {
		path string
		code int
		body string
	}{{"/items?page=1", 200, "oak"}, {"/items?page=2", 200, "pine"}, {"/items?page=3", 400, "error"},
		{"/echo?q=Hello", 200, "Hello"}, {"/other", 404, "paths"}} {
		cmd.Edit = &Message{Method: "GET", URL: "https://" + repeaterDemo + want.path}
		plan, err := e.previewReplay(cmd)
		if err != nil {
			t.Fatal(err)
		}
		cmd.Token = plan.Operation
		id, err := e.replayLocal(cmd)
		if err != nil || waitReplayReceipt(t, e, cmd.Token).State != "succeeded" {
			t.Fatal(err)
		}
		x, ok := e.lookup(id)
		if !ok || x.Response == nil || x.IP != "" || x.Connection != "" ||
			x.Code != want.code || !strings.Contains(string(x.Response.Body), want.body) {
			t.Fatal(i, x)
		}
		if i == 0 {
			cmd = command{Action: "repeater", Session: x.Session, ID: x.ID, Rev: x.changedAt}
		} else if i == 1 {
			second = id
		}
	}
	// The desktop view uses the ordinary read-only APIs. Its related-record
	// lookup, both panes and the comparison must agree on the same version.
	c := e.localReader("")
	base := recordRef{e.reads.instance, cmd.Session, cmd.ID}
	d, err := c.getRecord(t.Context(), recordLookup{Source: workingSet, Ref: base})
	if err != nil || d.Version == "" || !d.HasRequest || !d.HasResponse {
		t.Fatal(d, err)
	}
	q := analysisQuery{recordsQuery: recordsQuery{SessionID: cmd.Session, Source: workingSet}, Ref: &base, Version: d.Version}
	q.Limit = 20
	related := mustAnalyze(t, c, q).Report.Relations.Replays
	if related.Count != 4 || !slices.Contains(related.IDs, second) {
		t.Fatal(related)
	}
	other := recordRef{e.reads.instance, cmd.Session, second}
	opt := messageQueryOptions{Source: workingSet, Version: d.Version, Direction: "request", Part: "query"}
	opt.Limit = 40
	request := mustInspect(t, c, inspectQuery{messageQueryOptions: opt, Ref: other})
	if len(request.Fields) != 2 || request.Fields[1].Value != "2" {
		t.Fatal(request)
	}
	opt.Direction, opt.Part = "response", "body"
	result := mustInspect(t, c, inspectQuery{messageQueryOptions: opt, Ref: other})
	diff := mustCompare(t, c, compareQuery{messageQueryOptions: opt, Left: base, Right: other, OnlyChanged: true})
	if result.Kind != "json" || diff.Changed != 3 {
		t.Fatal(result, diff)
	}
	cmd.Edit = &Message{Method: "GET", URL: "http://127.0.0.1:9000/"}
	if _, err := e.previewReplay(cmd); err == nil {
		t.Fatal("allowed changing the origin")
	}
	cmd.Action = ""
	if _, err := e.previewReplay(cmd); err == nil {
		t.Fatal("a standalone development session lost its origin binding")
	}
	if repeaterScope(nil, &Message{URL: "http://[::1]:9000/"}) != nil ||
		repeaterScope(&Message{URL: "http://127.0.0.1:8000/"}, cmd.Edit) == nil ||
		repeaterScope(&Message{URL: "https://example.test/"}, cmd.Edit) == nil {
		t.Fatal("unexpected origin binding")
	}
}

func TestRepeaterCancelOnlySubmittedOperation(t *testing.T) {
	e := newEngine()
	arrived := make(chan bool, 2)
	var calls atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls.Add(1)
		arrived <- true
		select {
		case <-r.Context().Done():
		case <-time.After(4 * time.Second):
			t.Error("request was not canceled")
		}
	}))
	defer server.Close()
	cmd := command{Action: "compose", Edit: &Message{Method: "GET", URL: server.URL}}
	plan, err := e.previewReplay(cmd)
	if err != nil || e.cancelLocalReplay(plan.Operation) != errReadMissing {
		t.Fatal(plan, err)
	}
	cmd.Token = plan.Operation
	id, err := e.replayLocal(cmd)
	if err != nil {
		t.Fatal(err)
	}
	select {
	case <-arrived:
	case <-time.After(3 * time.Second):
		t.Fatal("request did not arrive")
	}
	if e.cancelLocalReplay(uid()) != errReadMissing || e.cancelLocalReplay(cmd.Token) != nil {
		t.Fatal("cancel failed")
	}
	result := waitReplayReceipt(t, e, cmd.Token)
	x, ok := e.lookup(id)
	if !ok || result.State != "outcome_unknown" || x.Note != "已停止等待响应" || x.State != "重放失败" ||
		e.cancelLocalReplay(cmd.Token) != errReadMissing {
		t.Fatal(result, x)
	}
	if _, err := e.replayLocal(cmd); err != errUnknown || calls.Load() != 1 {
		t.Fatal("cancellation was retried", err, calls.Load())
	}
}

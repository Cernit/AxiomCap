package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func TestPhoneEditorUsesCapturedBytesTrailersAndStage(t *testing.T) {
	e := newEngine()
	x := e.record(flow{}, uid())
	x.CanReplay, x.State = true, "已完成"
	x.Request = &Message{Method: "POST", URL: "https://example.test/", Body: []byte{0, 255},
		Trailers: http.Header{"X-Original": {"kept"}}}
	e.put(x)
	x, _ = e.lookup(x.ID)
	cmd := command{Op: "editorBuild", Session: x.Session, ID: x.ID, Rev: x.changedAt, Action: "replay"}
	build := func(fields editorFields) (*Message, error) {
		cmd.Read, _ = json.Marshal(fields)
		return e.buildEdit(cmd)
	}
	fields := editorFields{Method: "PUT", URL: x.Request.URL + "copy", Headers: "x-test: 1\r\nX-Test: 2:3\r\nHost: other\nconnection: close\nContent-Length: 500\nTransfer-Encoding: chunked"}
	m, err := build(fields)
	if err != nil || m.Method != "PUT" || m.URL != fields.URL || m.Size != 2 ||
		!bytes.Equal(m.Body, x.Request.Body) || len(m.Headers) != 1 || !slices.Equal(m.Headers.Values("X-Test"), []string{"1", "2:3"}) ||
		m.Trailers.Get("X-Original") != "kept" || x.Request.Size != 0 {
		t.Fatal(m, err)
	}
	fields.Body = "replace binary"
	if _, err := build(fields); err != errReadInvalid {
		t.Fatal(err)
	}
	fields.Body = ""
	cmd.Action = "response"
	if _, err := build(fields); err == nil {
		t.Fatal("no response breakpoint")
	}
	cmd.Action = "replay"
	x.Request = &Message{Method: "GET", URL: fields.URL}
	e.put(x)
	if _, err := build(fields); err != errReadRevision {
		t.Fatal("accepted stale editor", err)
	}
	x, _ = e.lookup(x.ID)
	cmd.Rev = x.changedAt
	fields.Body = "库存"
	if m, err := build(fields); err != nil || string(m.Body) != fields.Body || m.Size != 6 {
		t.Fatal(m, err)
	}
	for _, edit := range []editorFields{
		{Method: "CONNECT", URL: fields.URL}, {Method: "GET", URL: "file:///tmp/fixture"},
		{Method: "GET", URL: fields.URL, Headers: "broken"},
		{Method: "GET", URL: fields.URL, Headers: "Bad Name: value"},
		{Method: "POST", URL: fields.URL, Body: strings.Repeat("字", bodyLimit/3+1)},
	} {
		if _, err := build(edit); err == nil {
			t.Fatal("accepted invalid editor input")
		}
	}
	cmd.Read = json.RawMessage(`{"Original":{},"Method":"GET","URL":"http://other.test/"}`)
	if _, err := e.buildEdit(cmd); err != errReadInvalid {
		t.Fatal(err)
	}
}

func TestPhoneResolveRechecksTicketAndDeduplicatesAgainstPeer(t *testing.T) {
	d := startRemoteTest(t)
	e := d.e
	ctx := e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	defer e.switchMode(Config{Mode: "off"})
	peer := d.pair("web")
	d.allowWrites(peer, []string{e.session}, "pending_resolve")
	x := e.record(flow{}, e.session)
	x.Request = &Message{Method: "GET", URL: "http://local.test/request"}
	x.Response = &Message{Code: 200, Body: []byte("before"), Trailers: http.Header{"X-True": {"yes"}}}
	answered := make(chan decision, 1)
	go func() { answered <- e.pause(ctx, &x, "response", nil) }()
	row := pending(t, e)
	cmd := phoneDecision(row, "response", pass, nil)
	if err := e.annotate(row.Session, row.ID, "red", "new note"); err != nil {
		t.Fatal(err)
	}
	if err := e.resolveLocal(cmd); err != errReadRevision {
		t.Fatal("accepted stale revision", err)
	}
	row = pending(t, e)
	bad := phoneDecision(row, "request", pass, nil)
	if err := e.resolveLocal(bad); err != errReadRevision {
		t.Fatal("accepted wrong stage", err)
	}
	bad = phoneDecision(row, "response", pass, nil)
	bad.Token = uid()
	if err := e.resolveLocal(bad); err != errConfirmation {
		t.Fatal("accepted wrong ticket", err)
	}
	target, _ := d.trafficTarget(peer, row)
	d.post(peer, "pending_resolve", resolveRequest{target, "response", "abort"}, 200, nil)
	fields, _ := json.Marshal(editorFields{Code: "201", Body: "after", Headers: "X-Reply: phone"})
	m, err := e.buildEdit(command{Session: row.Session, ID: row.ID, Token: row.Ticket, Rev: row.changedAt, Action: "response", Read: fields})
	if err != nil {
		t.Fatal(err)
	}
	m.Trailers = http.Header{"X-Fake": {"no"}}
	cmd = phoneDecision(row, "response", edit, m)
	var wg sync.WaitGroup
	for range 8 {
		wg.Go(func() {
			if err := e.resolveLocal(cmd); err != nil {
				t.Error(err)
			}
		})
	}
	wg.Wait()
	got := <-answered
	if got.Action != edit || got.Edit.Code != 201 || string(got.Edit.Body) != "after" ||
		got.Edit.Trailers.Get("X-True") != "yes" || got.Edit.Trailers.Get("X-Fake") != "" {
		t.Fatal(got)
	}
	if r := d.decide(peer, true); r.State != "failed" || r.Error != "revision_conflict" {
		t.Fatal(r)
	}
	var q localDecision
	json.Unmarshal(cmd.Read, &q)
	if r, err := e.localOperation(q.ID); err != nil || r.State != "succeeded" || r.Record != row.ID {
		t.Fatal(r, err)
	}
	cmd.Action, cmd.Edit = abort, nil
	if err := e.resolveLocal(cmd); err != errReadRevision {
		t.Fatal(err)
	}
	if len(e.mutationLog) != 2 {
		t.Fatal("duplicate approval was audited twice", e.mutationLog)
	}
}

func TestPhoneReplayRequiresSameEditAndVictimsAndQueriesUnknownOutcome(t *testing.T) {
	e := newEngine()
	var sent atomic.Int32
	entered, release := make(chan struct{}, 8), make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sent.Add(1)
		if r.URL.Path != "/reviewed" {
			t.Error(r.URL.Path)
		}
		entered <- struct{}{}
		<-release
		panic(http.ErrAbortHandler)
	}))
	defer srv.Close()
	var once sync.Once
	finish := func() { once.Do(func() { close(release) }) }
	defer finish()
	other := uid()
	for range rowLimit - 1 {
		e.put(e.record(flow{}, other))
	}
	x := e.record(flow{Protocol: "HTTP/1.1"}, uid())
	x.State, x.CanReplay = "已完成", true
	x.Request = &Message{Method: "POST", URL: srv.URL + "/original"}
	e.put(x)
	x, _ = e.lookup(x.ID)
	cmd := command{ID: x.ID, Session: x.Session, Rev: x.changedAt, Edit: &Message{Method: "POST", URL: srv.URL + "/reviewed", Body: []byte("secret")}}
	plan, err := e.previewReplay(cmd)
	if err != nil || plan.Evictions != 1 || !slices.Equal(plan.EvictedSessions, []string{other}) || plan.URL != cmd.Edit.URL || plan.Bytes != 6 {
		t.Fatal(plan, err)
	}
	cmd.Token = plan.Operation
	altered := cmd
	altered.Edit = &Message{Method: "POST", URL: plan.URL, Body: []byte("edited")}
	if _, err := e.replayLocal(altered); err != errReadRevision {
		t.Fatal(err)
	}
	if err := e.annotate(other, e.order[0], "red", "changed"); err != nil {
		t.Fatal(err)
	}
	if _, err := e.replayLocal(cmd); err != errReadRevision || sent.Load() != 0 || e.dropped != 0 {
		t.Fatal("victims changed", err)
	}
	plan, err = e.previewReplay(cmd)
	if err != nil {
		t.Fatal(err)
	}
	cmd.Token = plan.Operation
	var wg sync.WaitGroup
	ids := make([]string, 8)
	for i := range ids {
		wg.Go(func() {
			id, err := e.replayLocal(cmd)
			if err != nil {
				t.Error(err)
			}
			ids[i] = id
		})
	}
	wg.Wait()
	select {
	case <-entered:
	case <-time.After(3 * time.Second):
		t.Fatal("loopback request did not arrive")
	}
	r, err := e.localOperation(plan.Operation)
	if err != nil || r.State != "executing" || r.Record == "" || r.SourceRecord != x.ID ||
		len(slices.Compact(ids)) != 1 || ids[0] != r.Record || sent.Load() != 1 {
		t.Fatal(ids, r, err)
	}
	finish()
	deadline := time.Now().Add(3 * time.Second)
	for r.State == "executing" && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
		r, err = e.localOperation(cmd.Token)
	}
	if err != nil || r.State != "outcome_unknown" || r.Error != "outcome_unknown" || r.Record != ids[0] {
		t.Fatal(r, err)
	}
	if _, err := e.replayLocal(cmd); err != errUnknown || sent.Load() != 1 || e.dropped != 1 {
		t.Fatal("resubmitted an unknown replay", err)
	}
	log, _ := json.Marshal([]any{r, e.mutationLog})
	for _, secret := range []string{srv.URL, "secret", "reviewed"} {
		if bytes.Contains(log, []byte(secret)) {
			t.Fatal("private content in receipt")
		}
	}
}

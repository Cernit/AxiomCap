package main

import (
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

func phoneDecision(x Exchange, stage, action string, edited *Message) command {
	raw, _ := json.Marshal(localDecision{ID: uid(), Stage: stage})
	return command{Session: x.Session, ID: x.ID, Rev: x.changedAt, Token: x.Ticket, Read: raw, Action: action, Edit: edited}
}

func (d *remoteTest) trafficTarget(p testPeer, x Exchange) (trafficTarget, recordDetail) {
	d.t.Helper()
	q := recordLookup{Ref: recordRef{d.e.reads.instance, x.Session, x.ID}, Source: workingSet}
	var detail recordDetail
	d.post(p, "records_get", q, 200, &detail)
	return trafficTarget{uid(), q.Ref, q.Source, detail.Revision}, detail
}

func TestTwoPhoneReviewedDecisionsOnlyOneCanResolve(t *testing.T) {
	d := startRemoteTest(t)
	ctx := d.e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	defer d.e.switchMode(Config{Mode: "off"})
	web, ai := d.pair("web"), d.pair("mcp")
	for _, p := range []testPeer{web, ai} {
		d.allowWrites(p, []string{d.e.session}, "pending_resolve")
	}
	x := d.e.record(flow{}, d.e.session)
	x.Request = &Message{Method: "GET", URL: "http://local.test/fixture"}
	answer := make(chan decision, 1)
	go func() { answer <- d.e.pause(ctx, &x, "request", nil) }()
	wait := pending(t, d.e)
	target, detail := d.trafficTarget(web, wait)
	if detail.Pending == nil || detail.Pending.Stage != "request" || detail.Pending.Deadline != wait.Deadline {
		t.Fatal(detail)
	}
	other, _ := d.trafficTarget(ai, wait)
	request := resolveRequest{target, "request", "pass"}
	d.post(web, "pending_resolve", resolveRequest{target, "response", "pass"}, 409, nil)
	request.ID = uid()
	d.post(web, "pending_resolve", resolveRequest{request.trafficTarget, "request", "edit"}, 400, nil)
	d.post(web, "pending_resolve", request, 200, nil)
	d.post(ai, "pending_resolve", resolveRequest{other, "request", "abort"}, 200, nil)
	opts := []command{{ID: web.id, Token: d.review(web).Confirmation, Confirmed: true}, {ID: ai.id, Token: d.review(ai).Confirmation, Confirmed: true}}
	var wg sync.WaitGroup
	var results [2]mutationResult
	for i, q := range opts {
		wg.Go(func() {
			r, err := d.e.decideMutation(q)
			if err != nil {
				t.Error(err)
			}
			results[i] = r
		})
	}
	wg.Wait()
	got := <-answer
	if (results[0].State == "succeeded") == (results[1].State == "succeeded") || (results[0].State == "succeeded") != (got.Action == pass) {
		t.Fatal(got, results)
	}
	if err := d.e.resolveLocal(phoneDecision(wait, "request", pass, nil)); err == nil {
		t.Fatal("ticket reused")
	}
	var retry mutationResult
	d.post(web, "pending_resolve", request, 200, &retry)
	if retry.State != results[0].State {
		t.Fatal(retry)
	}
}

func TestPendingDeadlineObserverAndLocalEditing(t *testing.T) {
	d := startRemoteTest(t)
	ctx := d.e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	defer d.e.switchMode(Config{Mode: "off"})
	web := d.pair("web")
	d.allowWrites(web, []string{d.e.session}, "pending_resolve")
	x := d.e.record(flow{}, d.e.session)
	x.Request = &Message{Method: "GET", URL: "http://local.test/fixture"}
	x.Response = &Message{Code: 200, Body: []byte{0, 1}}
	d.e.timeout = time.Second
	answer := make(chan decision, 1)
	go func() { answer <- d.e.pause(ctx, &x, "response", nil) }()
	wait := pending(t, d.e)
	cmd := phoneDecision(wait, "response", edit, &Message{Code: 204})
	if err := d.e.resolveLocal(cmd); err != errReadInvalid {
		t.Fatal("binary body edited", err)
	}
	q, _ := d.trafficTarget(web, wait)
	d.e.mu.Lock()
	d.e.cfg.Backend = "ecapture"
	d.e.mu.Unlock()
	d.post(web, "pending_resolve", resolveRequest{q, "response", "pass"}, 400, nil)
	d.e.mu.Lock()
	d.e.cfg.Backend = "vpn"
	d.e.mu.Unlock()
	q.ID = uid()
	d.post(web, "pending_resolve", resolveRequest{q, "response", "pass"}, 200, nil)
	review := d.review(web)
	if review.Expires != wait.Deadline {
		t.Fatal(review)
	}
	if got := <-answer; got.Action == pass {
		t.Fatal("approval extended or consumed a deadline")
	}
	if _, err := d.e.decideMutation(command{ID: web.id, Token: review.Confirmation, Confirmed: true}); err != errConfirmation {
		t.Fatal(err)
	}
}

func TestReplayExactReferenceAndUnknownOutcome(t *testing.T) {
	d := startRemoteTest(t)
	var sent atomic.Int32
	received := make(chan string, 3)
	release := make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sent.Add(1)
		received <- r.URL.RequestURI()
		if r.URL.Path == "/broken" {
			panic(http.ErrAbortHandler)
		}
		<-release
		w.WriteHeader(204)
	}))
	defer srv.Close()
	var once sync.Once
	unblock := func() { once.Do(func() { close(release) }) }
	defer unblock()
	session := uid()
	x := d.e.record(flow{Protocol: "HTTP/1.1"}, session)
	x.Request = &Message{Method: "GET", URL: srv.URL + "/original"}
	x.Sent = &Message{Method: "GET", URL: srv.URL + "/actual?fixture=1"}
	x.CanReplay, x.State = true, "已完成"
	d.e.put(x)
	web, ai := d.pair("web"), d.pair("mcp")
	d.host(command{Op: "remoteApprove", ID: web.id, IDs: []string{session}, Mutations: []string{"records_replay", "session_delete"}, DetailFields: []string{"url", "headers", "bodies"}})
	d.allowWrites(ai, []string{session}, "records_annotate")
	ref, detail := d.trafficTarget(web, x)
	if len(detail.ReplayVariants) != 2 {
		t.Fatal(detail)
	}
	q := replayRequest{ref, "sent"}
	d.post(ai, "records_replay", q, 403, nil)
	d.post(web, "records_replay", `{"original":{},"edit":{}}`, 400, nil)
	d.post(web, "records_replay", q, 200, nil)
	if sent.Load() != 0 {
		t.Fatal("sent during preview")
	}
	if err := d.e.annotate(session, x.ID, "red", ""); err != nil {
		t.Fatal(err)
	}
	if r := d.decide(web, true); r.Error != "revision_conflict" {
		t.Fatal(r)
	}
	q.trafficTarget, _ = d.trafficTarget(web, x)
	d.post(web, "records_replay", q, 200, nil)
	r := d.decide(web, true)
	if r.Record == "" || r.Record == x.ID || r.State != "executing" {
		t.Fatal(r)
	}
	select {
	case path := <-received:
		if path != "/actual?fixture=1" {
			t.Fatal(path)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("no loopback request")
	}
	if _, err := d.e.deleteSession(d.root, session, "", false, nil); err != errReadBusy {
		t.Fatal("deletion during send", err)
	}
	d.post(web, "records_replay", q, 200, nil)
	unblock()
	await := func(id, state string) mutationResult {
		t.Helper()
		for range 100 {
			var r mutationResult
			d.post(web, "operations_get", map[string]string{"operationId": id}, 200, &r)
			if r.State == state {
				return r
			}
			time.Sleep(time.Millisecond)
		}
		t.Fatal("missing " + state)
		return mutationResult{}
	}
	if done := await(q.ID, "succeeded"); done.Record != r.Record {
		t.Fatal(done)
	}
	d.post(web, "records_replay", q, 200, nil)
	if sent.Load() != 1 {
		t.Fatal("duplicated replay")
	}
	child, ok := d.e.lookup(r.Record)
	if !ok || child.Parent != x.ID || child.Code != 204 {
		t.Fatal(child.ID, child.Code)
	}
	y := d.e.record(flow{Protocol: "HTTP/1.1"}, session)
	y.Request = &Message{Method: "GET", URL: srv.URL + "/broken"}
	y.CanReplay, y.State = true, "已完成"
	d.e.put(y)
	q.trafficTarget, _ = d.trafficTarget(web, y)
	q.Variant = "request"
	d.post(web, "records_replay", q, 200, nil)
	d.decide(web, true)
	if done := await(q.ID, "outcome_unknown"); done.Record == "" || done.Error != "outcome_unknown" {
		t.Fatal(done)
	}
	if !strings.Contains(d.post(web, "records_replay", q, 200, nil), "outcome_unknown") || sent.Load() != 2 {
		t.Fatal("retried unknown request")
	}
}

func TestReplayRejectsRemovedOrFabricatedSourceAndDeduplicatesJNI(t *testing.T) {
	e := newEngine()
	var sent atomic.Int32
	s := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { sent.Add(1); w.WriteHeader(200) }))
	defer s.Close()
	x := e.record(flow{Protocol: "HTTP/1.1"}, uid())
	x.CanReplay, x.State = true, "已完成"
	x.Request = &Message{Method: "GET", URL: s.URL}
	e.put(x)
	x, _ = e.lookup(x.ID)
	cmd := command{Session: x.Session, ID: x.ID, Rev: x.changedAt, Token: uid(), Edit: x.Request}
	bad := cmd
	bad.Session = uid()
	if _, err := e.previewReplay(bad); err != errReadMissing {
		t.Fatal(err)
	}
	if _, err := e.replayLocal(cmd); err != errConfirmation {
		t.Fatal("missing replay confirmation", err)
	}
	plan, err := e.previewReplay(cmd)
	if err != nil {
		t.Fatal(err)
	}
	cmd.Token = plan.Operation
	id, err := e.replayLocal(cmd)
	if err != nil {
		t.Fatal(err)
	}
	waitFor(t, e, func(row Exchange) bool { return row.ID == id && row.Code == 200 })
	if again, err := e.replayLocal(cmd); err != nil || again != id {
		t.Fatal(again, err)
	}
	cmd.Edit = &Message{URL: s.URL + "/changed", Method: "GET"}
	if _, err := e.replayLocal(cmd); err != errReadRevision {
		t.Fatal(err)
	}
	e.mu.Lock()
	_ = e.removeRowsLocked(x.Session)
	e.mu.Unlock()
	cmd.Token = uid()
	if _, err := e.previewReplay(cmd); err != errReadMissing || sent.Load() != 1 {
		t.Fatal("resurrected original", err)
	}
}

func TestMutationOperationIDsShareCaptureNamespace(t *testing.T) {
	d := startRemoteTest(t)
	id := importShop(t, d.e, d.root)
	p := d.pair("web")
	d.host(command{Op: "remoteApprove", ID: p.id, IDs: []string{id}, Mutations: []string{"records_annotate"}, Action: "capture_status", Controls: []string{"capture_pause"}})
	q := d.targets(p, id)
	q.Highlight = new("red")
	d.post(p, "records_annotate", q, 200, nil)
	d.post(p, "capture_pause", map[string]string{"sessionId": id, "operationId": q.ID}, 409, nil)
	client := d.e.remote.current.peers["web"]
	d.host(command{Op: "remoteRevoke", ID: p.id})
	if _, err := client.requestReplay(context.Background(), replayRequest{}); err != errReadForbidden {
		t.Fatal(err)
	}
}

func TestRemoteReplayRechecksEvictionsAndDoesNotExpandThemForResponse(t *testing.T) {
	d := startRemoteTest(t)
	other, session := uid(), uid()
	var sent atomic.Int32
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sent.Add(1)
		w.WriteHeader(204)
	}))
	defer origin.Close()
	for range rowLimit - 1 {
		d.e.put(d.e.record(flow{}, other))
	}
	x := d.e.record(flow{Protocol: "HTTP/1.1"}, session)
	x.Request = &Message{Method: "GET", URL: origin.URL}
	x.CanReplay, x.State = true, "已完成"
	d.e.put(x)
	web, ai := d.pair("web"), d.pair("mcp")
	for _, p := range []testPeer{web, ai} {
		sessions := []string{session}
		if p == ai {
			sessions = append(sessions, other)
		}
		d.host(command{Op: "remoteApprove", ID: p.id, IDs: sessions, Mutations: []string{"records_replay"}, DetailFields: detailFields})
	}
	target, _ := d.trafficTarget(web, x)
	d.post(web, "records_replay", replayRequest{target, "request"}, 403, nil)
	target, _ = d.trafficTarget(ai, x)
	d.post(ai, "records_replay", replayRequest{target, "request"}, 200, nil)
	review := d.review(ai)
	if review.Preview.Evictions != 1 || review.Detail.(trafficReview).Victims[0] != other {
		t.Fatal(review)
	}
	if err := d.e.annotate(other, d.e.order[0], "red", ""); err != nil {
		t.Fatal(err)
	}
	if r := d.decide(ai, true); r.Error != "revision_conflict" || sent.Load() != 0 {
		t.Fatal(r)
	}
	first := d.e.order[0]
	target.ID = uid()
	d.post(ai, "records_replay", replayRequest{target, "request"}, 200, nil)
	result := d.decide(ai, true)
	if result.SourceRecord != x.ID || result.Record == x.ID {
		t.Fatal(result)
	}
	for range 200 {
		if done, _ := d.e.lookup(result.Record); done.Code == 204 {
			break
		}
		time.Sleep(5 * time.Millisecond)
	}
	if child, _ := d.e.lookup(result.Record); child.Code != 204 || sent.Load() != 1 {
		t.Fatal(child.Code)
	}
	if _, present := d.e.lookup(first); present {
		t.Fatal("approved victim was not removed")
	}

	// The response can be larger than the initial estimate. Only the newly
	// sent child may leave RAM in this case. Never displace the next victim.
	e := newEngine()
	full := e.record(flow{}, other)
	full.Path = strings.Repeat("x", byteLimit-1024)
	e.put(full)
	child := e.replayChild(x, x.Request)
	e.put(child)
	child.Response = &Message{Body: make([]byte, 2048)}
	child.State = "已完成"
	e.mu.Lock()
	e.completeReplayLocked(child)
	e.mu.Unlock()
	if _, ok := e.lookup(full.ID); !ok || e.used != full.weight() || len(e.order) != 1 {
		t.Fatal("late response expanded the approved eviction set")
	}
}

func TestActionAvailabilityIsScopedToTheGrantAndSource(t *testing.T) {
	d := startRemoteTest(t)
	session := importShop(t, d.e, d.root)
	web, ai := d.pair("web"), d.pair("mcp")
	d.host(command{Op: "remoteApprove", ID: web.id, IDs: []string{session},
		Mutations: []string{"records_replay", "pending_resolve"}, DetailFields: detailFields})
	d.allowWrites(ai, []string{session})
	for _, source := range []string{workingSet, closedHistory} {
		q := recordLookup{Ref: recordRef{d.e.reads.instance, session, d.e.order[0]}, Source: source}
		var detail recordDetail
		d.post(web, "records_get", q, 200, &detail)
		if detail.Pending != nil || len(detail.ReplayVariants) != 0 {
			t.Fatal(detail)
		}
		if source == workingSet && (detail.PendingUnavailable != "not_waiting" || detail.ReplayUnavailable != "imported_session") ||
			source == closedHistory && (detail.PendingUnavailable != "closed_history" || detail.ReplayUnavailable != "closed_history") {
			t.Fatal(detail)
		}
		raw := d.post(ai, "records_get", q, 200, nil)
		if strings.Contains(raw, "Unavailable") || strings.Contains(raw, "replayVariants") || strings.Contains(raw, "pending") {
			t.Fatal("leaked ungranted mutation details", raw)
		}
	}
	x := d.e.record(flow{}, session)
	x.State, x.CanReplay = "已完成", true
	x.Request = &Message{Method: "GET", URL: "http://example.test/", Size: 3}
	for _, want := range []string{"incomplete_request", "protocol_upgrade", "in_progress", ""} {
		d.e.put(x)
		_, detail := d.trafficTarget(web, x)
		if detail.ReplayUnavailable != want || (want == "") != (len(detail.ReplayVariants) == 1) {
			t.Fatal(detail)
		}
		current, _ := d.e.lookup(x.ID)
		raw, _ := json.Marshal(current.localDetail("view"))
		var local struct {
			CanReplay         bool
			ReplayUnavailable string
		}
		if json.Unmarshal(raw, &local) != nil || local.ReplayUnavailable != want || local.CanReplay != (want == "") {
			t.Fatal(local)
		}
		switch want {
		case "incomplete_request":
			x.Request = &Message{Method: "GET", URL: x.Request.URL}
			x.Code = 101
		case "protocol_upgrade":
			x.Code, x.State = 0, "发送中"
		case "in_progress":
			x.State = "已完成"
		}
	}
	if err := d.e.waitChanges(session); err != nil {
		t.Fatal(err)
	}
}

func TestRevocationDuringCommitPreventsDeleteAndCannotUndoASend(t *testing.T) {
	d := startRemoteTest(t)
	session := importShop(t, d.e, d.root)
	web := d.pair("web")
	d.allowWrites(web, []string{session}, "session_delete")
	req := deleteRequest{uid(), d.e.reads.instance, session}
	d.post(web, "session_delete", req, 200, nil)
	confirmation := d.review(web).Confirmation
	// Hold publication, not Engine.mu. Revoke after acceptance and before
	// the irreversible commit. No timing guess should be needed.
	func() {
		d.e.history.publish.Lock()
		defer d.e.history.publish.Unlock()
		go func() {
			_, _ = d.e.decideMutation(command{ID: web.id, Token: confirmation, Confirmed: true})
		}()
		end := time.Now().Add(3 * time.Second)
		for {
			var r mutationResult
			d.post(web, "operations_get", map[string]string{"operationId": req.ID}, 200, &r)
			if r.State == "executing" {
				break
			}
			if time.Now().After(end) {
				t.Fatal(r)
			}
			time.Sleep(time.Millisecond)
		}
		d.host(command{Op: "remoteRevoke", ID: web.id})
	}()
	waitAudit := func(id string) mutationAudit {
		t.Helper()
		for end := time.Now().Add(3 * time.Second); time.Now().Before(end); {
			for _, r := range d.host(command{Op: "remoteStatus"}).Audit {
				if r.ID == id {
					return r
				}
			}
			time.Sleep(time.Millisecond)
		}
		t.Fatal("no terminal audit")
		return mutationAudit{}
	}
	if r := waitAudit(req.ID); r.State != "failed" || r.Error != "unauthorized" {
		t.Fatal(r)
	}
	if d, err := d.e.deleteSession(d.root, session, "", false, nil); err != nil || d.Working != 6 || d.History != 6 {
		t.Fatal(d, err)
	}

	var sent atomic.Int32
	entered, release := make(chan struct{}, 1), make(chan struct{})
	srv := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {
		sent.Add(1)
		entered <- struct{}{}
		<-release
		panic(http.ErrAbortHandler)
	}))
	defer srv.Close()
	var once sync.Once
	unblock := func() { once.Do(func() { close(release) }) }
	defer unblock()
	x := d.e.record(flow{Protocol: "HTTP/1.1"}, uid())
	x.CanReplay, x.State, x.Request = true, "已完成", &Message{Method: "POST", URL: srv.URL}
	d.e.put(x)
	mcp := d.pair("mcp")
	d.host(command{Op: "remoteApprove", ID: mcp.id, IDs: []string{x.Session}, Mutations: []string{"records_replay"}, DetailFields: detailFields})
	target, _ := d.trafficTarget(mcp, x)
	d.post(mcp, "records_replay", replayRequest{target, "request"}, 200, nil)
	child := d.decide(mcp, true)
	select {
	case <-entered:
	case <-time.After(3 * time.Second):
		t.Fatal("loopback send did not start")
	}
	d.host(command{Op: "remoteRevoke", ID: mcp.id})
	unblock()
	if r := waitAudit(target.ID); r.State != "outcome_unknown" || r.Record != child.Record || r.SourceRecord != x.ID || sent.Load() != 1 {
		t.Fatal(r)
	}
	key := map[string]string{"operationId": target.ID}
	d.post(mcp, "operations_get", key, 401, nil)
	other := d.pair("mcp")
	d.allowWrites(other, []string{x.Session}, "records_annotate")
	d.post(other, "operations_get", key, 404, nil)
}

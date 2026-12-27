package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/query"
)

func sendInWorkspace(t *testing.T, e *Engine, cmd command) Exchange {
	t.Helper()
	preview, err := e.previewReplay(cmd)
	if err != nil || cmd.Session != "" && preview.Session != cmd.Session {
		t.Fatal(preview, err)
	}
	cmd.Token = preview.Operation
	id, err := e.replayLocal(cmd)
	if err != nil {
		t.Fatal(err)
	}
	receipt := waitReplayReceipt(t, e, cmd.Token)
	row, ok := e.lookup(id)
	if !ok || receipt.State != "succeeded" || row.Session != preview.Session || row.RepeaterID != cmd.RepeaterID {
		t.Fatal(receipt, row)
	}
	return row
}

func TestRepeaterSessionSurvivesStopAndReopen(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: o})
	session := e.session
	tab := uid()
	first := command{Action: "composeInSession", Session: session, RepeaterID: tab}
	first.Read, _ = json.Marshal(editorFields{Method: "GET", URL: "https://" + repeaterDemo + "/items?page=1"})
	edit, err := e.buildEdit(first)
	if err != nil {
		t.Fatal(err)
	}
	first.Edit = edit
	root := sendInWorkspace(t, e, first)
	if root.Parent != "" || root.RepeaterTemporary || root.Source != repeaterSource || root.Scan != "" {
		t.Fatal(root)
	}
	if count := e.captureHealth()["Count"]; count != 0 {
		t.Fatal("manual request was counted as captured traffic", count)
	}
	capture := e.record(flow{App: "dev.example", Source: "本地 VPN", Protocol: "HTTP/1.1"}, session)
	capture.State, capture.Method, capture.Request, capture.CanReplay = "已完成", "GET", edit, true
	e.put(capture)
	live := stopDisk(t, e)
	if live.Count != 2 || live.Replays != 1 || live.Source != capture.Source || live.App != capture.App {
		t.Fatal(live)
	}

	// A new blank tab can be added to a *closed* recording. A different
	// capture in progress cannot silently become the reviewed destination.
	second := first
	second.RepeaterID = uid()
	plan, err := e.previewReplay(second)
	if err != nil {
		t.Fatal(err)
	}
	second.Token = plan.Operation
	e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	tampered := second
	tampered.Session = e.session
	if _, err := e.replayLocal(tampered); err != errReadRevision {
		t.Fatal("changed session passed review", err)
	}
	tampered = second
	tampered.RepeaterID = tab
	if _, err := e.replayLocal(tampered); err != errReadRevision {
		t.Fatal("changed tab passed review", err)
	}
	otherID, err := e.replayLocal(second)
	if err != nil || waitReplayReceipt(t, e, second.Token).State != "succeeded" {
		t.Fatal(err)
	}
	child := sendInWorkspace(t, e, command{Action: "repeater", Session: session, ID: root.ID, Rev: root.changedAt,
		RepeaterID: tab, Edit: &Message{Method: "GET", URL: "https://" + repeaterDemo + "/items?page=2"}})
	fromCapture := sendInWorkspace(t, e, command{Action: "repeater", Session: session, ID: capture.ID, Rev: e.rows[capture.ID].changedAt,
		RepeaterID: uid(), Edit: edit})
	temp := sendInWorkspace(t, e, command{Action: "compose", RepeaterID: uid(), Edit: edit})
	if !temp.RepeaterTemporary || temp.Session == session || temp.Session == e.session {
		t.Fatal(temp)
	}
	if err := e.waitChanges(session); err != nil {
		t.Fatal(err)
	}
	e.switchMode(Config{Mode: "off"})
	s, err := openStore(o.Dir, session)
	if err != nil {
		t.Fatal(err)
	}
	meta, err := s.metadata()
	if err != nil || meta.Count != 5 || meta.Frames != 5 || meta.Replays != 4 || meta.App != capture.App {
		t.Fatal(meta, err)
	}
	restarted := newEngine()
	if _, err := restarted.openHistory(s); err != nil {
		t.Fatal(err)
	}
	if len(restarted.rows) != 5 || restarted.rows[child.ID].Parent != root.ID ||
		restarted.rows[fromCapture.ID].Parent != capture.ID || restarted.rows[otherID].RepeaterID != second.RepeaterID ||
		restarted.rows[root.ID].RepeaterID != tab || restarted.rows[child.ID].RepeaterID != tab ||
		restarted.rows[child.ID].Response == nil {
		t.Fatal("restored tab identities or ancestry changed", restarted.order)
	}
	filter, err := query.Compile(query.Filter{Content: "replay"}, query.Results{})
	if err != nil {
		t.Fatal(err)
	}
	for _, row := range restarted.rows {
		var q query.Row
		row.fillQueryRow(&q)
		if filter.Match(&q, q.Outcome(), nil) != (row.ID != capture.ID) {
			t.Fatal("manual root missing from replay filter", row.ID)
		}
	}
	plan, err = restarted.previewReplay(first)
	if err != nil {
		t.Fatal(err)
	}
	first.Token = plan.Operation
	deleteRecording(t, restarted, o.Dir, session)
	if _, err = restarted.replayLocal(first); err == nil || len(restarted.rows) != 0 {
		t.Fatal("deleted recording was recreated", err)
	}
}

func TestRepeaterSessionFirstResponseOutlivesRecorder(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: o})
	ready, release := make(chan struct{}), make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		close(ready)
		select {
		case <-release:
			io.WriteString(w, "after stop")
		case <-r.Context().Done():
		}
	}))
	defer server.Close()
	cmd := command{Action: "composeInSession", Session: e.session, RepeaterID: uid(), Edit: &Message{Method: "GET", URL: server.URL}}
	plan, err := e.previewReplay(cmd)
	if err != nil {
		t.Fatal(err)
	}
	cmd.Token = plan.Operation
	id, err := e.replayLocal(cmd)
	if err != nil {
		t.Fatal(err)
	}
	defer e.cancelLocalReplay(cmd.Token)
	select {
	case <-ready:
	case <-time.After(3 * time.Second):
		t.Fatal("loopback did not receive request")
	}
	if meta := stopDisk(t, e); meta.Count != 0 {
		t.Fatal(meta)
	}
	close(release)
	if receipt := waitReplayReceipt(t, e, cmd.Token); receipt.State != "succeeded" {
		t.Fatal(receipt)
	}
	if err := e.waitChanges(cmd.Session); err != nil {
		t.Fatal(err)
	}
	s, _ := openStore(o.Dir, cmd.Session)
	restarted := newEngine()
	if _, err := restarted.openHistory(s); err != nil {
		t.Fatal(err)
	}
	if got := restarted.rows[id]; got.Response == nil || string(got.Response.Body) != "after stop" || got.RepeaterID != cmd.RepeaterID {
		t.Fatal(got)
	}
}

func TestRepeaterTemporaryTabsShareOnlyTheInMemorySession(t *testing.T) {
	e := newEngine()
	root := t.TempDir()
	request := command{Action: "compose", RepeaterID: uid(), Edit: &Message{Method: "GET", URL: "https://" + repeaterDemo + "/items"}}
	first := sendInWorkspace(t, e, request)
	request.RepeaterID = uid()
	second := sendInWorkspace(t, e, request)
	if first.Session != second.Session || first.RepeaterID == second.RepeaterID ||
		first.Parent != "" || second.Parent != "" || !second.RepeaterTemporary {
		t.Fatal(first, second)
	}
	plan, err := e.previewReplay(request)
	if err != nil {
		t.Fatal(err)
	}
	deleteRecording(t, e, root, first.Session)
	request.Token = plan.Operation
	if _, err := e.replayLocal(request); err != errReadRevision {
		t.Fatal("stale preview recreated a cleared workspace", err)
	}
	fresh := sendInWorkspace(t, e, request)
	if fresh.Session == first.Session || len(e.rows) != 1 {
		t.Fatal(fresh)
	}
}

func TestRepeaterArchiveCanFindOlderRunOutsideWorkingSet(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: o})
	id := e.session
	first := sendInWorkspace(t, e, command{Action: "composeInSession", Session: id, RepeaterID: uid(),
		Edit: &Message{Method: "GET", URL: "https://" + repeaterDemo + "/items?page=1"}})
	for range rowLimit {
		x := e.record(flow{Source: "本地 VPN", App: "dev.example"}, id)
		x.State = "已完成"
		e.put(x)
	}
	if n := e.captureHealth()["Count"]; n != rowLimit {
		t.Fatal("evicting a manual request changed the captured packet count", n)
	}
	meta := stopDisk(t, e)
	if _, ok := e.lookup(first.ID); ok || meta.Count != rowLimit+1 || meta.Replays != 1 || e.captureDropped != 1 {
		t.Fatal("unexpected capture accounting", meta, e.captureDropped)
	}
	restarted := newEngine()
	page := diskCall(t, restarted, command{Op: "recordPage", Session: id, Path: o.Dir, Action: "replay"})
	hits := page["Rows"].([]diskIndex)
	if page["Matches"] != 1 || len(hits) != 1 || hits[0].ID != first.ID || !hits[0].Replay {
		t.Fatal("the archived manual request was not found", page["Matches"])
	}
	restored := diskCall(t, restarted, command{Op: "recordPage", Session: id, Path: o.Dir, Action: "repeater"})
	summaries := restored["Rows"].([]repeaterArchiveRow)
	if len(summaries) != 1 || summaries[0].ID != first.ID || summaries[0].RepeaterID != first.RepeaterID ||
		summaries[0].Path != "/items" || summaries[0].Offset != hits[0].Offset || summaries[0].Session != id ||
		restored["Next"] != 0 || restored["Partial"] != false {
		t.Fatalf("invalid archive projection: %#v", restored)
	}
	x := diskCall(t, restarted, command{Op: "recordDetail", ID: first.ID, Session: id, Path: o.Dir, Rev: hits[0].Offset})["Row"].(Exchange)
	if x.RepeaterID != first.RepeaterID || x.Response == nil || x.Response.Code != 200 || len(restarted.rows) != 0 {
		t.Fatal("archive read should leave the working set untouched", x)
	}
}

func TestRepeaterArchiveOutsideByteLimit(t *testing.T) {
	o := diskTestOptions(t)
	session := uid()
	group := uid()
	old := Exchange{
		Summary: Summary{ID: uid(), Session: session, RepeaterID: group, Source: repeaterSource,
			State: "已完成", Method: "GET", At: 1, Path: "/old", Code: 200},
		Request: &Message{Method: "GET", URL: "https://example.test/old"},
	}
	rows := []Exchange{old}
	large := &Message{Body: make([]byte, bodyLimit), Size: bodyLimit}
	for n := range byteLimit/(4*bodyLimit) + 1 {
		rows = append(rows, Exchange{
			Summary: Summary{ID: uid(), Session: session, State: "已完成", At: int64(n + 2)},
			Request: large, Sent: large, Response: large, Delivered: large,
		})
	}
	if err := newEngine().importRows(o.Dir, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	restarted := newEngine()
	diskCall(t, restarted, command{Op: "recordOpen", Session: session, Path: o.Dir})
	working := len(restarted.rows)
	if _, found := restarted.lookup(old.ID); found || working == 0 || working >= rowLimit {
		t.Fatal("fixture should hit the byte limit before the row limit", working)
	}
	page := diskCall(t, restarted, command{Op: "recordPage", Session: session, Path: o.Dir, Action: "repeater"})
	hits := page["Rows"].([]repeaterArchiveRow)
	if len(hits) != 1 || hits[0].ID != old.ID || hits[0].RepeaterID != group || len(restarted.rows) != working {
		t.Fatal("the archive should recover older sends without replacing live rows", hits)
	}
}

func TestRepeaterArchivePagesAndSelectedOriginals(t *testing.T) {
	o := diskTestOptions(t)
	session, group := uid(), uid()
	original := uid()
	makeRow := func(id, parent, tab string, at int64) Exchange {
		return Exchange{
			Summary: Summary{ID: id, Session: session, Parent: parent, RepeaterID: tab,
				Source: "本地 VPN", State: "已完成", Method: "GET", At: at, Code: 200, Path: "/route?secret=query"},
			Request: &Message{Method: "GET", URL: "https://example.test/route?secret=query",
				Headers: http.Header{"X-Private": {"secret-input"}}, Body: []byte("secret-body")},
			Response: &Message{Code: 200, Body: []byte("secret-response")},
		}
	}
	rows := []Exchange{makeRow(original, "", "", 1), makeRow(uid(), "", "", 2)}
	for n := range recordingPageSize + 1 {
		rows = append(rows, makeRow(uid(), original, group, int64(n+3)))
	}
	// An independent one-shot belongs in the session's history, never
	// assigned to any tab of the same parent.
	rows = append(rows, makeRow(uid(), original, "", 100))
	if err := newEngine().importRows(o.Dir, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	restarted := newEngine()
	cmd := command{Op: "recordPage", Path: o.Dir, Session: session, Action: "repeater"}
	first := diskCall(t, restarted, cmd)
	page := first["Rows"].([]repeaterArchiveRow)
	if first["Next"] != recordingPageSize || len(page) != recordingPageSize ||
		page[0].RepeaterID != "" || page[0].Parent != original || page[1].RepeaterID != group || page[1].Origin != "https://example.test" {
		t.Fatal("missing or incorrect group metadata", first["Next"], len(page))
	}
	data, err := json.Marshal(page)
	if err != nil || strings.Contains(string(data), "secret") || strings.Contains(string(data), "Request") ||
		strings.Contains(string(data), "Response") || strings.Contains(string(data), "RowVersion") {
		t.Fatal("archive list must return summaries only", err)
	}
	cmd.Rev = int64(first["Next"].(int))
	second := diskCall(t, restarted, cmd)
	tail := second["Rows"].([]repeaterArchiveRow)
	if second["Next"] != 0 || len(tail) != 2 || tail[1].ID != rows[2].ID || tail[1].Path != "/route" {
		t.Fatal("older sends missing", second)
	}
	cmd.Rev = 0
	cmd.Read, _ = json.Marshal(map[string][]string{"IDs": {original, uid()}})
	selected := diskCall(t, restarted, cmd)
	hits := selected["Rows"].([]repeaterArchiveRow)
	if len(hits) != 1 || hits[0].ID != original || hits[0].Parent != "" || selected["Partial"] != true || len(restarted.rows) != 0 {
		t.Fatal("selected originals must not load unrelated or editable rows", selected)
	}
	cmd.Read, _ = json.Marshal(map[string][]string{"IDs": make([]string, recordingPageSize+1)})
	if _, err := restarted.recordCommand(cmd); err == nil {
		t.Fatal("unbounded original lookup accepted")
	}
}

func TestRepeaterSessionAllowsAnyLoadedSessionAndRejectsInvalidDestinations(t *testing.T) {
	e := newEngine()
	m := &Message{Method: "GET", URL: "https://" + repeaterDemo + "/items"}
	for _, source := range []string{jsonSource, harSource, "离线明文", "eBPF 旁路 · eCapture"} {
		x := e.record(flow{Source: source}, uid())
		x.ReadOnly = source != "离线明文"
		e.put(x)
		if _, err := e.previewReplay(command{Action: "composeInSession", Session: x.Session, Edit: m}); err != nil {
			t.Fatalf("rejected loaded session %s: %v", source, err)
		}
	}
	temp := sendInWorkspace(t, e, command{Action: "compose", Edit: m})
	e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	defer e.switchMode(Config{Mode: "off"})
	for _, edit := range []*Message{
		{Method: "GET", URL: "https://example.invalid/"},
		{Method: "GET", URL: m.URL, Headers: http.Header{"Cookie": {"private"}}},
	} {
		if _, err := e.previewReplay(command{Action: "composeInSession", Session: e.session, Edit: edit}); err != nil {
			t.Fatalf("rejected valid composeInSession request %s: %v", edit.URL, err)
		}
	}
	for _, cmd := range []command{
		{Action: "composeInSession"},
		{Action: "composeInSession", Session: uid()},
		{Action: "composeInSession", Session: temp.Session},
		{Action: "composeInSession", Session: e.session, ID: uid()},
		{Action: "composeInSession", Session: e.session, Rev: 1},
		{Action: "composeInSession", Session: e.session, RepeaterID: "unbounded"},
		{Action: "composeInSession", Session: e.session, Edit: &Message{Method: "GET", URL: "https://example.invalid:65536/"}},
		{Action: "composeInSession", Session: e.session, Edit: &Message{Method: "GET", URL: m.URL, Headers: http.Header{"Upgrade": {"websocket"}}}},
	} {
		if cmd.Edit == nil {
			cmd.Edit = m
		}
		if _, err := e.previewReplay(cmd); err == nil {
			t.Fatal("invalid preview accepted", cmd)
		}
	}
}

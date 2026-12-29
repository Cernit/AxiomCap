package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func persistWorkingSession(t *testing.T, e *Engine, session string) string {
	t.Helper()
	root := t.TempDir()
	a := e.workingArchive(session)
	if err := newEngine().importRows(root, a.Rows, a.Moments, nil); err != nil {
		t.Fatal(err)
	}
	return root
}

func TestHistoryRetainsEvictedRowsAndReplay(t *testing.T) {
	for _, tc := range []struct {
		name        string
		count, size int
	}{
		{"rows", rowLimit, 0},
		{"bytes", byteLimit / (2 * bodyLimit), bodyLimit},
	} {
		t.Run(tc.name, func(t *testing.T) {
			e := newEngine()
			root, session := t.TempDir(), uid()
			body := bytes.Repeat([]byte("x"), tc.size)
			row := func(i int) Exchange {
				x := e.record(flow{App: "dev.netlab", Host: "api.example.test", IP: "10.0.2.2", Source: "本地 VPN"}, session)
				x.At, x.State, x.Code = int64(i+1), "已完成", 200
				x.Request = &Message{Body: body, Size: int64(len(body))}
				x.Response = &Message{Body: body, Size: int64(len(body))}
				return x
			}
			rows := make([]Exchange, tc.count)
			for i := range rows {
				rows[i] = row(i)
			}
			if err := e.importRows(root, rows, nil, nil); err != nil {
				t.Fatal(err)
			}
			if len(e.rows) != tc.count {
				t.Fatal("unexpected initial working set size", len(e.rows))
			}
			replay := row(tc.count)
			replay.App, replay.Parent = "AxiomCap", rows[tc.count-1].ID
			e.put(replay)
			if _, ok := e.lookup(rows[0].ID); ok {
				t.Fatal("oldest record was not evicted")
			}
			if err := e.waitChanges(session); err != nil {
				t.Fatal(err)
			}
			saved, err := newEngine().localReader(root).openRecording(t.Context(), session)
			if err != nil {
				t.Fatal(err)
			}
			defer saved.f.Close()
			m := saved.meta
			if m.Count != tc.count+1 || m.Replays != 1 || m.App != "dev.netlab" || m.HostCount != 1 || m.Started != 1 {
				t.Fatal(m)
			}
			if len(saved.index.order) != m.Count {
				t.Fatal("incorrect frame count")
			}
			for i, want := range append(rows, replay) {
				got, err := saved.exchange(saved.f, saved.index.order[i])
				if err != nil || got.ID != want.ID || got.IP != want.IP || got.Host != want.Host || !bytes.Equal(got.Response.Body, body) {
					t.Fatalf("lost record %d after %s eviction: %v", i, tc.name, err)
				}
			}
		})
	}
}

func TestHistoryRefusesToAppendToTornFrame(t *testing.T) {
	c, rows := readArchive(t, 2, nil)
	s, err := openStore(c.root, rows[0].Session)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(s.dir, "traffic")
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	truncated := data[:len(data)-1]
	if err := os.Truncate(path, int64(len(truncated))); err != nil {
		t.Fatal(err)
	}
	q := exportRequest{Session: rows[0].Session, Format: "json", All: true}
	if _, err := c.e.execute(phoneExport(t, c.root, "", q), nil); err == nil {
		t.Fatal("offered a whole-session export from an incomplete recording")
	}
	q.All, q.IDs = false, []string{rows[0].ID}
	if _, report := exportFixture(t, c.e, c.root, q); report.Count != 1 || report.Source != closedHistory {
		t.Fatal("intact row was not independently exportable", report)
	}
	if err := s.update(rows[:1], &c.e.recordingIndex); err != errRecording {
		t.Fatal("accepted a torn frame", err)
	}
	if after, err := os.ReadFile(path); err != nil || !bytes.Equal(after, truncated) {
		t.Fatal("changed damaged archive", err)
	}
}

func TestHistoryReopenAnnotateAndExportBeyondMemory(t *testing.T) {
	opt := &recordingOptions{Dir: t.TempDir(), BudgetMiB: 1024, BodyKiB: 8192}
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: opt, Target: "dev.netlab"})
	id := e.session
	if _, err := e.markMoment(id, "first step"); err != nil {
		t.Fatal(err)
	}
	var first, last string
	for n := 0; n < rowLimit+25; n++ {
		x := e.record(flow{Source: "本地 VPN", Host: "example.test", IP: "192.0.2.1", Protocol: "HTTP/1.1"}, id)
		x.Method, x.State, x.Path, x.Code = "GET", "已完成", fmt.Sprintf("/items/%d?token=private", n), 200
		x.Request = &Message{Method: "GET", URL: "http://example.test" + x.Path,
			Headers: http.Header{"Cookie": {"secret-cookie"}}, Trailers: http.Header{"Authorization": {"secret-trailer"}}}
		x.Response = &Message{Code: 200, Body: []byte("hello"), Size: 5}
		if n == 0 {
			first = x.ID
			x.Comment = "first comment"
		}
		last = x.ID
		e.put(x)
	}
	m := stopDisk(t, e)
	if m.Count != 525 || m.Limit != 1<<30 || m.BodyKiB != 8192 || m.Annotations != 1 {
		t.Fatal(m)
	}
	fresh := newEngine()
	c := command{Op: "recordOpen", Path: opt.Dir, Session: id}
	if p := diskCall(t, fresh, c); p["Count"] != 525 || p["Partial"] != false || len(p["Moments"].([]moment)) != 1 {
		t.Fatal(p)
	}
	if len(fresh.rows) != rowLimit || fresh.rows[last].ID != last || fresh.rows[first].ID != "" {
		t.Fatal("wrong working set")
	}
	if err := fresh.annotate(id, last, "red", "last note"); err != nil {
		t.Fatal(err)
	}
	if _, err := fresh.changeLabels(id, []string{last}, "blue", nil); err != nil {
		t.Fatal(err)
	}
	restarted := newEngine()
	c.Op = "recordList"
	list := diskCall(t, restarted, c)["Items"].([]recordingStatus)
	if len(list) != 1 || list[0].Count != 525 || list[0].Annotations != 2 || list[0].Target != "dev.netlab" {
		t.Fatal(list)
	}
	c.Op = "recordMatch"
	for _, term := range []string{"first comment", "last note", "192.0.2.1", "/items/0", "token=private"} {
		c.Token = term
		if match, err := restarted.execute(c, nil); err != nil || !match.(map[string]bool)["Match"] {
			t.Fatal(term, match, err)
		}
	}
	if len(restarted.rows) != 0 {
		t.Fatal("history search changed the working set")
	}
	c.Op, c.Token, c.Rev, c.ID = "recordDetail", "", -1, last
	item := diskCall(t, restarted, c)["Row"].(Exchange)
	if item.Highlight != "blue" || item.Comment != "last note" {
		t.Fatal(item)
	}
	har := phoneExport(t, opt.Dir, "selection", exportRequest{Session: id, Format: "har", All: true})
	harCmd, harPreview := reviewPhoneExport(t, restarted, har)
	harData := writeReviewedExport(t, restarted, harCmd, harPreview)
	if result := commitImport(t, newEngine(), t.TempDir(), "har", harData); result.Count != 525 || result.Cached != rowLimit {
		t.Fatal("HAR lost saved records", result)
	}
	got, p := exportFixture(t, restarted, opt.Dir, exportRequest{Session: id, Format: "json"})
	if p.Count != 525 || p.Comments != 2 || p.Marks != 1 {
		t.Fatal(p)
	}
	for _, s := range []string{"token=private", "first step", "first comment", "last note", "aGVsbG8="} {
		if bytes.Contains(got, []byte(s)) {
			t.Fatalf("export includes unchecked field %q", s)
		}
	}
	var a archiveData
	if json.Unmarshal(got, &a) != nil || len(a.Rows) != 525 || a.Rows[0].ID != first || a.Rows[524].ID != last {
		t.Fatal("incomplete full session export")
	}
	if a.Rows[0].Request.Headers.Get("Cookie") != "secret-cookie" || a.Rows[524].Request.Trailers.Get("Authorization") != "secret-trailer" {
		t.Fatal("lost headers or trailers in disk export")
	}
	q := exportRequest{Session: id, Format: "json", Comments: true, Bodies: true, Query: true}
	data, _ := exportFixture(t, restarted, opt.Dir, q)
	if json.Unmarshal(data, &a) != nil || len(a.Moments) != 1 || a.Rows[0].Comment != "first comment" ||
		a.Rows[524].Request.Headers.Get("Cookie") != "secret-cookie" || string(a.Rows[524].Response.Body) != "hello" {
		t.Fatal("raw export missing data")
	}
	q.IDs = []string{last, first}
	selected, report := exportFixture(t, restarted, opt.Dir, q)
	if report.Comments != 2 {
		t.Fatal(report)
	}
	var subset archiveData
	if json.Unmarshal(selected, &subset) != nil || len(subset.Moments) != 0 ||
		len(subset.Rows) != 2 || subset.Rows[0].ID != last || subset.Rows[1].ID != first {
		t.Fatal("selection or order changed, or included unrelated session markers")
	}
	stale, _ := reviewPhoneExport(t, restarted, phoneExport(t, opt.Dir, "selection", q))
	if err := fresh.annotate(id, last, "", "after preview"); err != nil {
		t.Fatal(err)
	}
	assertStaleExport(t, restarted, stale)
	diskCall(t, restarted, command{Op: "recordOpen", Path: opt.Dir, Session: id})
	deleteRecording(t, restarted, opt.Dir, id)
	if len(restarted.rows) > 0 || len(restarted.moments) > 0 || len(restarted.history.stores) > 0 {
		t.Fatal("deleted history survived in memory")
	}
	if _, err := os.Stat(filepath.Join(opt.Dir, id)); !os.IsNotExist(err) {
		t.Fatal("history directory survived deletion", err)
	}
}

func TestArchiveExportRejectsReplacementOfEqualLength(t *testing.T) {
	e := newEngine()
	root, session := t.TempDir(), uid()
	dir := filepath.Join(root, session)
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	x := e.record(flow{Host: "fixture.test"}, session)
	x.Comment = "before"
	if err := (recordStore{dir}).writeImport([]Exchange{x}, nil); err != nil {
		t.Fatal(err)
	}
	q := exportRequest{Session: session, Format: "json", All: true, Comments: true}
	cmd, _ := reviewPhoneExport(t, e, phoneExport(t, root, "selection", q))
	file := filepath.Join(dir, "traffic")
	original, err := os.Stat(file)
	if err != nil {
		t.Fatal(err)
	}
	other := t.TempDir()
	x.Comment = "change"
	if err := (recordStore{other}).writeImport([]Exchange{x}, nil); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(filepath.Join(other, "traffic"), file); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(file, original.ModTime(), original.ModTime()); err != nil {
		t.Fatal(err)
	}
	if stat, err := os.Stat(file); err != nil || stat.Size() != original.Size() {
		t.Fatal("test must preserve file size", err)
	}
	assertStaleExport(t, e, cmd)
}

func TestHistoryDrainsChangesDuringStop(t *testing.T) {
	e := newEngine()
	opt := diskTestOptions(t)
	e.switchMode(Config{Mode: "debug", Recording: opt})
	x := e.record(flow{Host: "example.test"}, e.session)
	x.State = "已完成"
	e.put(x)
	r := e.lastRecorder
	e.passive.running = true
	e.switchMode(Config{Mode: "off"})
	if err := e.annotateInFlight(x.Session, x.ID, "blue", "changed while closing"); err != nil {
		t.Fatal(err)
	}
	e.runChecks()
	select {
	case <-r.done:
	case <-time.After(3 * time.Second):
		t.Fatal("stop blocked")
	}
	if err := e.waitChanges(x.Session); err != nil {
		t.Fatal(err)
	}
	c := command{Op: "recordDetail", Session: x.Session, ID: x.ID, Rev: -1, Path: opt.Dir}
	if diskCall(t, newEngine(), c)["Row"].(Exchange).Comment != "changed while closing" {
		t.Fatal("lost edit after stop")
	}
}

func TestHistoryHTTPAndHARImports(t *testing.T) {
	root := t.TempDir()
	e := newEngine()
	id := commitImport(t, e, root, "http", []byte("GET /test HTTP/1.1\r\nHost: api.test\r\n\r\n")).Session
	data := sampleHAR(t)
	r, err := e.testImport(root, "har", data, nil)
	if err != nil {
		t.Fatal(err)
	}
	if items := diskCall(t, e, command{Op: "recordList", Path: root})["Items"].([]recordingStatus); len(items) != 1 || items[0].ID != id {
		t.Fatal(items)
	}
	r, err = e.testImport(root, "har", data, &r.importConfirmation)
	if err != nil {
		t.Fatal(err)
	}
	fresh := newEngine()
	if items := diskCall(t, fresh, command{Op: "recordList", Path: root})["Items"].([]recordingStatus); len(items) != 2 {
		t.Fatal(items)
	}
	diskCall(t, fresh, command{Op: "recordOpen", Session: r.Session, Path: root})
	if len(fresh.rows) != r.Count || fresh.rows[fresh.order[0]].Source != harSource {
		t.Fatal("HAR did not survive restart")
	}
	_, preview := exportFixture(t, fresh, root, exportRequest{Session: r.Session, Format: "har"})
	if preview.Count != r.Count {
		t.Fatal(preview)
	}
}

func TestHistoryImportFailureDoesNotEvictOrPublish(t *testing.T) {
	e := newEngine()
	for i := 0; i < rowLimit; i++ {
		e.put(e.record(flow{Host: "example.test"}, "previous"))
	}
	root := t.TempDir()
	data := sampleHAR(t)
	r, err := e.testImport(root, "har", data, nil)
	if err != nil || r.Evictions == 0 {
		t.Fatal(r, err)
	}
	oldest := e.order[0]
	badPath := filepath.Join(root, "bad-path")
	if err := os.WriteFile(badPath, nil, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := e.testImport(badPath, "har", data, &r.importConfirmation); err == nil || e.order[0] != oldest {
		t.Fatal("failed write changed the working set", err)
	}
	if err := e.annotate("previous", oldest, "green", "new comment"); err != nil {
		t.Fatal(err)
	}
	if _, err := e.testImport(root, "har", data, &r.importConfirmation); err == nil || e.order[0] != oldest {
		t.Fatal("stale preview changed the working set", err)
	}
	if items, err := os.ReadDir(root); err != nil || len(items) != 1 || items[0].Name() != "bad-path" {
		t.Fatal("failed import left a file or directory", items, err)
	}
}

func TestHistoryRecoveryAndReplay(t *testing.T) {
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		w.Write([]byte("replayed"))
	}))
	defer origin.Close()
	e := newEngine()
	o := diskTestOptions(t)
	e.switchMode(Config{Mode: "debug", Recording: o})
	x := e.record(flow{Host: "localhost", Protocol: "HTTP/1.1"}, e.session)
	x.Method, x.Path, x.State, x.CanReplay = "GET", "/one", "已完成", true
	x.Request = &Message{Method: "GET", URL: origin.URL + x.Path}
	e.put(x)
	y := e.record(flow{Host: "localhost"}, e.session)
	y.Comment, y.State = "preserved", "已完成"
	e.put(y)
	before := stopDisk(t, e)
	s, err := openStore(o.Dir, x.Session)
	if err != nil {
		t.Fatal(err)
	}
	// Simulate a complete data file and an older metadata checkpoint.
	stale := before
	stale.Ended, stale.Bytes, stale.Frames, stale.Count, stale.Annotations = 0, 0, 0, 0, 0
	if err := s.writeMeta(stale); err != nil {
		t.Fatal(err)
	}
	e = newEngine()
	c := command{Op: "recordList", Path: o.Dir, Session: x.Session}
	got := diskCall(t, e, c)["Items"].([]recordingStatus)[0]
	if got.Count != 2 || got.Issue != interruptedCapture {
		t.Fatal(got)
	}
	c.Op = "recordOpen"
	diskCall(t, e, c)
	if err := e.annotate(x.Session, x.ID, "", "after restart"); err != nil {
		t.Fatal(err)
	}
	id, err := e.replay(e.rows[x.ID], x.Request)
	if err != nil {
		t.Fatal(err)
	}
	waitFor(t, e, func(r Exchange) bool { return r.ID == id && r.State == "已完成" })
	if err := e.waitChanges(x.Session); err != nil {
		t.Fatal(err)
	}
	m, err := s.metadata()
	if err != nil || m.Count != 3 || m.Replays != 1 || m.Annotations != 2 || m.Bytes <= before.Bytes ||
		m.Ended == 0 || m.Frames != before.Frames+2 || m.Issue != interruptedCapture {
		t.Fatal(m, err)
	}
	fresh := newEngine()
	diskCall(t, fresh, c)
	if fresh.rows[x.ID].Comment != "after restart" || fresh.rows[y.ID].Comment != "preserved" ||
		fresh.rows[id].Parent != x.ID || string(fresh.rows[id].Response.Body) != "replayed" {
		t.Fatal("lost recovered edits or replay")
	}
}

func TestHistoryAnnotationWhileChecksDrain(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	pluginCall(t, e, installTestPlugin(t, e, examplePlugin(t, "passive")))
	e.switchMode(Config{Mode: "debug", Recording: o})
	r := e.lastRecorder
	e.passive.running = true
	x := e.record(flow{Host: "test.example"}, e.session)
	x.Method, x.Path, x.State = "GET", "/p?api_key=test", "已完成"
	x.Request = &Message{Method: x.Method, URL: "https://test.example" + x.Path}
	e.put(x)
	e.switchMode(Config{Mode: "off"})
	if err := e.annotateInFlight(x.Session, x.ID, "red", "late note"); err != nil {
		t.Fatal(err)
	}
	e.runChecks()
	<-r.done
	c := command{Op: "recordDetail", Path: o.Dir, Session: x.Session, ID: x.ID, Rev: -1}
	checked := diskCall(t, e, c)["Row"].(Exchange)
	if checked.Comment != "late note" || checked.Scan != "done" || len(checked.Findings) == 0 {
		t.Fatal("annotation and findings must both survive stop", checked.Scan, checked.Comment)
	}
}

func TestHistoryObserverPersistsReportedBodies(t *testing.T) {
	for _, h2 := range []bool{false, true} {
		e := newEngine()
		options := diskTestOptions(t)
		options.BodyKiB = 256
		e.switchMode(Config{Mode: "debug", Backend: "ecapture", Recording: options})
		o := observer{engine: e, session: e.session, target: "dev.sample"}
		req := strings.Repeat("x", 3*bodyLimit+11)
		res := strings.Repeat("y", 5*bodyLimit+21)
		request := fmt.Sprintf("POST /large HTTP/1.1\r\nHost: example.test\r\nContent-Length: %d\r\n\r\n%s", len(req), req)
		response := fmt.Sprintf("HTTP/1.1 200 OK\r\nContent-Length: %d\r\n\r\n%s", len(res), res)
		stream := ""
		if h2 {
			stream = "1"
			request = "POST /large HTTP/2\r\n\r\n" + req
			response = "HTTP/2 200 OK\r\n\r\n" + res
		}
		if !o.observe(observeTestEvent("request", stream, request)) || !o.observe(observeTestEvent("response", stream, response)) {
			t.Fatal("missing sample")
		}
		x := e.rows[e.order[0]]
		if !x.ReadOnly || x.CanReplay || len(x.Request.Body) != bodyLimit || len(x.Response.Body) != bodyLimit || x.State != "已完成" {
			t.Fatal("observer preview or read-only state changed")
		}
		stopDisk(t, e)
		fresh := newEngine()
		data, reply := exportFixture(t, fresh, options.Dir, exportRequest{Session: x.Session, Format: "json", Bodies: true})
		if reply.Count != 1 {
			t.Fatal(reply)
		}
		restored := newEngine()
		root := t.TempDir()
		r := commitImport(t, restored, root, "json", data)
		data, _ = exportFixture(t, restored, root, exportRequest{Session: r.Session, Format: "json", Bodies: true})
		var got archiveData
		if err := json.Unmarshal(data, &got); err != nil || len(got.Rows) != 1 {
			t.Fatal(err)
		}
		row := got.Rows[0]
		if string(row.Request.Body) != req || row.Request.Partial || string(row.Response.Body) != res[:256<<10] || !row.Response.Partial {
			t.Fatal("unexpected saved body", h2, len(row.Request.Body), len(row.Response.Body), row.Request.Partial, row.Response.Partial)
		}
	}
}

func TestPausedCaptureHistoryJSONRoundTrip(t *testing.T) {
	e := newEngine()
	opt := diskTestOptions(t)
	e.switchMode(Config{Mode: "debug", Backend: "ecapture", Recording: opt})
	o := observer{engine: e, session: e.session, target: "dev.sample"}
	for _, path := range []string{"/before", "/paused", "/after"} {
		setPause(t, e, path == "/paused")
		request := "GET " + path + "?key=secret-query HTTP/1.1\r\nHost: example.test\r\nX-CSRF-Token: secret-header\r\n\r\n"
		if !o.observe(observeTestEvent("request", "", request)) ||
			!o.observe(observeTestEvent("response", "", "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")) {
			t.Fatal(path)
		}
	}
	if _, err := e.markMoment(e.session, "end"); err != nil {
		t.Fatal(err)
	}
	status := stopDisk(t, e)
	if status.Count != 2 {
		t.Fatal(status)
	}
	cold := newEngine()
	data, preview := exportFixture(t, cold, opt.Dir, exportRequest{Session: status.ID, Format: "json", Bodies: true, Comments: true})
	if preview.Count != 2 || preview.Marks != 1 {
		t.Fatal(preview)
	}
	if len(data) != preview.Bytes || bytes.Contains(data, []byte("/paused")) || bytes.Contains(data, []byte("secret-query")) || !bytes.Contains(data, []byte("secret-header")) {
		t.Fatal("disk export changed headers or included paused / unchecked data")
	}
	r, err := cold.testImport(opt.Dir, "json", data, nil)
	if err != nil || r.Count != 2 || r.MomentCount != 1 || r.Export == nil || r.Export.MaskedHeaders {
		t.Fatal(r, err)
	}
	changed := append(bytes.Clone(data), ' ')
	if _, err := cold.testImport(opt.Dir, "json", changed, &r.importConfirmation); err == nil {
		t.Fatal("accepted changed file")
	}
	if dirs, err := os.ReadDir(opt.Dir); err != nil || len(dirs) != 1 || len(cold.rows) != 0 {
		t.Fatal("unconfirmed import modified history", err)
	}
	saved, err := cold.testImport(opt.Dir, "json", data, &r.importConfirmation)
	if err != nil || saved.Session == status.ID {
		t.Fatal(saved, err)
	}
	restarted := newEngine()
	diskCall(t, restarted, command{Op: "recordOpen", Path: opt.Dir, Session: saved.Session})
	if len(restarted.rows) != 2 || len(restarted.moments[saved.Session]) != 1 {
		t.Fatal("import did not persist")
	}
	for i, path := range []string{"/before", "/after"} {
		x := restarted.rows[restarted.order[i]]
		if x.Source != jsonSource || !x.ReadOnly || x.CanReplay || x.Path != path || string(x.Response.Body) != "ok" {
			t.Fatal("unexpected imported exchange", x.Summary)
		}
	}
}

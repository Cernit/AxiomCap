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
	"syscall"
	"testing"
	"time"
)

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
	if _, err := fresh.execute(command{Op: "annotate", Session: id, ID: last, Highlight: "red", Comment: "last note"}, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := fresh.execute(command{Op: "markRecords", Session: id, IDs: []string{last}, Highlight: "blue"}, nil); err != nil {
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
	c.Op = "previewHAR"
	if _, err := restarted.execute(c, nil); err == nil || !strings.Contains(err.Error(), "500") {
		t.Fatal("HAR must report oversized session, not silently export RAM", err)
	}
	c.Op = "previewJSON"
	preview, err := restarted.execute(c, nil)
	if err != nil {
		t.Fatal(err)
	}
	p := preview.(jsonExportReport)
	if !p.ExceedsImportLimits || p.Count != 525 || p.Comments != 2 || p.Marks != 1 || p.Digest == "" {
		t.Fatal(p)
	}
	c.JSON.Digest = p.Digest
	got := readTestJSON(t, restarted, c)
	if len(got) != p.Bytes {
		t.Fatal("preview size differs from disk export", len(got), p.Bytes)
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
	c.JSON = fileOptions{IncludeComments: true, IncludeBodies: true, IncludeQuery: true}
	report, err := restarted.execute(c, nil)
	if err != nil {
		t.Fatal(err)
	}
	c.JSON.Digest = report.(jsonExportReport).Digest
	data := readTestJSON(t, restarted, c)
	if json.Unmarshal(data, &a) != nil || len(a.Moments) != 1 || a.Rows[0].Comment != "first comment" ||
		a.Rows[524].Request.Headers.Get("Cookie") != "secret-cookie" || string(a.Rows[524].Response.Body) != "hello" {
		t.Fatal("raw export missing data")
	}
	c.JSON.IDs = []string{last, first}
	report, err = restarted.execute(c, nil)
	if err != nil || report.(jsonExportReport).ExceedsImportLimits || report.(jsonExportReport).Comments != 2 {
		t.Fatal(report, err)
	}
	c.JSON.Digest = report.(jsonExportReport).Digest
	var subset archiveData
	if json.Unmarshal(readTestJSON(t, restarted, c), &subset) != nil || len(subset.Moments) != 0 ||
		len(subset.Rows) != 2 || subset.Rows[0].ID != last || subset.Rows[1].ID != first {
		t.Fatal("selection or order changed, or included unrelated session markers")
	}
	if _, err := fresh.execute(command{Op: "annotate", Session: id, ID: last, Comment: "after preview"}, nil); err != nil {
		t.Fatal(err)
	}
	dest, err := os.CreateTemp(t.TempDir(), "changed*.json")
	if err != nil {
		t.Fatal(err)
	}
	defer dest.Close()
	c.Op = "exportJSON"
	c.FD, err = syscall.Dup(int(dest.Fd()))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := restarted.execute(c, nil); err == nil || !strings.Contains(err.Error(), "重新预览") {
		t.Fatal("accepted stale confirmation", err)
	}
	if fi, err := dest.Stat(); err != nil || fi.Size() != 0 {
		t.Fatal("wrote bytes after a stale preview")
	}
	diskCall(t, restarted, command{Op: "recordOpen", Path: opt.Dir, Session: id})
	if _, err := restarted.execute(command{Op: "recordDelete", Path: opt.Dir, Session: id}, nil); err != nil {
		t.Fatal(err)
	}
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
	cmd := command{Op: "previewJSON", Session: session, Path: root, JSON: fileOptions{IncludeComments: true}}
	report, err := e.exportJSON(cmd)
	if err != nil {
		t.Fatal(err)
	}
	cmd.JSON.Digest = report.(jsonExportReport).Digest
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
	next, err := e.exportJSON(cmd)
	if err != nil || next.(jsonExportReport).Digest == cmd.JSON.Digest {
		t.Fatal("different contents reused a reviewed version", err)
	}
	dest, err := os.CreateTemp(t.TempDir(), "copy*.json")
	if err != nil {
		t.Fatal(err)
	}
	defer dest.Close()
	cmd.Op = "exportJSON"
	cmd.FD, err = syscall.Dup(int(dest.Fd()))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := e.exportJSON(cmd); err == nil || !strings.Contains(err.Error(), "重新预览") {
		t.Fatal("exported the wrong archive", err)
	}
	if stat, err := dest.Stat(); err != nil || stat.Size() != 0 {
		t.Fatal("wrote before checking the archive", err)
	}
}

func readTestJSON(t *testing.T, e *Engine, c command) []byte {
	t.Helper()
	f, err := os.CreateTemp(t.TempDir(), "result*.json")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	c.Op = "exportJSON"
	c.FD, err = syscall.Dup(int(f.Fd()))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := e.execute(c, nil); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(f.Name())
	if err != nil {
		t.Fatal(err)
	}
	return data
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
	if err := e.annotate(x.Session, x.ID, "blue", "changed while closing"); err != nil {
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
	out, err := e.execute(command{Op: "import", Path: root, Action: "http", Data: []byte("GET /test HTTP/1.1\r\nHost: api.test\r\n\r\n")}, nil)
	if err != nil {
		t.Fatal(err)
	}
	id := out.(map[string]string)["Session"]
	c := command{Op: "inspectHAR", Path: root, Data: sampleHAR(t)}
	r, err := e.importHAR(c)
	if err != nil {
		t.Fatal(err)
	}
	if items := diskCall(t, e, command{Op: "recordList", Path: root})["Items"].([]recordingStatus); len(items) != 1 || items[0].ID != id {
		t.Fatal(items)
	}
	c.Op, c.HAR.Digest = "importHAR", r.Digest
	r, err = e.importHAR(c)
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
	preview, err := fresh.execute(command{Op: "previewHAR", Session: r.Session, Path: root}, nil)
	if err != nil || preview.(harReport).Count != r.Count {
		t.Fatal(preview, err)
	}
}

func TestHistoryImportFailureDoesNotEvictOrPublish(t *testing.T) {
	e := newEngine()
	for i := 0; i < rowLimit; i++ {
		e.put(e.record(flow{Host: "example.test"}, "previous"))
	}
	root := t.TempDir()
	c := command{Op: "inspectHAR", Data: sampleHAR(t), Path: root}
	r, err := e.importHAR(c)
	if err != nil || r.Evictions == 0 {
		t.Fatal(r, err)
	}
	c.Op, c.HAR.Digest, c.HAR.Evictions = "importHAR", r.Digest, r.Evictions
	oldest := e.order[0]
	c.Path = filepath.Join(root, "bad-path")
	if err := os.WriteFile(c.Path, nil, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := e.importHAR(c); err == nil || e.order[0] != oldest {
		t.Fatal("failed write changed the working set", err)
	}
	c.Path = root
	if err := e.annotate("previous", oldest, "green", "new comment"); err != nil {
		t.Fatal(err)
	}
	if _, err := e.importHAR(c); err == nil || e.order[0] != oldest {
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
	if _, err := e.execute(command{Op: "annotate", Session: x.Session, ID: x.ID, Comment: "after restart"}, nil); err != nil {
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
	pluginCall(t, e, installTestPlugin(t, e, bundled(t, "passive")))
	e.switchMode(Config{Mode: "debug", Recording: o})
	r := e.lastRecorder
	e.passive.running = true
	x := e.record(flow{Host: "test.example"}, e.session)
	x.Method, x.Path, x.State = "GET", "/p?api_key=test", "已完成"
	x.Request = &Message{Method: x.Method, URL: "https://test.example" + x.Path}
	e.put(x)
	e.switchMode(Config{Mode: "off"})
	if err := e.annotate(x.Session, x.ID, "red", "late note"); err != nil {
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
		c := command{Op: "previewJSON", Path: options.Dir, Session: x.Session, JSON: fileOptions{IncludeBodies: true}}
		reply, err := fresh.execute(c, nil)
		if err != nil {
			t.Fatal(err)
		}
		if !reply.(jsonExportReport).ExceedsImportLimits {
			t.Fatal("missing warning about large bodies")
		}
		c.JSON.Digest = reply.(jsonExportReport).Digest
		var got archiveData
		if err := json.Unmarshal(readTestJSON(t, fresh, c), &got); err != nil || len(got.Rows) != 1 {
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
	c := command{Op: "previewJSON", Path: opt.Dir, Session: status.ID, JSON: fileOptions{IncludeBodies: true, IncludeComments: true}}
	v, err := cold.execute(c, nil)
	if err != nil {
		t.Fatal(err)
	}
	preview := v.(jsonExportReport)
	if preview.Count != 2 || preview.Marks != 1 || preview.ExceedsImportLimits {
		t.Fatal(preview)
	}
	c.JSON.Digest = preview.Digest
	data := readTestJSON(t, cold, c)
	if len(data) != preview.Bytes || bytes.Contains(data, []byte("/paused")) || bytes.Contains(data, []byte("secret-query")) || !bytes.Contains(data, []byte("secret-header")) {
		t.Fatal("disk export changed headers or included paused / unchecked data")
	}
	imp := command{Op: "inspectJSON", Path: opt.Dir, Data: data}
	r, err := cold.importJSON(imp)
	if err != nil || r.Count != 2 || r.MomentCount != 1 || r.Export == nil || r.Export.MaskedHeaders {
		t.Fatal(r, err)
	}
	imp.Op, imp.JSON.importConfirmation = "importJSON", r.importConfirmation
	imp.Data = append(bytes.Clone(data), ' ')
	if _, err := cold.importJSON(imp); err == nil {
		t.Fatal("accepted changed file")
	}
	if dirs, err := os.ReadDir(opt.Dir); err != nil || len(dirs) != 1 || len(cold.rows) != 0 {
		t.Fatal("unconfirmed import modified history", err)
	}
	imp.Data = data
	saved, err := cold.importJSON(imp)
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

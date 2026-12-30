package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"os"
	"slices"
	"strings"
	"testing"
)

func jsonExample(t *testing.T) []byte {
	t.Helper()
	raw, err := os.ReadFile("../tools/fixtures/sessions/netlab.axcap")
	if err != nil {
		t.Fatal(err)
	}
	return raw
}

func encodeSession(t *testing.T, v any) []byte {
	t.Helper()
	raw, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return raw
}

func importSession(t *testing.T, e *Engine, raw []byte) importReport {
	t.Helper()
	return commitImport(t, e, "", "json", raw)
}

func TestJSONSampleRoundTripAndLocalArchive(t *testing.T) {
	e := newEngine()
	r := importSession(t, e, append([]byte{0xef, 0xbb, 0xbf}, jsonExample(t)...))
	if r.Count != 7 || r.HTTP != 6 || r.Messages != 2 || r.Partial != 0 || r.Hosts != 3 ||
		r.Modified != 1 || r.Comments != 1 || r.MomentCount != 2 || r.Export == nil || !r.Export.IncludeBodies {
		t.Fatalf("wrong preview: %+v", r)
	}
	if marks := e.moments[r.Session]; len(marks) != 2 || marks[0].ID == "m1" || marks[0].Label != "查看库存" {
		t.Fatal("missing or reused markers")
	}
	rows := e.workingArchive(r.Session).Rows
	if len(rows) != r.Count {
		t.Fatal(len(rows))
	}
	for _, x := range rows {
		if x.Source != jsonSource || !x.ReadOnly || x.OriginalSource == "" || x.CanReplay || x.Ticket != "" || x.Partial {
			t.Fatalf("unsafe or lossy row: %+v", x.Summary)
		}
	}
	if rows[0].DNS.Type != "A" || len(rows[0].DNS.Answers) != 1 || !rows[1].HasParameters ||
		rows[1].Highlight != "purple" || len(rows[1].ScriptRuns) != 1 ||
		!bytes.Contains(rows[1].Response.Body, []byte(`"stock":12`)) ||
		!bytes.Contains(rows[1].Delivered.Body, []byte(`"stock":9`)) {
		t.Fatal("lost DNS, annotations or message versions")
	}
	if len(rows[3].Request.Body) != 67 || rows[3].Request.Body[66] != 12 || rows[3].Response.Body[66] != 9 ||
		rows[4].GRPCStatus != "7" || len(bodyPreview(rows[4].Response).Frames) != 2 ||
		rows[5].Application != "SSE" || rows[6].Messages[1].Outgoing || string(rows[6].Messages[1].Body) != `{"stock":9}` {
		t.Fatal("lost binary request or stream data")
	}
	if _, err := e.replay(rows[1], rows[1].Request); err == nil {
		t.Fatal("imported exchange was replayable")
	}
	root := persistWorkingSession(t, e, r.Session)
	cold := newEngine()
	list := diskCall(t, cold, command{Op: "recordList", Path: root})["Items"].([]recordingStatus)
	if len(list) != 1 || list[0].Source != jsonSource || list[0].OfflineTitle != "shop.example.test" || list[0].HostCount != r.Hosts {
		t.Fatal(list)
	}
	diskCall(t, cold, command{Op: "recordOpen", Path: root, Session: r.Session})
	if !slices.Equal(cold.moments[r.Session], e.moments[r.Session]) {
		t.Fatal("failed to reopen archive")
	}
	copy, err := cold.execute(command{Op: "archive", Session: r.Session}, nil)
	if err != nil {
		t.Fatal(err)
	}
	second := importSession(t, cold, encodeSession(t, copy))
	if second.Session == r.Session || second.Export != nil || len(cold.order) != 14 || cold.moments[second.Session][0].ID == e.moments[r.Session][0].ID {
		t.Fatal("legacy import clobbered a session", second)
	}
	again := cold.workingArchive(second.Session).Rows
	for i, a := range rows {
		b := again[i]
		if b.ID == a.ID || b.OriginalSource != a.OriginalSource || b.At != a.At || b.Source != jsonSource || b.ReadOnly != a.ReadOnly {
			t.Fatalf("re-import lost identity or original source at %d", i)
		}
	}
	_, h := exportFixture(t, cold, t.TempDir(), exportRequest{Session: second.Session, Format: "har", Bodies: true})
	if h.Count != 6 || h.Skipped != 1 || h.OmittedBodies != 1 {
		t.Fatal("unexpected HAR projection", h)
	}
}

func TestJSONUntrustedIDsTicketsAndReplays(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Rules: []Rule{{Action: "request", Enabled: true}}})
	defer e.switchMode(Config{Mode: "off"})
	live := e.record(flow{Protocol: "HTTPS/2", App: "original"}, e.session)
	live.Ticket = "local-ticket"
	e.put(live)
	parent := live
	parent.Source = "VPN"
	parent.ReadOnly = false
	parent.CanReplay = true
	parent.Scan = "pending"
	parent.Deadline = 54321
	parent.Method = "GET"
	parent.Path = "/data"
	parent.State = "等待响应"
	parent.Request = &Message{Method: "GET", URL: "https://example.test/data", Headers: http.Header{"Cookie": {"••••••"}}}
	parent.Sent = &Message{Method: "GET", URL: "https://example.test/rewritten", Body: []byte{255, 0}, Trailers: http.Header{"X-Tail": {"one", "two"}}}
	parent.Hits = []Hit{{ID: "old-rule", Name: "retained", Action: "response"}}
	parent.Findings = []finding{{Plugin: "test", issueSpec: issueSpec{ID: "i", Title: "An example"}}}
	child := e.record(flow{Protocol: "HTTPS/2", Source: "独立重放"}, e.session)
	child.Parent = parent.ID
	child.At = parent.At + 1
	child.State = "已完成"
	child.MessageCount = 2
	orphan := child
	orphan.ID = uid()
	orphan.Parent = "other-device"
	orphan.At++
	raw := encodeSession(t, archiveData{Version: 1, Rows: []Exchange{orphan, child, parent}})
	a := importSession(t, e, raw)
	b := importSession(t, e, raw)
	for _, r := range []importReport{a, b} {
		rows := e.workingArchive(r.Session).Rows
		x := rows[0]
		if x.ID == live.ID || r.Session == e.session || x.CanReplay || x.Ticket != "" || x.Deadline != 0 || x.Scan == "pending" ||
			x.State == "等待响应" || !x.Partial || !x.ReadOnly || x.OriginalSource != "VPN" || !rows[1].Partial {
			t.Fatal("live state retained", x.Summary)
		}
		if rows[1].Parent != x.ID || rows[2].Parent == "other-device" || rows[2].Parent == "" ||
			!bytes.Equal(x.Sent.Body, parent.Sent.Body) || len(x.Sent.Trailers["X-Tail"]) != 2 || len(x.Hits) != 1 || len(x.Findings) != 1 {
			t.Fatal("lost relationships or imported fields")
		}
	}
	if len(e.order) != 7 || e.rows[live.ID].Ticket != "local-ticket" || e.rows[live.ID].App != "original" ||
		len(e.pending) != 0 || len(e.passive.jobs) != 0 || e.captureDropped != 0 {
		t.Fatal("import interfered with live capture")
	}
}

func TestJSONConfirmationBindsFileAndEvictions(t *testing.T) {
	e := newEngine()
	for i := range rowLimit - 6 {
		x := e.record(flow{}, "old")
		if i == 0 {
			x.Ticket = "pinned"
		}
		e.put(x)
	}
	raw := jsonExample(t)
	r, err := e.testImport("", "json", raw, nil)
	if err != nil || r.Evictions != 1 {
		t.Fatal(err, r)
	}
	if _, err := e.testImport("", "json", raw, &importConfirmation{}); err == nil {
		t.Fatal("unconfirmed import")
	}
	changed := append(bytes.Clone(raw), ' ')
	if _, err := e.testImport("", "json", changed, &r.importConfirmation); err == nil {
		t.Fatal("changed file accepted")
	}
	victim := e.order[1]
	if err = e.annotate("old", victim, "red", "don't evict"); err != nil {
		t.Fatal(err)
	}
	if _, err := e.testImport("", "json", raw, &r.importConfirmation); err == nil || e.dropped != 0 || len(e.moments) != 0 {
		t.Fatal("stale eviction plan")
	}
	a := importSession(t, e, raw)
	if a.Evictions != 1 || len(e.order) != rowLimit || e.rows[e.order[0]].Ticket != "pinned" || e.dropped != 1 {
		t.Fatal("unexpected evictions", a)
	}
	if _, ok := e.rows[victim]; ok {
		t.Fatal("wrong row evicted")
	}
}

func TestJSONRejectsInvalidSessionsAtomically(t *testing.T) {
	e := newEngine()
	data := jsonExample(t)
	var f sessionFile
	if err := json.Unmarshal(data, &f); err != nil {
		t.Fatal(err)
	}
	row := f.Rows[0]
	cycle := slices.Clone(f.Rows[:3])
	cycle[0].Parent, cycle[1].Parent, cycle[2].Parent = cycle[1].ID, cycle[2].ID, cycle[1].ID
	invalid := [][]byte{
		nil, {0xff}, sampleHAR(t), []byte(`{"Version":1,"Rows":[]}`), []byte(`{"Version":1,"Rows":[{}]}`),
		bytes.Replace(data, []byte(`"Version": 1`), []byte(`"Version": 2`), 1),
		bytes.Replace(data, []byte(`"Version": 1`), []byte(`"Version":1,"Version":1`), 1),
		bytes.Replace(data, []byte("AxiomCap"), []byte("Other"), 1),
		bytes.Replace(data, []byte(`"Body": "`), []byte(`"Body": "!`), 1),
		append(bytes.Clone(data), '0'),
		[]byte(`{"Version":1,"Rows":[` + strings.Repeat("{},", 1025) + `{}]}`),
		encodeSession(t, archiveData{Version: 1, Rows: []Exchange{row, row}}),
		encodeSession(t, archiveData{Version: 1, Rows: cycle}),
		encodeSession(t, archiveData{Version: 1, Rows: make([]Exchange, rowLimit+1)}),
		encodeSession(t, archiveData{Version: 1, Rows: []Exchange{row}, Moments: []moment{{At: row.At, Label: "a\nb"}}}),
		encodeSession(t, archiveData{Version: 1, Rows: []Exchange{row}, Moments: make([]moment, maxMoments+1)}),
	}
	for _, change := range []func(*Exchange){
		func(x *Exchange) { x.ID = "" },
		func(x *Exchange) { x.Session = "different" },
		func(x *Exchange) { x.Parent = x.ID },
		func(x *Exchange) { x.Request = nil },
		func(x *Exchange) { x.Note = strings.Repeat("a", 17<<10) },
		func(x *Exchange) { x.Sent = &Message{Body: make([]byte, bodyLimit+1)} },
		func(x *Exchange) { x.Sent = &Message{Headers: http.Header{"X": {"a\nb"}}} },
		func(x *Exchange) { x.Messages = make([]StreamMessage, 65) },
		func(x *Exchange) { x.Highlight = "unknown" },
		func(x *Exchange) { x.Duration = -1 },
		func(x *Exchange) { x.UpstreamMs = lastTimestamp + 1 },
	} {
		last := f.Rows[1]
		change(&last)
		invalid = append(invalid, encodeSession(t, archiveData{Version: 1, Rows: []Exchange{row, last}}))
	}
	for i, raw := range invalid {
		if _, err := e.testImport("", "json", raw, nil); err == nil {
			t.Errorf("accepted invalid file %d", i)
		}
	}
	if len(e.rows) != 0 || len(e.moments) != 0 || e.rev != 1 {
		t.Fatal("mutated engine on rejected input")
	}
}

package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func jsonExample(t *testing.T) []byte {
	t.Helper()
	raw, err := os.ReadFile("../tools/netlab.axcap")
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

func importSession(t *testing.T, e *Engine, raw []byte) jsonReport {
	t.Helper()
	rev := e.rev
	p, err := e.execute(command{Op: "inspectJSON", Data: raw}, nil)
	if err != nil {
		t.Fatal(err)
	}
	preview := p.(jsonReport)
	if preview.Session != "" || preview.Digest == "" || preview.Bytes != len(raw) || len(preview.Moments) != 0 || e.rev != rev {
		t.Fatalf("preview mutated state or returned content: %+v", preview)
	}
	v, err := e.execute(command{Op: "importJSON", Data: raw, JSON: fileOptions{importConfirmation: preview.importConfirmation}}, nil)
	if err != nil {
		t.Fatal(err)
	}
	r := v.(jsonReport)
	if r.Session == "" || r.Count != preview.Count || r.Digest != preview.Digest || len(r.Moments) != preview.MomentCount {
		t.Fatalf("commit differs from preview: %+v", r)
	}
	return r
}

func TestJSONSampleRoundTripAndLocalArchive(t *testing.T) {
	e := newEngine()
	r := importSession(t, e, append([]byte{0xef, 0xbb, 0xbf}, jsonExample(t)...))
	if r.Count != 7 || r.HTTP != 6 || r.Messages != 2 || r.Partial != 0 || r.Hosts != 3 ||
		r.Modified != 1 || r.Comments != 1 || r.MomentCount != 2 || r.Export == nil || !r.Export.IncludeBodies {
		t.Fatalf("wrong preview: %+v", r)
	}
	if !slices.Equal(r.Moments, e.moments[r.Session]) || r.Moments[0].ID == "m1" || r.Moments[0].Label != "查看库存" {
		t.Fatal("missing or reused markers")
	}
	rows, err := e.testRows(command{Session: r.Session})
	if err != nil || len(rows) != r.Count {
		t.Fatal(err, len(rows))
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
	path := filepath.Join(t.TempDir(), "archive.json")
	value, err := e.execute(command{Op: "archive", Session: r.Session, Out: path}, nil)
	if err != nil || value.(archiveMeta).Source != jsonSource || value.(archiveMeta).OfflineTitle != "shop.example.test" {
		t.Fatal(value, err)
	}
	cold := newEngine()
	if _, err := cold.execute(command{Op: "open", Path: path}, nil); err != nil || !slices.Equal(cold.moments[r.Session], r.Moments) {
		t.Fatal("failed to reopen archive", err)
	}
	copy, err := cold.execute(command{Op: "archive", Session: r.Session}, nil)
	if err != nil {
		t.Fatal(err)
	}
	second := importSession(t, cold, encodeSession(t, copy))
	if second.Session == r.Session || second.Export != nil || len(cold.order) != 14 || second.Moments[0].ID == r.Moments[0].ID {
		t.Fatal("legacy import clobbered a session", second)
	}
	again, _ := cold.testRows(command{Session: second.Session})
	for i, a := range rows {
		b := again[i]
		if b.ID == a.ID || b.OriginalSource != a.OriginalSource || b.At != a.At || b.Source != jsonSource || b.ReadOnly != a.ReadOnly {
			t.Fatalf("re-import lost identity or original source at %d", i)
		}
	}
	_, h := makeHAR(t, cold, command{Session: second.Session, HAR: fileOptions{IncludeBodies: true}})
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
	for _, r := range []jsonReport{a, b} {
		rows, _ := e.testRows(command{Session: r.Session})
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
	r, err := e.importJSON(command{Op: "inspectJSON", Data: raw})
	if err != nil || r.Evictions != 1 {
		t.Fatal(err, r)
	}
	c := command{Op: "importJSON", Data: raw}
	if _, err := e.importJSON(c); err == nil {
		t.Fatal("unconfirmed import")
	}
	c.JSON.importConfirmation = r.importConfirmation
	c.Data = append(bytes.Clone(raw), ' ')
	if _, err := e.importJSON(c); err == nil {
		t.Fatal("changed file accepted")
	}
	c.Data = raw
	victim := e.order[1]
	if err = e.annotate("old", victim, "red", "don't evict"); err != nil {
		t.Fatal(err)
	}
	if _, err := e.importJSON(c); err == nil || e.dropped != 0 || len(e.moments) != 0 {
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
		func(x *Exchange) { x.Request = &Message{Body: make([]byte, bodyLimit+1)} },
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
		if _, err := e.importJSON(command{Op: "inspectJSON", Data: raw}); err == nil {
			t.Errorf("accepted invalid file %d", i)
		}
	}
	if len(e.rows) != 0 || len(e.moments) != 0 || e.rev != 1 {
		t.Fatal("mutated engine on rejected input")
	}
}

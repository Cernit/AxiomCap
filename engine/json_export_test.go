package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"slices"
	"strings"
	"testing"
)

func TestJSONExportPreservesHeadersWithOrWithoutOptionalContent(t *testing.T) {
	e := newEngine()
	s := importSession(t, e, jsonExample(t)).Session
	x := e.rows[e.order[1]]
	x.Request.Headers["Cookie"] = []string{"secret1", "secret2"}
	x.Request.Headers["Referer"] = []string{"https://shop.example.test/?secret3"}
	x.Request.Headers["Location"] = []string{"https://shop.example.test/items"}
	x.Request.URL = strings.Replace(x.Request.URL, "://", "://secret4@", 1)
	x.Delivered.Trailers = http.Header{"X-Api-Key": {"secret5"}}
	x.Sent = &Message{Method: "GET", URL: "https://shop.example.test/?secret6", Body: []byte("secret7"),
		Headers: http.Header{"X-Csrf-Token": {"secret8"}}}
	e.put(x)
	before := e.workingArchive(s)
	root := persistWorkingSession(t, e, s)
	original := encodeSession(t, before)
	raw, report := exportFixture(t, e, root, exportRequest{Session: s, Format: "json"})
	if report.Count != 7 || report.Marks != 2 || report.Comments != 1 || report.Partial != 7 {
		t.Fatal("wrong export summary", report)
	}
	for _, omitted := range []string{"MaskedHeaders", "secret6", "c2VjcmV0Nw==", "run=before", "查看库存", "改写前 Lime", "192.0.2.42", `"Messages":`} {
		if bytes.Contains(raw, []byte(omitted)) {
			t.Errorf("copy contains unchecked field %q", omitted)
		}
	}
	if !bytes.Contains(raw, []byte("https://shop.example.test/items")) {
		t.Fatal("lost unrelated redirect")
	}
	cold := newEngine()
	replay := importSession(t, cold, raw)
	restored := cold.rows[cold.order[1]]
	if replay.Export == nil || replay.Export.MaskedHeaders || replay.Export.IncludeBodies || replay.Partial != 7 ||
		!slices.Equal(restored.Request.Headers["Cookie"], []string{"secret1", "secret2"}) ||
		restored.Request.Headers.Get("Referer") != "https://shop.example.test/?secret3" || !strings.Contains(restored.Request.URL, "secret4@") ||
		restored.Sent.Headers.Get("X-Csrf-Token") != "secret8" || restored.Sent.Body != nil || !restored.Sent.Partial ||
		restored.Delivered.Trailers.Get("X-Api-Key") != "secret5" || !restored.ReadOnly || len(cold.moments[replay.Session]) != 0 {
		t.Fatal("unexpected content after import")
	}
	full := exportRequest{Session: s, Format: "json", Query: true, Comments: true, Bodies: true}
	exported, fullReport := exportFixture(t, e, root, full)
	var file sessionFile
	if err := json.Unmarshal(exported, &file); err != nil || file.Format != "AxiomCap" || file.Version != 1 || file.Export.MaskedHeaders ||
		fullReport.Partial != 0 || fullReport.Marks != 2 || !bytes.Equal(encodeSession(t, file.archiveData), original) {
		t.Fatal("full export changed the archived messages or metadata", err)
	}
	fullImport := importSession(t, cold, exported)
	if fullImport.Messages != 2 || fullImport.Modified != 1 || fullImport.Comments != 1 || fullImport.MomentCount != 2 || fullImport.Partial != 0 {
		t.Fatal(fullImport)
	}
	after := e.workingArchive(s)
	if !bytes.Equal(encodeSession(t, after), original) {
		t.Fatal("modified the source session")
	}
}

func TestJSONExportScopeAndDigest(t *testing.T) {
	e := newEngine()
	r := importSession(t, e, jsonExample(t))
	id := e.order[1]
	disk, memory := persistWorkingSession(t, e, r.Session), t.TempDir()
	q := exportRequest{Session: r.Session, Format: "json", Comments: true, IDs: []string{id}}
	raw, preview := exportFixture(t, e, memory, q)
	if preview.Count != 1 || preview.Marks != 0 || preview.Comments != 1 || bytes.Contains(raw, []byte("查看库存")) {
		t.Fatal("selection leaked markers", preview)
	}
	c := phoneExport(t, memory, "selection", q)
	c.Op = "sessionExport"
	if _, err := e.execute(c, nil); err == nil {
		t.Fatal("exported without confirmation")
	}
	stale, _ := reviewPhoneExport(t, e, phoneExport(t, memory, "selection", q))
	if err := e.annotate(r.Session, id, "red", "new note"); err != nil {
		t.Fatal(err)
	}
	assertStaleExport(t, e, stale)
	saved, _ := exportFixture(t, e, disk, q)
	if !bytes.Equal(raw, saved) {
		t.Fatal("saved version no longer matches")
	}
	q.Session = "different"
	if _, err := e.execute(phoneExport(t, disk, "selection", q), nil); err == nil {
		t.Fatal("exported an unrelated archive")
	}
	data, p := exportFixture(t, e, memory, exportRequest{Session: r.Session, Format: "json", Comments: true})
	if p.Marks != 0 || bytes.Contains(data, []byte("查看库存")) || !bytes.Contains(data, []byte("new note")) {
		t.Fatal("partial view exposed session markers")
	}
}

func TestJSONConnectionOnlySessionPreservesMQTT(t *testing.T) {
	e := newEngine()
	x := e.record(flow{Protocol: "TCP", Application: "MQTT", Source: "VPN", Host: "mqtt.example.test", Port: 1883}, "mqtt")
	x.State = "连接结束"
	x.Messages = []StreamMessage{{At: x.At, Kind: "PUBLISH", Topic: "demo/stock", Size: 3, Body: []byte{0, 255, 9}}}
	x.MessageCount = 1
	e.put(x)
	if _, err := e.execute(phoneExport(t, t.TempDir(), "selection", exportRequest{Session: x.Session, Format: "har", All: true}), nil); err == nil {
		t.Fatal("connection exported as HTTP")
	}
	for _, include := range []bool{false, true} {
		file, preview := exportFixture(t, e, t.TempDir(), exportRequest{Session: x.Session, Format: "json", Bodies: include})
		if preview.Count != 1 || bytes.Contains(file, []byte("demo/stock")) != include {
			t.Fatal("unexpected topic disclosure")
		}
		cold := newEngine()
		report := importSession(t, cold, file)
		row := cold.rows[cold.order[0]]
		if report.HTTP != 0 || row.Application != "MQTT" || row.OriginalSource != "VPN" || row.MessageCount != 1 || row.Partial == include {
			t.Fatal("incorrect connection metadata", row.Summary)
		}
		if include {
			if report.Messages != 1 || row.Messages[0].Topic != "demo/stock" || !bytes.Equal(row.Messages[0].Body, x.Messages[0].Body) {
				t.Fatal("lost MQTT payload")
			}
		} else if report.Messages != 0 || len(row.Messages) != 0 {
			t.Fatal("unchecked messages exported")
		}
	}
}

func TestLegacyJSONReportsMissingHeaderValues(t *testing.T) {
	var file sessionFile
	if err := json.Unmarshal(jsonExample(t), &file); err != nil {
		t.Fatal(err)
	}
	file.Export.MaskedHeaders = true
	file.Rows[1].Request.Headers.Set("Cookie", "••••••")
	engine := newEngine()
	report := importSession(t, engine, encodeSession(t, file))
	if !report.Export.MaskedHeaders || engine.rows[engine.order[1]].Request.Headers.Get("Cookie") != "••••••" {
		t.Fatal("legacy metadata or stored value lost")
	}
}

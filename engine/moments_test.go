package main

import (
	"encoding/json"
	"path/filepath"
	"strings"
	"testing"
)

func TestCaptureMomentsArchiveAndRange(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	e.switchMode(Config{Mode: "debug", Recording: o})
	id := e.session
	if _, err := e.markMoment("other", "test"); err == nil {
		t.Fatal("stale marker")
	}
	if _, err := e.markMoment(id, strings.Repeat("x", 61)); err == nil {
		t.Fatal("unbounded label")
	}
	mark, err := e.markMoment(id, "  点击登录  ")
	if err != nil || mark.Label != "点击登录" {
		t.Fatal(mark, err)
	}
	for i := -1; i <= 1; i++ {
		x := e.record(flow{Host: "api.example"}, id)
		x.At = mark.At + int64(i)
		x.Method, x.State = "GET", "已完成"
		x.Request = &Message{Method: "GET", URL: "https://api.example/test"}
		e.put(x)
	}
	snap, err := e.execute(command{Op: "captureView", Session: id}, nil)
	if err != nil || len(snap.(map[string]any)["IDs"].([]string)) != 3 {
		t.Fatal(snap, err)
	}
	if m, err := e.markMoment(id, ""); err != nil || m.Label != "标记 2" {
		t.Fatal(m, err)
	}
	status := stopDisk(t, e)
	if status.Count != 3 || len(e.rows) != 3 {
		t.Fatal(status)
	}
	if _, err := e.markMoment(id, ""); err == nil {
		t.Fatal("idle recorded marker")
	}
	page := diskCall(t, e, command{Op: "recordPage", Session: id, Path: o.Dir, Data: o.Key, Since: mark.At, Until: mark.At + 1})
	marks := page["Moments"].([]moment)
	if len(marks) != 2 || marks[0] != mark || page["Matches"] != 1 || page["Rows"].([]diskIndex)[0].At != mark.At {
		t.Fatal(page)
	}
	file := filepath.Join(t.TempDir(), "session.json")
	if _, err := e.execute(command{Op: "archive", Session: id, Out: file}, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := e.execute(command{Op: "delete", Session: id}, nil); err != nil || len(e.moments) != 0 {
		t.Fatal(err, len(e.moments))
	}
	if _, err := e.execute(command{Op: "open", Path: file}, nil); err != nil || len(e.moments[id]) != 2 {
		t.Fatal(err, e.moments)
	}
	data, err := e.execute(command{Op: "archive", Session: id}, nil)
	b, _ := json.Marshal(data)
	var a archiveData
	if err != nil || json.Unmarshal(b, &a) != nil || len(a.Rows) != 3 || len(a.Moments) != 2 || a.Moments[0] != mark {
		t.Fatal(err, string(b))
	}
	// Old formats remain readable without changing the version.
	if err := writeArchiveFile(file, a.Rows); err != nil {
		t.Fatal(err)
	}
	fresh := newEngine()
	if _, err := fresh.execute(command{Op: "open", Path: file}, nil); err != nil || len(fresh.rows) != 3 || len(fresh.moments) != 0 {
		t.Fatal(err)
	}
}

func TestCaptureMomentsBoundedAndIsolated(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "guard"})
	if _, err := e.markMoment(e.session, "guard"); err == nil {
		t.Fatal("captured guard")
	}
	e.switchMode(Config{Mode: "debug"})
	for range maxMoments {
		if _, err := e.markMoment(e.session, ""); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := e.markMoment(e.session, ""); err == nil {
		t.Fatal("missing marker limit")
	}
	e.switchMode(Config{Mode: "debug"})
	if len(e.moments) != 0 {
		t.Fatal("empty session kept markers")
	}
	if _, err := e.markMoment(e.session, ""); err != nil {
		t.Fatal(err)
	}
	e.put(e.record(flow{}, e.session))
	e.switchMode(Config{Mode: "debug"})
	for range rowLimit {
		e.put(e.record(flow{}, e.session))
	}
	if len(e.moments) != 0 {
		t.Fatal("old session retained markers")
	}
}

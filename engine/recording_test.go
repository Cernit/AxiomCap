package main

import (
	"bytes"
	"crypto/rand"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
	"testing"
	"time"
)

func diskTestOptions(t *testing.T) *recordingOptions {
	t.Helper()
	o := &recordingOptions{Dir: t.TempDir(), Key: make([]byte, 32), BudgetMiB: 16, BodyKiB: 1024}
	if _, err := rand.Read(o.Key); err != nil {
		t.Fatal(err)
	}
	return o
}

func stopDisk(t *testing.T, e *Engine) recordingStatus {
	t.Helper()
	r := e.lastRecorder
	e.switchMode(Config{Mode: "off"})
	select {
	case <-r.done:
	case <-time.After(10 * time.Second):
		t.Fatal("disk writer did not drain")
	}
	m := r.state()
	if m.Issue != "" || m.Closing || m.Ended == 0 || m.Missed != 0 || m.BodyMisses != 0 {
		t.Fatal(m)
	}
	return m
}

func diskCall(t *testing.T, e *Engine, c command) map[string]any {
	t.Helper()
	v, err := e.recordCommand(c)
	if err != nil {
		t.Fatal(c.Op, err)
	}
	return v.(map[string]any)
}

func TestRecordingSurvivesEvictionAndRestart(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: o})
	c := command{Op: "recordPage", Path: o.Dir, Data: o.Key, Session: e.session}
	if _, err := e.recordCommand(c); err == nil {
		t.Fatal("opened live recording")
	}
	var firstID string
	for i := 0; i < 1200; i++ {
		x := e.record(flow{App: "example.application", Host: "private.test", Protocol: "HTTPS/2"}, e.session)
		x.Method, x.State, x.Path, x.Code = "GET", "已完成", fmt.Sprintf("/endpoint/%d?token=never-in-index", i), 200
		x.Request = &Message{URL: "https://private.test" + x.Path, Method: x.Method, Headers: http.Header{"Cookie": {"secret-cookie"}}}
		e.put(x)
		if i == 0 {
			firstID = x.ID
			if err := e.annotate(e.session, x.ID, "red", "my private note"); err != nil {
				t.Fatal(err)
			}
		}
	}
	m := stopDisk(t, e)
	if len(e.rows) != rowLimit || e.captureDropped != 700 || m.Count != 1200 {
		t.Fatal(len(e.rows), e.captureDropped, m)
	}
	dir := filepath.Join(o.Dir, m.ID)
	for _, name := range []string{"traffic", "info"} {
		b, err := os.ReadFile(filepath.Join(dir, name))
		if err != nil {
			t.Fatal(err)
		}
		for _, s := range []string{"example.application", "private.test", "secret-cookie", "never-in-index", "my private note"} {
			if bytes.Contains(b, []byte(s)) {
				t.Fatal("plaintext", name)
			}
		}
	}
	fresh := newEngine()
	p := diskCall(t, fresh, c)
	if p["Count"] != 1200 || len(p["Rows"].([]diskIndex)) != recordingPageSize {
		t.Fatal(p["Count"])
	}
	c.Rev = 1120
	earliest := diskCall(t, fresh, c)["Rows"].([]diskIndex)
	last := earliest[len(earliest)-1]
	if last.ID != firstID || last.Path != "/endpoint/0" || !last.Marked {
		t.Fatal(last)
	}
	c.Rev, c.Action = 0, "marked"
	page := diskCall(t, fresh, c)
	if page["Matches"] != 1 || len(page["Rows"].([]diskIndex)) != 1 {
		t.Fatal("mark lost")
	}
	c.Action, c.Token, c.Rev = "http", "endpoint", recordingPageSize
	next := diskCall(t, fresh, c)
	if next["Matches"] != 1200 || len(next["Rows"].([]diskIndex)) != recordingPageSize {
		t.Fatal("filtered paging")
	}
	c.Data = make([]byte, 32)
	if _, err := fresh.recordCommand(c); err == nil {
		t.Fatal("wrong key accepted on cached page")
	}
	c.Data, c.Token = o.Key, ""
	c.Op, c.Rev, c.ID = "recordDetail", last.Offset, last.ID
	x := diskCall(t, fresh, c)["Row"].(Exchange)
	if x.Request.Headers.Get("Cookie") != "secret-cookie" || x.Comment != "my private note" {
		t.Fatal(x)
	}
	c.Data = make([]byte, 32)
	if _, err := fresh.recordCommand(c); err == nil {
		t.Fatal("decrypted with wrong key")
	}
	c.Data = o.Key
	c.Op = "recordList"
	if list := diskCall(t, fresh, c)["Items"].([]recordingStatus); len(list) != 1 || list[0].Count != 1200 {
		t.Fatal(list)
	}
	traffic := filepath.Join(dir, "traffic")
	stat, _ := os.Stat(traffic)
	if err := os.Truncate(traffic, stat.Size()-11); err != nil {
		t.Fatal(err)
	}
	c.Op, c.Rev, c.Action = "recordPage", 0, ""
	recovered := diskCall(t, fresh, c)
	if recovered["Count"] != 1199 || recovered["Partial"] != true {
		t.Fatal("torn final frame recovery", recovered["Count"])
	}
	c.Op = "recordDelete"
	if _, err := fresh.recordCommand(c); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(dir); !os.IsNotExist(err) {
		t.Fatal("not deleted")
	}
	c.Session = "../"
	if _, err := fresh.recordCommand(c); err == nil {
		t.Fatal("traversal")
	}
}

func TestRecordingBigBodiesForwardAndExport(t *testing.T) {
	for _, size := range []int{bodyLimit + 1, 265123, 1100000} {
		t.Run(fmt.Sprint(size), func(t *testing.T) {
			e := newEngine()
			o := diskTestOptions(t)
			e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: o})
			data := make([]byte, size)
			rand.Read(data)
			origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				b, _ := io.ReadAll(r.Body)
				if !bytes.Equal(data, b) {
					t.Error("upload changed")
				}
				w.Write(b)
			}))
			defer origin.Close()
			front := httptest.NewServer(e.handler(flow{App: "probe", Host: "api.test"}, origin.Listener.Addr().String(), false, e.session))
			defer front.Close()
			resp, err := front.Client().Post(front.URL+"/data", "application/octet-stream", bytes.NewReader(data))
			if err != nil {
				t.Fatal(err)
			}
			b, err := io.ReadAll(resp.Body)
			resp.Body.Close()
			if err != nil || !bytes.Equal(data, b) {
				t.Fatal("forwarding changed", err)
			}
			x := waitFor(t, e, func(x Exchange) bool { return x.State == "已完成" })
			if x.CanReplay || len(x.Request.Body) != bodyLimit || len(x.Response.Body) != bodyLimit {
				t.Fatal("memory budget exceeded")
			}
			m := stopDisk(t, e)
			read := newEngine()
			c := command{Op: "recordPage", Path: o.Dir, Data: o.Key, Session: m.ID}
			index := diskCall(t, read, c)["Rows"].([]diskIndex)
			if len(index) != 1 || !index[0].Large {
				t.Fatal(index)
			}
			c.Op, c.ID, c.Rev = "recordDetail", index[0].ID, index[0].Offset
			detail := diskCall(t, read, c)
			available := min(len(data), o.BodyKiB<<10)
			for _, side := range []string{"req", "res"} {
				if detail["Stored"].(map[string]int)[side] != available {
					t.Fatal(side, detail["Stored"], available)
				}
				c.Op, c.Action = "recordSlice", side
				for _, offset := range []int{0, bodyLimit - 7, bodyLimit, min(available, bodyLimit*2+17), available - 1, available} {
					c.Offset = offset
					slice := diskCall(t, read, c)
					if slice["Bytes"] != available || !bytes.Equal(slice["Data"].([]byte), data[c.Offset:min(available, c.Offset+bodyLimit)]) {
						t.Fatal("wrong page", side, offset, slice["Bytes"])
					}
				}
				file := filepath.Join(t.TempDir(), "body")
				fd, err := os.Create(file)
				if err != nil {
					t.Fatal(err)
				}
				c.Op = "recordExport"
				c.FD, err = syscall.Dup(int(fd.Fd()))
				if err != nil {
					t.Fatal(err)
				}
				if _, err := read.recordCommand(c); err != nil {
					t.Fatal(err)
				}
				fd.Close()
				saved, err := os.ReadFile(file)
				if err != nil || !bytes.Equal(saved, data[:available]) {
					t.Fatalf("wrong %s export %d/%d", side, len(saved), available)
				}
			}
			damaged := filepath.Join(o.Dir, m.ID, x.ID+".res")
			if err := os.WriteFile(damaged, []byte{0, 0, 0, 9}, 0600); err != nil {
				t.Fatal(err)
			}
			c.Op = "recordDetail"
			if diskCall(t, read, c)["Damaged"] != true {
				t.Fatal("tampering not detected")
			}
		})
	}
}

func TestRecordingFlushesChecksAndPreservesHistory(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	pluginCall(t, e, installTestPlugin(t, e, bundled(t, "passive")))
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: o})
	for range 45 {
		x := e.record(flow{Host: "test.example"}, e.session)
		x.Method, x.Path, x.State = "GET", "/p?api_key=private", "已完成"
		x.Request = &Message{Method: x.Method, URL: "https://test.example" + x.Path}
		e.put(x)
	}
	m := stopDisk(t, e)
	c := command{Op: "recordPage", Session: m.ID, Path: o.Dir, Data: o.Key, Action: "issues"}
	page := diskCall(t, e, c)
	if page["Matches"] != 45 {
		t.Fatal(page["Matches"], m)
	}
	for _, i := range page["Rows"].([]diskIndex) {
		c.Op, c.ID, c.Rev = "recordDetail", i.ID, i.Offset
		x := diskCall(t, e, c)["Row"].(Exchange)
		if x.Scan != "done" || !slices.Equal(fieldIDs(x), []string{"querySecret"}) {
			t.Fatal(x.Scan, x.Findings)
		}
	}
}

func TestRecordingQuotaAndGuard(t *testing.T) {
	o := diskTestOptions(t)
	e := newEngine()
	e.switchMode(Config{Mode: "guard", Recording: o})
	if len(e.recordings) != 0 {
		t.Fatal("guard retained traffic")
	}
	e.switchMode(Config{Mode: "debug", Recording: o})
	if raw, _ := json.Marshal(e.cfg); strings.Contains(string(raw), o.Dir) {
		t.Fatal("leaked settings")
	}
	r := e.lastRecorder
	for n := 0; n < 220; n++ {
		x := e.record(flow{App: "probe"}, e.session)
		x.State = "已完成"
		x.Response = &Message{Body: make([]byte, bodyLimit)}
		e.put(x)
	}
	e.switchMode(Config{Mode: "off"})
	<-r.done
	m := r.state()
	if m.Issue != errRecordFull.Error() || m.Bytes > m.Limit || m.Count >= 220 || m.Missed == 0 {
		t.Fatal(m)
	}
}

func TestRecordingPassiveBurstSurvivesEviction(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	pluginCall(t, e, installTestPlugin(t, e, bundled(t, "passive")))
	e.switchMode(Config{Mode: "debug", Recording: o})
	// Force the worker to start after the first 12 rows have been evicted,
	// and force an additional burst beyond its bounded backlog.
	e.mu.Lock()
	for range maxScanQueue + 40 {
		x := e.record(flow{Host: "app.example"}, e.session)
		x.Method, x.Path, x.State = "GET", "/p?token=fixture", "已完成"
		x.Request = &Message{Method: x.Method, URL: "https://app.example" + x.Path}
		e.putLocked(x)
	}
	e.mu.Unlock()
	m := stopDisk(t, e)
	if m.Unchecked != 40 || m.Flagged != maxScanQueue || m.Count != maxScanQueue+40 || m.Missed != 0 {
		t.Fatal(m)
	}
	c := command{Op: "recordPage", Session: m.ID, Path: o.Dir, Data: o.Key, Action: "issues"}
	if n := diskCall(t, e, c)["Matches"]; n != maxScanQueue {
		t.Fatal(n)
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if len(e.rows) != rowLimit || len(e.passive.detached) != 0 || e.passive.retained != 0 {
		t.Fatal("retained detached rows")
	}
}

func TestRecordingDeleteInMemoryWhileClosing(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	pluginCall(t, e, installTestPlugin(t, e, bundled(t, "passive")))
	e.switchMode(Config{Mode: "debug", Recording: o})
	r := e.lastRecorder
	// Start the worker by hand after deletion to cover the stop/drain gap
	// without relying on the scheduler or a slow JS callback.
	e.passive.running = true
	x := e.record(flow{Host: "test.example"}, e.session)
	x.Method, x.Path, x.State = "GET", "/p?api_key=test", "已完成"
	x.Request = &Message{Method: x.Method, URL: "https://test.example" + x.Path}
	e.put(x)
	e.switchMode(Config{Mode: "off"})
	if _, err := e.recheck(x.Session); err == nil {
		t.Fatal("manual recheck overtook finalization")
	}
	if _, err := e.execute(command{Op: "delete", Session: x.Session}, nil); err != nil {
		t.Fatal(err)
	}
	e.runChecks()
	<-r.done
	if m := r.state(); m.Flagged != 1 || m.Unchecked != 0 || m.Count != 1 || m.Missed != 0 {
		t.Fatal(m)
	}
	if len(e.rows) != 0 || len(e.passive.detached) != 0 || e.passive.retained != 0 {
		t.Fatal("leaked deleted rows")
	}
}

func TestRecordingLostMetadataAndEmptyPage(t *testing.T) {
	for _, withRow := range []bool{false, true} {
		e := newEngine()
		o := diskTestOptions(t)
		e.switchMode(Config{Mode: "debug", Recording: o})
		if withRow {
			x := e.record(flow{Host: "api.example"}, e.session)
			x.State = "已完成"
			e.put(x)
		}
		m := stopDisk(t, e)
		c := command{Op: "recordPage", Session: m.ID, Path: o.Dir, Data: make([]byte, 32), Token: "no match"}
		if _, err := e.recordCommand(c); err == nil {
			t.Fatal("accepted wrong key")
		}
		c.Data = o.Key
		if page := diskCall(t, e, c); page["Matches"] != 0 || page["Partial"] != false {
			t.Fatal(page)
		}
		if err := os.Remove(filepath.Join(o.Dir, m.ID, "info")); err != nil {
			t.Fatal(err)
		}
		if withRow {
			if page := diskCall(t, e, c); page["Matches"] != 0 || page["Count"] != 1 || page["Partial"] != true {
				t.Fatal(page)
			}
		} else if _, err := e.recordCommand(c); err == nil {
			t.Fatal("accepted empty unauthenticated file")
		}
	}
}

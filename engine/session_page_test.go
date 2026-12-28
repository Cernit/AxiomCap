package main

import (
	"bytes"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"hash/crc32"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/query"
)

type listFixture struct {
	*Engine
	root, id string
	t        *testing.T
}

func newListFixture(t *testing.T) listFixture {
	t.Helper()
	root := t.TempDir()
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: &recordingOptions{Dir: root, BudgetMiB: 1024, BodyKiB: 8192}})
	f := listFixture{e, root, e.session, t}
	t.Cleanup(func() {
		if e.cfg.Mode == "debug" {
			stopDisk(t, e)
		}
	})
	return f
}

func (f listFixture) insert(i int) Exchange {
	x := f.record(flow{App: "test.app", Host: "example.test", Protocol: "HTTP/2", Source: "本地 VPN"}, f.id)
	x.Method, x.State, x.Code = "GET", "已完成", 200
	if i%17 == 0 {
		x.Code = 503
	}
	x.Path = fmt.Sprintf("/list/%d", i)
	x.At, x.Duration, x.Size = int64(i/3+100), int64(i%31), int64(i%131)
	x.Request = &Message{URL: "https://example.test" + x.Path, Method: "GET"}
	x.Response = &Message{Code: x.Code, Body: []byte(fmt.Sprintf("body-%d-", i)), Size: 10}
	f.put(x)
	return x
}

func (f listFixture) run(op string, q listQuery) listPage {
	f.t.Helper()
	raw, err := json.Marshal(q)
	if err != nil {
		f.t.Fatal(err)
	}
	v, err := f.execute(command{Op: op, Session: f.id, Path: f.root, Read: raw}, nil)
	if err != nil {
		f.t.Fatal(err)
	}
	return v.(listPage)
}

func (f listFixture) page(q listQuery) listPage {
	f.t.Helper()
	for range 1000 {
		p := f.run("sessionPage", q)
		if !p.More {
			return p
		}
	}
	f.t.Fatal("query never completed")
	return listPage{}
}

func (f listFixture) detail(id string) Exchange {
	f.t.Helper()
	v, err := f.execute(command{Op: "sessionDetail", Path: f.root, Session: f.id, ID: id}, nil)
	if err != nil {
		f.t.Fatal(err)
	}
	data, _ := json.Marshal(v)
	var x Exchange
	if err := json.Unmarshal(data, &x); err != nil {
		f.t.Fatal(err)
	}
	return x
}

func TestSessionPageCaptureSortAndAnchors(t *testing.T) {
	f := newListFixture(t)
	var rows []Exchange
	for i := range 1300 {
		rows = append(rows, f.insert(i))
	}
	if len(f.rows) != 500 {
		t.Fatal(len(f.rows))
	}
	rev, evicted := f.rev, f.captureDropped
	q := listQuery{Limit: 80, Focus: 612}
	p := f.page(q)
	if p.Total != 1300 || p.Matched != 1300 || p.Failures != 77 || p.Unreadable != 0 || p.Rows[p.Focus-p.Start].ID != rows[687].ID {
		t.Fatal(p.Total, p.Matched, p.Failures, p.Unreadable, p.Rows[0].Path)
	}
	if _, err := f.localReader(f.root).openRecording(t.Context(), f.id); err != errReadActive {
		t.Fatal(err)
	}
	if x := f.detail(rows[0].ID); x.Path != "/list/0" || !bytes.Equal(x.Response.Body, rows[0].Response.Body) {
		t.Fatal("wrong detail")
	}
	for _, order := range []string{"newest", "oldest", "duration", "size"} {
		filter := query.Filter{Order: order}
		keys := make([]query.Key, len(rows))
		positions := make([]uint32, len(keys))
		for i, x := range rows {
			r := query.Row(x.queryFacts())
			keys[i] = filter.Key(&r)
			positions[i] = uint32(i)
		}
		filter.Sort(positions, keys)
		for _, focus := range []int{0, 79, 430, 777, 1299} {
			result := f.page(listQuery{Filter: filter, Focus: focus, Limit: 80})
			if result.Focus != focus || result.Matched != len(rows) || len(result.Rows) != 80 {
				t.Fatal(order, focus, result.Matched)
			}
			for i, x := range result.Rows {
				if x.ID != rows[positions[result.Start+i]].ID {
					t.Fatal(order, focus, i, x.Path)
				}
			}
		}
	}
	if f.captureDropped != evicted || f.rev != rev || len(f.rows) != 500 {
		t.Fatal("reading history disturbed active capture")
	}
	q.Anchor = rows[687].ID
	for i := 1300; i < 1900; i++ {
		f.insert(i)
	}
	next := f.page(q)
	if next.Focus != 1212 || next.Rows[next.Focus-next.Start].ID != q.Anchor {
		t.Fatal("anchor moved", next.Focus)
	}
	q.Through = p.Through
	if frozen := f.page(q); frozen.Total != 1300 || frozen.Matched != 1300 || frozen.Focus != 612 {
		t.Fatal("frozen view changed", frozen.Total, frozen.Matched, frozen.Focus)
	}
	stopDisk(t, f.Engine)
	f.Engine = newEngine()
	if x := f.page(listQuery{Filter: query.Filter{Order: "oldest"}, Limit: 10}); x.Total != 1900 || x.Rows[0].ID != rows[0].ID {
		t.Fatal("restart", x.Total)
	}
	if len(f.rows) != 0 || f.rev != 1 {
		t.Fatal("cold paging loaded working set")
	}
}

func TestSessionPageSearchAndUpdates(t *testing.T) {
	f := newListFixture(t)
	first := f.insert(0)
	for i := 1; i < 1250; i++ {
		f.insert(i)
	}
	q := listQuery{Limit: 60, Filter: query.Filter{Text: &query.TextQuery{Scope: "responseBody", Term: "body-0-"}}}
	a := f.run("sessionPage", q)
	if !a.More || a.Scanned == 0 {
		t.Fatal("missing bounded progress", a.Scanned, a.Total)
	}
	for _, filter := range []query.Filter{q.Filter, {Query: "body-0-", Inline: true, Order: "oldest"}, {Query: "/list/0", Category: "failures"}} {
		b := f.page(listQuery{Limit: 60, Filter: filter})
		if b.Total != 1250 || b.Matched != 1 || b.Rows[0].ID != first.ID || filter.Query != "/list/0" && b.Rows[0].Excerpt == nil {
			t.Fatal(filter, b.Total, b.Matched)
		}
	}
	first.State = "已完成"
	first.Response = &Message{Code: 200, Body: []byte("late final result"), Size: 17}
	first.Code = 200
	f.updateCapture(first)
	p := f.page(q)
	if p.Matched != 0 || p.Total != 1250 || p.Failures != 73 {
		t.Fatal("stale search", p.Matched, p.Failures, p.Total)
	}
	q.Filter.Text.Term = "late final result"
	b := f.page(q)
	if b.Matched != 1 || b.Rows[0].ID != first.ID {
		t.Fatal("missed late update", b.Matched)
	}
	if m := stopDisk(t, f.Engine); m.Count != 1250 {
		t.Fatal(m)
	}
	if r := f.page(q); r.Matched != 1 || r.Rows[0].ID != first.ID {
		t.Fatal("history differs", r.Matched)
	}
	if _, err := f.execute(command{Op: "sessionDetail", Session: uid(), Path: f.root, ID: first.ID}, nil); err == nil {
		t.Fatal("cross-session detail")
	}
}

func TestSessionPageLateResponseKeepsTiesAfterRestart(t *testing.T) {
	f := newListFixture(t)
	// insert groups three requests into each millisecond. A callback
	// holds a copy made before the engine assigned the original serial.
	first, middle, last := f.insert(0), f.insert(1), f.insert(2)
	for i := 3; i < 640; i++ {
		f.insert(i)
	}
	q := listQuery{Filter: query.Filter{Order: "oldest"}, Limit: 3}
	check := func() {
		t.Helper()
		page := f.page(q)
		if len(page.Rows) != 3 || page.Rows[0].ID != first.ID || page.Rows[1].ID != middle.ID || page.Rows[2].ID != last.ID {
			t.Fatal("late response changed the order of equal timestamps")
		}
	}
	check()
	middle.Duration = 4200
	f.updateCapture(middle)
	check()
	stopDisk(t, f.Engine)
	f.Engine = newEngine()
	check()
}

func TestSessionPageLargeCapture(t *testing.T) {
	if os.Getenv("AXIOM_LARGE_SESSION") == "" {
		t.Skip("set AXIOM_LARGE_SESSION=1 for a 100,000-record recording")
	}
	f := newListFixture(t)
	var first string
	q := listQuery{Filter: query.Filter{Order: "oldest"}, Limit: 80}
	for i := range 100000 {
		if i%64 == 0 {
			for len(f.lastRecorder.queue) > 1024 {
				time.Sleep(time.Millisecond)
			}
		}
		x := f.insert(i)
		if i == 0 {
			first = x.ID
		}
		if (i+1)%10000 == 0 {
			start := time.Now()
			p := f.page(q)
			elapsed := time.Since(start)
			if p.Total != i+1 || p.Matched != i+1 || p.Rows[0].ID != first || p.Unreadable > 0 || len(f.rows) != rowLimit {
				t.Fatal(i, p.Total, p.Matched, p.Unreadable)
			}
			if f.detail(first).Path != "/list/0" {
				t.Fatal("lost first request")
			}
			var m runtime.MemStats
			runtime.GC()
			runtime.ReadMemStats(&m)
			t.Logf("%d rows, live page %s, Go heap after GC %.1f MiB", p.Total, elapsed, float64(m.HeapAlloc)/(1<<20))
		}
	}
	start := time.Now()
	p := f.page(listQuery{Filter: query.Filter{Query: "body-0-", Inline: true}, Limit: 80})
	if p.Matched != 1 || p.Rows[0].ID != first {
		t.Fatal("full search", p.Matched)
	}
	t.Log("search", time.Since(start))
	if m := stopDisk(t, f.Engine); m.Count != 100000 || m.Missed != 0 {
		t.Fatal(m)
	}
	f.Engine = newEngine()
	start = time.Now()
	cold := f.page(q)
	t.Log("cold open", time.Since(start))
	if cold.Matched != 100000 || cold.Rows[0].ID != first {
		t.Fatal(cold.Matched)
	}
	var samples []time.Duration
	for i := 0; i < 100; i++ {
		q.Focus = i * 1000
		start = time.Now()
		p = f.page(q)
		samples = append(samples, time.Since(start))
		if p.Rows[p.Focus-p.Start].Path != fmt.Sprintf("/list/%d", q.Focus) {
			t.Fatal("bad page", q.Focus)
		}
	}
	slices.Sort(samples)
	t.Log("100 random-access pages p50", samples[50], "p95", samples[95])
}

func TestSessionPageByteEvictionAndContentFilters(t *testing.T) {
	f := newListFixture(t)
	first := f.record(flow{App: "test.app", Host: "example.test", Protocol: "HTTP/2", Source: "本地 VPN"}, f.id)
	first.Method, first.Code, first.State = "GET", 503, "已完成"
	first.Request = &Message{Method: "GET", URL: "https://example.test/first"}
	first.Findings = []finding{{Name: "example"}}
	first.Response = &Message{Code: 503, Size: bodyLimit + 1, Body: bytes.Repeat([]byte("a"), bodyLimit), Partial: true}
	f.put(first)
	for i := 1; i < 152; i++ {
		x := f.insert(i)
		x.Request = &Message{Method: x.Method, URL: x.Request.URL, Size: bodyLimit, Body: make([]byte, bodyLimit)}
		x.Response = &Message{Code: x.Code, Size: bodyLimit, Body: make([]byte, bodyLimit)}
		f.updateCapture(x)
	}
	if _, resident := f.rows[first.ID]; resident || len(f.rows) >= 152 || f.used > byteLimit {
		t.Fatal("expected byte eviction", len(f.rows), f.used)
	}
	check := func() {
		for _, content := range []string{"large", "findings"} {
			q := listQuery{Filter: query.Filter{Content: content}, Limit: 2, Options: true}
			p := f.page(q)
			if p.Total != 152 || p.Matched != 1 || p.Rows[0].ID != first.ID || !slices.Contains(p.Choices["apps"], "test.app") {
				t.Fatal(content, p.Total, p.Matched, p.Choices)
			}
		}
	}
	check()
	if m := stopDisk(t, f.Engine); m.Count != 152 || m.Missed != 0 {
		t.Fatal(m)
	}
	if f.lastRecorder.feed.log != nil || f.lastRecorder.edited != nil {
		t.Fatal("stopped recorder retained the list")
	}
	f.Engine = newEngine()
	check()
}

func TestSessionPageLegacyIndexes(t *testing.T) {
	f := newListFixture(t)
	first := f.insert(0)
	for i := 1; i < 620; i++ {
		f.insert(i)
	}
	stopDisk(t, f.Engine)
	// Simulate a previous release without the optional list projection,
	// preserving the frame sizes, offsets and both integrity checks.
	file := filepath.Join(f.root, f.id, "traffic")
	data, err := os.ReadFile(file)
	if err != nil {
		t.Fatal(err)
	}
	for pos := 0; pos < len(data); {
		header := data[pos : pos+frameHeader]
		n := int(binary.BigEndian.Uint32(header[24:]))
		m := int(binary.BigEndian.Uint32(header[28:]))
		part := data[pos+frameHeader : pos+frameHeader+n]
		var index diskIndex
		if json.Unmarshal(part, &index) != nil {
			t.Fatal("bad fixture")
		}
		index.List = listFields{}
		raw, _ := json.Marshal(index)
		if len(raw) > n {
			t.Fatal("legacy index grew")
		}
		copy(part, raw)
		for i := len(raw); i < len(part); i++ {
			part[i] = ' '
		}
		binary.BigEndian.PutUint32(header[32:], crc32.ChecksumIEEE(part))
		pos += frameHeader + n + m
	}
	if err := os.WriteFile(file, data, 0600); err != nil {
		t.Fatal(err)
	}
	f.Engine = newEngine()
	p := f.page(listQuery{Filter: query.Filter{Order: "oldest", Category: "failures"}, Limit: 10})
	if p.Total != 620 || p.Matched != 37 || p.Failures != 37 || p.Rows[0].ID != first.ID {
		t.Fatal("legacy order", p.Total, p.Matched, p.Failures)
	}
	p = f.page(listQuery{Filter: query.Filter{Order: "duration"}, Limit: 10})
	if p.Rows[0].Duration != 30 {
		t.Fatal("legacy duration")
	}
	after, err := os.ReadFile(file)
	if err != nil || !bytes.Equal(data, after) {
		t.Fatal("reading changed a legacy file")
	}
}

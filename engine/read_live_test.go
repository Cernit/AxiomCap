package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"
)

func liveReader(t *testing.T) readClient {
	t.Helper()
	e, options := newEngine(), diskTestOptions(t)
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: options})
	r := e.lastRecorder
	t.Cleanup(func() {
		if !r.stopped.Load() {
			e.switchMode(Config{Mode: "off"})
		}
		select {
		case <-r.done:
		case <-time.After(5 * time.Second):
			t.Error("recorder blocked")
		}
	})
	return readClient{e: e, root: options.Dir, clientID: uid()}
}

func liveRow(e *Engine, index int) Exchange {
	x := e.record(flow{App: "test.app", Host: "local.test", Protocol: "HTTP"}, e.session)
	x.At, x.Method, x.Path, x.State, x.Code = int64(index+1), "GET", fmt.Sprintf("/test/%d", index), "已完成", 200
	x.Request = &Message{Method: x.Method, URL: "http://local.test" + x.Path}
	x.Response = &Message{Code: 200, Body: []byte("ok"), Size: 2}
	return x
}

func TestLiveHistoryRemainsPinnedAcrossEvictionAndUpdates(t *testing.T) {
	c := liveReader(t)
	e := c.e
	q := recordsQuery{SessionID: e.session, Source: liveHistory}
	originals := make([]string, 0, 1200)
	for i := range 1200 {
		x := liveRow(e, i)
		if i == 0 {
			x.Code = 503
			x.Response.Code = 503
		}
		e.put(x)
		originals = append(originals, x.ID)
	}
	if _, ok := e.lookup(originals[0]); ok {
		t.Fatal("oldest row was not evicted")
	}
	pending := liveRow(e, 1200)
	pending.State, pending.Code, pending.Response = "等待上游", 0, nil
	e.put(pending)
	w := mustRecords(t, c, recordsQuery{SessionID: e.session, Source: workingSet})
	if !w.Incomplete || w.Total != rowLimit {
		t.Fatal(w.recordCoverage)
	}
	q.Limit = 37
	first := mustRecords(t, c, q)
	if first.Total != len(originals)+1 || first.Next == "" || first.Incomplete || first.SnapshotMs <= 0 || *first.StoredCount != 1200 || *first.OverlayCount != 1 || first.Items[0].Ref.RecordID != pending.ID {
		t.Fatal(first.recordCoverage)
	}
	other := c
	other.clientID = uid()
	q.Cursor = first.Next
	if _, err := other.listRecords(t.Context(), q); !errors.Is(err, errReadCursor) {
		t.Fatal(err)
	}
	if _, err := other.getRecord(t.Context(), recordLookup{first.Items[0].Ref, liveHistory, first.Version}); !errors.Is(err, errReadRevision) {
		t.Fatal(err)
	}
	wrong := q
	wrong.Filter.ClientCode = new(500)
	if _, err := c.listRecords(t.Context(), wrong); !errors.Is(err, errReadCursor) {
		t.Fatal(err)
	}
	pending.State, pending.Code, pending.Response = "已完成", 204, &Message{Code: 204}
	e.put(pending)
	if err := e.annotate(q.SessionID, originals[1199], "red", "newer"); err != nil {
		t.Fatal(err)
	}
	seen := []string{}
	page := first
	for i := 0; ; i++ {
		for _, s := range page.Items {
			seen = append(seen, s.Ref.RecordID)
		}
		if page.Next == "" {
			break
		}
		if i > 40 {
			t.Fatal("paging failed to finish")
		}
		e.put(liveRow(e, 1201+i))
		q.Cursor = page.Next
		page = mustRecords(t, c, q)
		if page.Version != first.Version || page.Incomplete || page.Total != first.Total {
			t.Fatal(page.recordCoverage)
		}
	}
	slices.Reverse(seen)
	if !page.ScanComplete || !slices.Equal(seen, append(originals, pending.ID)) {
		t.Fatal("new arrivals changed the snapshot", page.recordCoverage)
	}
	for i, item := range []recordSummary{first.Items[0], first.Items[1], page.Items[len(page.Items)-1]} {
		detail, err := c.getRecord(t.Context(), recordLookup{item.Ref, liveHistory, first.Version})
		if err != nil || detail.HasResponse != (i != 0) || detail.Annotation.Comment != "" || detail.Version != first.Version {
			t.Fatal(i, detail, err)
		}
	}
	q.Cursor = ""
	q.Limit = 0
	a := analysisQuery{recordsQuery: q, Version: first.Version}
	report := mustAnalyze(t, c, a)
	if report.Next == "" || report.Report != nil {
		t.Fatal(report)
	}
	e.put(liveRow(e, 2000))
	a.Version, a.Cursor = "", report.Next
	report = mustAnalyze(t, c, a)
	if report.Report == nil || report.Next != "" || report.Matched != 1201 || report.Report.Failures != 1 {
		t.Fatal(report)
	}
	m := messageQueryOptions{Source: liveHistory, Version: first.Version, Direction: "response", Part: "body"}
	inspection, err := c.inspectRecord(t.Context(), inspectQuery{messageQueryOptions: m, Ref: page.Items[len(page.Items)-1].Ref})
	if err != nil || inspection.Record.Code != 503 {
		t.Fatal(inspection, err)
	}
	comp, err := c.compareRecords(t.Context(), compareQuery{messageQueryOptions: m, Left: page.Items[0].Ref, Right: first.Items[1].Ref})
	if err != nil || comp.Version != first.Version {
		t.Fatal(comp, err)
	}
	if _, ok := e.lookup(originals[0]); ok || e.lastRecorder.stopped.Load() || e.cfg.Mode != "debug" {
		t.Fatal("read disturbed working set or recording")
	}
	fresh := mustRecords(t, c, q)
	if fresh.Total <= first.Total || fresh.Version == first.Version {
		t.Fatal(fresh.recordCoverage)
	}
	stopDisk(t, e)
	if len(e.reads.live) != 0 {
		t.Fatal("retained live view after stop")
	}
	if _, err := c.getRecord(t.Context(), recordLookup{first.Items[0].Ref, liveHistory, first.Version}); !errors.Is(err, errReadRevision) {
		t.Fatal(err)
	}
	q.Source = closedHistory
	closed := mustRecords(t, c, q)
	if closed.Total != fresh.Total || closed.Incomplete {
		t.Fatal(closed.recordCoverage)
	}
}

func TestLiveHistoryBodyAndExportPinOriginalChunks(t *testing.T) {
	c := liveReader(t)
	e := c.e
	x := liveRow(e, 1)
	body := bytes.Repeat([]byte("测试abcdef"), 13000)
	tail := e.bodyTail(e.session, x.ID, "res")
	tail.add(body[bodyLimit:])
	tail.flush()
	x.Response = &Message{Code: 200, Body: body[:bodyLimit], Size: int64(len(body)), Partial: true}
	x.Delivered = &Message{Code: 201, Body: []byte("custom"), Size: 6}
	e.put(x)
	q := recordsQuery{Source: liveHistory, SessionID: e.session}
	first := mustRecords(t, c, q)
	ref := first.Items[0].Ref
	check := func(source, version string) {
		t.Helper()
		for _, encoding := range []string{"base64", "utf8"} {
			b := bodyQuery{recordLookup: recordLookup{ref, source, version}, Direction: "response", Encoding: encoding, Limit: 65534}
			var got []byte
			for {
				p, err := c.body(t.Context(), b)
				if err != nil || p.Offset != len(got) || p.Partial || p.Incomplete || p.Retained != len(body) || p.Encoding != encoding {
					t.Fatalf("body: %v bytes %d offset %d retained %d partial %t %s", err, p.Bytes, p.Offset, p.Retained, p.Partial, p.Encoding)
				}
				data := []byte(p.Data)
				if p.Encoding == "base64" {
					data, err = base64.StdEncoding.DecodeString(p.Data)
				}
				if err != nil || len(data) != p.Bytes || p.Bytes == 0 {
					t.Fatal(err, p.Bytes)
				}
				got = append(got, data...)
				if p.Next == nil {
					break
				}
				b.Offset = *p.Next
			}
			if !bytes.Equal(got, body) {
				t.Fatal("body differs", len(got))
			}
			b.Offset, b.Actual, b.Encoding = 0, true, "utf8"
			actual, err := c.body(t.Context(), b)
			if err != nil || actual.Data != "custom" || actual.Message != "Delivered" || actual.Next != nil {
				t.Fatal(actual, err)
			}
			for _, off := range []int{-1, len(body) + 1, maxStoredBody + 1} {
				b.Offset = off
				if _, err := c.body(t.Context(), b); !errors.Is(err, errReadInvalid) {
					t.Fatal(off, err)
				}
			}
		}
	}
	e.put(liveRow(e, 2))
	check(liveHistory, first.Version)
	export := exportRequest{Session: e.session, Source: liveHistory, Version: first.Version, Format: "json", Bodies: true, All: true}
	report, digest, err := c.renderExport(t.Context(), export, io.Discard)
	if err != nil || report.Count != 1 || digest == "" || report.Bytes <= len(body) {
		t.Fatal(report, err)
	}
	e.put(liveRow(e, 3))
	_, digest2, err := c.renderExport(t.Context(), export, io.Discard)
	if err != nil || digest != digest2 {
		t.Fatal(err, digest, digest2)
	}
	stopDisk(t, e)
	q.Source = closedHistory
	closed := mustRecords(t, c, q)
	check(closedHistory, closed.Version)
	f, err := os.OpenFile(filepath.Join(c.root, q.SessionID, x.ID+".res"), os.O_WRONLY, 0)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = f.WriteAt([]byte{0}, chunkHeader); err != nil {
		t.Fatal(err)
	}
	f.Close()
	if _, err := c.body(t.Context(), bodyQuery{recordLookup: recordLookup{ref, q.Source, closed.Version}, Direction: "response", Offset: bodyLimit}); !errors.Is(err, errReadDamaged) {
		t.Fatal(err)
	}
}

func TestLiveHistoryQueueCancelAndCost(t *testing.T) {
	c := liveReader(t)
	q := recordsQuery{SessionID: c.e.session, Source: liveHistory}
	p := mustRecords(t, c, q)
	if p.Total != 0 || p.Incomplete || !p.ScanComplete {
		t.Fatal(p)
	}
	for i := range maxLiveSnapshots {
		c.e.put(liveRow(c.e, i))
		mustRecords(t, c, q)
	}
	if _, err := c.resumeLive(q.SessionID, p.Version, ""); !errors.Is(err, errReadRevision) {
		t.Fatal("snapshot retention unbounded", err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := c.listRecords(ctx, q); !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
	c.e.reads.dropAnalyses(c.clientID)
	if len(c.e.reads.live) != 0 {
		t.Fatal("retained revoked snapshots")
	}
	r := c.e.lastRecorder
	r.missed.Add(2)
	r.bodyMisses.Add(1)
	page := mustRecords(t, c, q)
	if !page.Incomplete || *page.Missed != 2 || *page.BodyMisses != 1 {
		t.Fatal(page.recordCoverage)
	}
}

func TestRemoteLiveHistoryWhileRecording(t *testing.T) {
	d := startRemoteTest(t)
	p := d.pair("mcp")
	e := d.e
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: &recordingOptions{Dir: d.root, BudgetMiB: 32, BodyKiB: 256}})
	defer stopDisk(t, e)
	for i := range 22 {
		e.put(liveRow(e, i))
	}
	var caps remoteCapabilities
	d.post(p, "capabilities", "{}", 200, &caps)
	if !slices.Contains(caps.Sources, liveHistory) || !slices.Contains(caps.Operations, "records_body") {
		t.Fatal(caps)
	}
	q := recordsQuery{SessionID: e.session, Source: liveHistory}
	q.Limit = 5
	var page recordsPage
	d.post(p, "records_list", q, 200, &page)
	e.put(liveRow(e, 22))
	b := bodyQuery{recordLookup: recordLookup{page.Items[0].Ref, liveHistory, page.Version}, Direction: "response", Encoding: "utf8"}
	var out bodyPage
	d.post(p, "records_body", b, 200, &out)
	if out.Data != "ok" || out.Partial || out.Bytes != 2 {
		t.Fatal(out)
	}
	raw, _ := json.Marshal(b)
	d.post(p, "records_body", string(raw[:len(raw)-1])+`,"path":"/"}`, 400, nil)
	q.Cursor = page.Next
	var second recordsPage
	d.post(p, "records_list", q, 200, &second)
	if second.Version != page.Version || second.Total != 22 || second.Items[0].Ref == page.Items[4].Ref {
		t.Fatal(second.recordCoverage)
	}
	d.host(command{Op: "remoteRevoke", ID: p.id})
	d.post(p, "records_body", b, 401, nil)
}

func TestLiveHistoryConcurrentWriterAndPinnedFilters(t *testing.T) {
	c := liveReader(t)
	e := c.e
	q := recordsQuery{SessionID: e.session, Source: liveHistory}
	q.Limit = 40
	const original = 640
	for i := range original {
		e.put(liveRow(e, i))
	}
	start := mustRecords(t, c, q)
	if start.Incomplete || start.Total != original {
		t.Fatal(start.recordCoverage)
	}
	// Use a separate producer, just as forwarding callbacks enter the engine.
	// Each group overlaps a page read and is joined before taking the next cut.
	work, done := make(chan int), make(chan struct{})
	go func() {
		defer close(done)
		for from := range work {
			for n := range q.Limit {
				x := liveRow(e, from+n)
				x.Code, x.Response.Code = 204, 204
				e.put(x)
			}
		}
	}()
	defer func() { close(work); <-done }()
	page := start
	seen := 0
	for {
		for _, row := range page.Items {
			if row.AtMs != int64(original-seen) || row.ClientCode != 200 {
				t.Fatalf("unstable page after %d rows: %+v", seen, row)
			}
			seen++
		}
		if page.Next == "" {
			break
		}
		work <- original + seen - q.Limit
		next := q
		next.Cursor = page.Next
		page = mustRecords(t, c, next)
		if page.Incomplete || page.Version != start.Version {
			t.Fatal(page.recordCoverage)
		}
		filter := listRequest{recordsQuery: q, Version: start.Version, IncludeContext: true}
		filter.Filter.ClientCode = new(204)
		prior, err := c.listPage(t.Context(), filter)
		if err != nil || prior.Matched != 0 || !prior.ScanComplete || prior.Total != original {
			t.Fatal(prior.recordCoverage, err)
		}
		fresh := mustRecords(t, c, q)
		if fresh.Total < original+seen-q.Limit || fresh.Total > original+seen || fresh.Incomplete {
			t.Fatal(seen, fresh.recordCoverage)
		}
	}
	if seen != original {
		t.Fatal(seen)
	}
	// The unbuffered send waits until the previous group is complete.
	work <- 2 * original
	fresh := mustRecords(t, c, q)
	if fresh.Total < 2*original-q.Limit || fresh.Items[0].ClientCode != 204 || fresh.Incomplete {
		t.Fatal(fresh.recordCoverage)
	}
}

func TestLiveSnapshotExpiryAndFileReplacement(t *testing.T) {
	c := liveReader(t)
	q := recordsQuery{SessionID: c.e.session, Source: liveHistory}
	q.Limit = 1
	c.e.put(liveRow(c.e, 1))
	c.e.put(liveRow(c.e, 2))
	page := mustRecords(t, c, q)
	s := &c.e.reads
	s.mu.Lock()
	s.live[0].expires = time.Now().Add(-time.Second)
	s.mu.Unlock()
	if _, err := c.getRecord(t.Context(), recordLookup{page.Items[0].Ref, liveHistory, page.Version}); !errors.Is(err, errReadRevision) {
		t.Fatal("expired version accepted", err)
	}
	next := q
	next.Cursor = page.Next
	if _, err := c.listRecords(t.Context(), next); !errors.Is(err, errReadCursor) {
		t.Fatal("expired cursor accepted", err)
	}
	page = mustRecords(t, c, q)
	file := filepath.Join(c.root, q.SessionID, "traffic")
	buf, err := os.ReadFile(file)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(file, file+".old"); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(file, buf, 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := c.getRecord(t.Context(), recordLookup{page.Items[0].Ref, liveHistory, page.Version}); !errors.Is(err, errReadRevision) {
		t.Fatal("replaced file accepted", err)
	}
}

func TestLiveHistoryExtensionsIncludeInFlightMessages(t *testing.T) {
	c := liveReader(t)
	e := c.e
	q := recordsQuery{SessionID: e.session, Source: liveHistory}
	q.Limit = 1
	var ids []string
	for i := range 2 {
		x := liveRow(e, i)
		x.Protocol, x.Application = "WebSocket", "WebSocket"
		if i == 1 {
			x.State = "等待上游"
		}
		x.Messages = []StreamMessage{{At: x.At, Kind: "text", Size: 4, Body: []byte("test")}}
		x.MessageCount = 1
		e.put(x)
		ids = append(ids, x.ID)
	}
	page := mustRecords(t, c, q)
	base := extensionQuery{recordsQuery: q, Version: page.Version}
	if *page.OverlayCount != 1 {
		t.Fatal(page.recordCoverage)
	}
	e.put(liveRow(e, 2))
	msg := streamQuery{extensionQuery: base}
	for i := range 2 {
		p, err := c.readMessages(t.Context(), msg)
		if err != nil || p.Messages == nil || len(p.Messages.Items) != 1 || p.Messages.Items[0].ID != ids[1-i] || p.Version != page.Version || p.Total != 2 {
			t.Fatal(i, p.recordCoverage, p.Messages, err)
		}
		msg.Cursor = p.Next
	}
	if msg.Cursor != "" {
		t.Fatal("trailing message cursor")
	}
	if p, err := c.readChecks(t.Context(), base); err != nil || p.Checks == nil || p.Matched != 2 || p.Version != page.Version {
		t.Fatal(p, err)
	}
	if p, err := c.readTags(t.Context(), tagsQuery{extensionQuery: base}); err != nil || p.Tags == nil || p.Matched != 2 || p.Version != page.Version {
		t.Fatal(p, err)
	}
}

func TestCheckpointsPreserveCaptureQueueCapacity(t *testing.T) {
	r := &recorder{queue: make(chan recordEvent, recordQueueRows+maxReadSlots)}
	r.status.Store(&recordingStatus{})
	for i := range maxReadSlots {
		if !r.checkpoint(make(chan recordingCheckpoint, 1)) {
			t.Fatal("refused spare slot", i)
		}
	}
	if r.checkpoint(make(chan recordingCheckpoint, 1)) {
		t.Fatal("accepted unbounded markers")
	}
	for i := range recordQueueRows {
		if !r.send(recordEvent{cost: 1}) {
			t.Fatal("marker displaced a row", i)
		}
	}
	if r.pending.Load() != recordQueueRows || r.refused != 0 || r.send(recordEvent{cost: 1}) {
		t.Fatal(r.pending.Load(), r.refused)
	}
	r.close()
	if r.checkpoint(make(chan recordingCheckpoint, 1)) {
		t.Fatal("accepted after close")
	}
}

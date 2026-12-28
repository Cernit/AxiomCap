package main

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"testing"
	"time"
)

func readArchive(t *testing.T, count int, body []byte) (readClient, []Exchange) {
	t.Helper()
	root, id := t.TempDir(), uid()
	rows := make([]Exchange, count)
	for i := range rows {
		code := 200
		if i == 0 {
			code = 503
		}
		rows[i] = Exchange{Summary: Summary{
			ID: uid(), Session: id, Code: code, At: int64(i + 1), State: "已完成", Method: "GET",
		}, Response: &Message{Code: code, Body: body, Size: int64(len(body))}}
	}
	if err := newEngine().importRows(root, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	return newEngine().localReader(root), rows
}

func TestReadSessionsPageAcrossMemoryAndDisk(t *testing.T) {
	c, rows := readArchive(t, 3, nil)
	id := rows[0].Session
	// One page of newer memory-only sessions, followed by a disk-only
	// archive. Paging must not load any archived rows into the engine.
	for i := range readPageLimit {
		x := c.e.record(flow{}, uid())
		x.At = int64(i + 100)
		c.e.put(x)
	}
	first, err := c.listSessions(t.Context(), pageRequest{})
	if err != nil || first.Total != readPageLimit+1 || len(first.Items) != readPageLimit || first.Next == "" {
		t.Fatal(first, err)
	}
	for i, item := range first.Items {
		if item.StartedMs != int64(99+readPageLimit-i) || item.WorkingCount != 1 ||
			item.HistoryStatus != "none" || item.HistoryCount != nil {
			t.Fatal(item)
		}
	}
	q := pageRequest{Cursor: first.Next}
	last, err := c.listSessions(t.Context(), q)
	if err != nil || last.Version != first.Version || len(last.Items) != 1 || last.Next != "" {
		t.Fatal(last, err)
	}
	item := last.Items[0]
	if item.SessionID != id || item.HistoryStatus != "closed" || item.HistoryCount == nil ||
		*item.HistoryCount != len(rows) || item.WorkingCount != 0 || len(c.e.rows) != readPageLimit {
		t.Fatal(item)
	}
	// Losing the metadata invalidates the cursor without hiding the archive.
	if err := os.Remove(filepath.Join(c.root, id, "info")); err != nil {
		t.Fatal(err)
	}
	if _, err := c.listSessions(t.Context(), q); !errors.Is(err, errReadCursor) {
		t.Fatal(err)
	}
	remote := readClient{e: c.e, root: c.root, clientID: uid()}
	now, err := remote.listSessions(t.Context(), pageRequest{})
	if err != nil || now.Next == "" {
		t.Fatal(err)
	}
	partial, err := remote.listSessions(t.Context(), pageRequest{Cursor: now.Next})
	if err != nil || partial.Total != readPageLimit+1 || len(partial.Items) != 1 || partial.Items[0].HistoryCount != nil ||
		partial.Items[0].HistoryStatus != "partial" || partial.Items[0].SessionID != id {
		t.Fatal(partial, err)
	}
}

func TestReadHistoryRowAndByteBudgets(t *testing.T) {
	for _, tc := range []struct {
		name  string
		count int
		body  []byte
	}{
		{"rows", historyReadRows + 1, nil},
		{"bytes", historyReadBytes/bodyLimit + 1, bytes.Repeat([]byte("x"), bodyLimit)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c, rows := readArchive(t, tc.count, tc.body)
			q := recordsQuery{SessionID: rows[0].Session, Source: closedHistory, Filter: recordFilter{UpstreamCode: new(503)}}
			p := mustRecords(t, c, q)
			if p.Scanned <= 0 || p.Scanned >= tc.count || p.ScanComplete || p.Next == "" ||
				p.Total != tc.count || len(p.Items) != 0 || p.Incomplete || p.Evicted != nil {
				t.Fatal(p)
			}
			q.Cursor = p.Next
			last := mustRecords(t, c, q)
			if last.Scanned != tc.count || !last.ScanComplete || last.Next != "" || last.Matched != 1 ||
				len(last.Items) != 1 || last.Items[0].Ref.RecordID != rows[0].ID || p.Version != last.Version {
				t.Fatal(last)
			}
			if len(c.e.rows) != 0 || c.e.rev != 1 || c.e.history.stores != nil {
				t.Fatal("paged archive was opened in memory")
			}
		})
	}
}

func TestReadHistoryThreeInterleavedFilters(t *testing.T) {
	c, rows := readArchive(t, 1200, nil)
	queries := []recordsQuery{
		{Filter: recordFilter{ClientCode: new(200)}},
		{Filter: recordFilter{UpstreamCode: new(200)}},
		{Filter: recordFilter{IsFailure: new(false)}},
	}
	for i := range queries {
		queries[i].Source, queries[i].SessionID, queries[i].Limit = closedHistory, rows[0].Session, 50
	}
	var seen [3][]string
	for range 24 {
		for i, q := range queries {
			page := mustRecords(t, c, q)
			for _, item := range page.Items {
				seen[i] = append(seen[i], item.Ref.RecordID)
			}
			queries[i].Cursor = page.Next
		}
	}
	for i, ids := range seen {
		if len(ids) != len(rows)-1 || queries[i].Cursor != "" || !slices.Equal(ids, seen[0]) {
			t.Fatalf("query %d: %d ids", i, len(ids))
		}
		for j, id := range ids {
			if id != rows[len(rows)-1-j].ID {
				t.Fatalf("query %d: bad order or duplicate at %d", i, j)
			}
		}
		// A fresh first page reuses the completed scan, including its
		// total match count, without retaining any body or Summary.
		first := mustRecords(t, c, queries[i])
		if !first.ScanComplete || first.Matched != len(ids) || len(first.Items) != 50 {
			t.Fatalf("query %d was rescanned: %+v", i, first)
		}
	}
	if len(c.e.recordingIndex.scans) != len(queries) {
		t.Fatal("queries evicted one another")
	}

	old := queries[0]
	old.Cursor = mustRecords(t, c, old).Next
	for i := range historyScanLimit {
		q := queries[0]
		q.Filter.SinceMs = int64(i + 1)
		mustRecords(t, c, q)
	}
	if len(c.e.recordingIndex.scans) != historyScanLimit {
		t.Fatal("unbounded cache")
	}
	if _, err := c.listRecords(t.Context(), old); !errors.Is(err, errReadCursor) {
		t.Fatal("evicted query was resumed", err)
	}
}

func TestAnalysisSkipsDamagedDisplayIndex(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id := importShop(t, e, root)
	store, err := openStore(root, id)
	if err != nil {
		t.Fatal(err)
	}
	f, err := os.OpenFile(filepath.Join(store.dir, "traffic"), os.O_RDWR, 0600)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	// Damage the display index only. Payloads still contain all six requests.
	index, err := offsets(f)
	if err != nil {
		t.Fatal(err)
	}
	for _, offset := range index.order {
		if _, err := f.WriteAt([]byte("!"), offset+frameHeader); err != nil {
			t.Fatal(err)
		}
	}
	q := analysisQuery{recordsQuery: recordsQuery{SessionID: id, Source: closedHistory}, IncludeContext: true}
	page := mustAnalyze(t, e.localReader(root), q)
	sites := page.Report.Sites
	if page.Incomplete || page.Matched != 6 || !sites.ContextIncomplete ||
		sites.TopRoutes[0].Count != 4 || sites.TopRoutes[0].Host != "" || sites.TopRoutes[0].Path != "" {
		t.Fatal(page.recordCoverage, sites)
	}
}

func TestReadHistoryCoverageAndCorruption(t *testing.T) {
	c, rows := readArchive(t, 4, nil)
	id := rows[0].Session
	store, _ := openStore(c.root, id)
	m, err := store.metadata()
	if err != nil {
		t.Fatal(err)
	}
	q := recordsQuery{Source: closedHistory, SessionID: id}
	q.Limit = 2
	first := mustRecords(t, c, q)
	m.Count++
	if err := store.writeMeta(m); err != nil {
		t.Fatal(err)
	}
	q.Cursor = first.Next
	if _, err := c.listRecords(t.Context(), q); !errors.Is(err, errReadCursor) {
		t.Fatal("old page used after the stored count changed", err)
	}
	q.pageRequest = pageRequest{}
	if p := mustRecords(t, c, q); !p.Incomplete || p.Total != len(rows) || !p.ScanComplete {
		t.Fatal("metadata hid a coverage gap", p)
	}
	m.Count--
	m.Missed, m.BodyMisses = 3, 7
	if err := store.writeMeta(m); err != nil {
		t.Fatal(err)
	}
	page := mustRecords(t, c, q)
	if !page.Incomplete || !page.ScanComplete || page.Missed == nil || *page.Missed != 3 ||
		page.BodyMisses == nil || *page.BodyMisses != 7 || page.Unreadable != 0 {
		t.Fatal(page)
	}

	f, err := os.OpenFile(filepath.Join(store.dir, "traffic"), os.O_RDWR, 0600)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	index, err := offsets(f)
	if err != nil {
		t.Fatal(err)
	}
	h, err := readFrame(f, index.order[1])
	if err != nil {
		t.Fatal(err)
	}
	if _, err := f.WriteAt([]byte("!"), h.offset+int64(frameHeader+h.index)); err != nil {
		t.Fatal(err)
	}
	if err := f.Truncate(index.size - 1); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(filepath.Join(store.dir, "info")); err != nil {
		t.Fatal(err)
	}
	page = mustRecords(t, c, q)
	if !page.Incomplete || page.ScanComplete || page.Next != "" || page.Total != 3 || page.Unreadable != 1 ||
		page.Missed != nil || page.BodyMisses != nil || len(page.Items) != 2 || page.Matched != 2 {
		t.Fatal(page)
	}
	report := mustAnalyze(t, c, analysisQuery{recordsQuery: q})
	if report.Report == nil || report.Next != "" || report.ScanComplete || !report.Incomplete || report.Matched != 2 ||
		report.Unreadable != 1 || report.Report.Latency.Count != 2 {
		t.Fatal("corrupt archive coverage", report)
	}
	ref := recordRef{c.e.reads.instance, id, rows[1].ID}
	if _, err := c.getRecord(t.Context(), recordLookup{Ref: ref, Source: closedHistory}); !errors.Is(err, errReadDamaged) {
		t.Fatal("bad CRC returned a record", err)
	}
	options := messageQueryOptions{Source: closedHistory, Version: page.Version, Direction: "response", Part: "body"}
	if _, err := c.compareRecords(t.Context(), compareQuery{messageQueryOptions: options, Left: page.Items[0].Ref, Right: ref}); err != errReadDamaged {
		t.Fatal("bad CRC returned a comparison", err)
	}
	if good, err := c.inspectRecord(t.Context(), inspectQuery{messageQueryOptions: options, Ref: page.Items[0].Ref}); err != nil || !good.Incomplete {
		t.Fatal("missing archive coverage", err)
	}
}

func TestReadActiveClosingAndStopped(t *testing.T) {
	e, opt := newEngine(), diskTestOptions(t)
	c := e.localReader(opt.Dir)
	e.switchMode(Config{Mode: "debug", Recording: opt})
	id := e.session
	r := e.lastRecorder
	x := e.record(flow{}, id)
	x.Code, x.State = 503, "已完成"
	e.put(x)
	if _, err := e.localControl("capture_pause", id, ""); err != nil {
		t.Fatal(err)
	}
	status, err := c.captureStatus()
	if err != nil || status.Mode != "debug" || !status.Paused || !status.Running || status.SessionID != id {
		t.Fatal(status, err)
	}
	q := recordsQuery{SessionID: id, Source: workingSet}
	p := mustRecords(t, c, q)
	if len(p.Items) != 1 || p.Evicted == nil || *p.Evicted != 0 || p.Missed != nil {
		t.Fatal(p)
	}
	q.Source = closedHistory
	check := func(wantState, wantError string) {
		t.Helper()
		s, err := c.listSessions(t.Context(), pageRequest{})
		if err != nil || s.Total != 1 || s.Items[0].HistoryStatus != wantState {
			t.Fatal(s, err)
		}
		if _, err := c.listRecords(t.Context(), q); err == nil || err.Error() != wantError {
			t.Fatalf("%s: %v", wantState, err)
		}
		if _, err := c.getRecord(t.Context(), recordLookup{Ref: p.Items[0].Ref, Source: closedHistory}); err == nil || err.Error() != wantError {
			t.Fatalf("%s detail: %v", wantState, err)
		}
		options := messageQueryOptions{Source: closedHistory, Version: p.Version, Direction: "response", Part: "body"}
		if _, err := c.inspectRecord(t.Context(), inspectQuery{messageQueryOptions: options, Ref: p.Items[0].Ref}); err == nil || err.Error() != wantError {
			t.Fatalf("%s inspection: %v", wantState, err)
		}
	}
	check("active", "history_active")
	e.passive.running = true // hold the same drain barrier as a pending check
	e.switchMode(Config{Mode: "off"})
	check("closing", "history_closing")
	e.runChecks()
	select {
	case <-r.done:
	case <-time.After(5 * time.Second):
		t.Fatal("recorder did not finish")
	}
	if stored := mustRecords(t, c, q); !stored.ScanComplete || stored.Incomplete || len(stored.Items) != 1 ||
		stored.Items[0].Ref != p.Items[0].Ref {
		t.Fatal(stored)
	}
	stopped, err := c.captureStatus()
	if err != nil || stopped.Paused || stopped.Running || stopped.Mode != "off" || stopped.SessionID != "" {
		t.Fatal(stopped, err)
	}
}

func TestReadHistoryFromTwoClientsOnOneComputer(t *testing.T) {
	c, rows := readArchive(t, 125, nil)
	start := make(chan struct{})
	var group sync.WaitGroup
	for range 2 {
		group.Go(func() {
			<-start
			q := recordsQuery{SessionID: rows[0].Session, Source: closedHistory, pageRequest: pageRequest{Limit: 17}}
			want := len(rows)
			for {
				page, err := c.listRecords(t.Context(), q)
				if err != nil {
					t.Error(err)
					return
				}
				for _, row := range page.Items {
					want--
					if want < 0 || row.Ref.RecordID != rows[want].ID {
						t.Error("overlapping reads changed the order of the archive")
						return
					}
				}
				if page.Next == "" {
					if want != 0 {
						t.Error("short page traversal", want)
					}
					return
				}
				q.Cursor = page.Next
			}
		})
	}
	close(start)
	group.Wait()
}

func TestReadBudgetsAndConcurrentCapture(t *testing.T) {
	c, rows := readArchive(t, rowLimit+1, nil)
	e := c.e
	e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	live := e.record(flow{}, e.session)
	e.put(live)
	q := recordsQuery{SessionID: rows[0].Session, Source: closedHistory}
	for range cap(e.reads.slots) {
		if err := e.reads.acquire(t.Context()); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := c.listRecords(t.Context(), q); !errors.Is(err, errReadBusy) {
		t.Fatal(err)
	}
	mustRecords(t, c, recordsQuery{SessionID: live.Session, Source: workingSet})
	for range cap(e.reads.slots) {
		e.reads.release()
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := c.listRecords(ctx, q); !errors.Is(err, context.Canceled) || len(e.reads.slots) != 0 {
		t.Fatal("cancellation retained an active slot", err)
	}
	var group sync.WaitGroup
	group.Go(func() {
		for i := range 300 {
			live.Duration = int64(i)
			e.put(live)
		}
	})
	for i := range 2 {
		group.Go(func() {
			for range 10 {
				reader := c
				reader.clientID = fmt.Sprint(i)
				if _, err := reader.listRecords(t.Context(), q); err != nil {
					t.Error(err)
				}
				if _, err := reader.listRecords(t.Context(), recordsQuery{SessionID: e.session, Source: workingSet}); err != nil {
					t.Error(err)
				}
			}
		})
	}
	group.Wait()
	if len(e.reads.slots) != 0 || e.rows[live.ID].Duration != 299 || len(e.rows) != 1 || e.captureDropped != 0 {
		t.Fatal("reader changed capture state or retained a slot")
	}
}

// Cancel at a deterministic polling point during an index or payload scan.
type cancelDuringRead struct {
	context.Context
	cancel    context.CancelFunc
	remaining int
}

func (c *cancelDuringRead) Err() error {
	c.remaining--
	if c.remaining == 0 {
		c.cancel()
	}
	return c.Context.Err()
}

func TestReadCanceledColdIndexReleasesReaders(t *testing.T) {
	c, rows := readArchive(t, 100, nil)
	q := recordsQuery{SessionID: rows[0].Session, Source: closedHistory}
	cache := &c.e.recordingIndex
	// A reader waiting on a different cold build can abandon the wait
	// without taking ownership of that build or retaining a disk slot.
	building := make(chan struct{})
	cache.building = building
	wait, stop := context.WithTimeout(t.Context(), 20*time.Millisecond)
	defer stop()
	if _, err := c.listRecords(wait, q); !errors.Is(err, context.DeadlineExceeded) ||
		cache.building != building || len(c.e.reads.slots) != 0 {
		t.Fatal("cold waiter did not time out independently", err)
	}
	close(building)
	cache.building = nil

	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	if _, err := c.listRecords(&cancelDuringRead{ctx, cancel, 10}, q); !errors.Is(err, context.Canceled) ||
		cache.file != nil || cache.building != nil || len(cache.scans) != 0 || len(c.e.reads.slots) != 0 {
		t.Fatal("canceled build published a partial index or retained its slot", err)
	}
	if page := mustRecords(t, c, q); page.Total != len(rows) || len(page.Items) != readPageLimit || page.Incomplete {
		t.Fatal("failed to rebuild the cold index", page)
	}
}

func TestReadCanceledScanCanResume(t *testing.T) {
	c, rows := readArchive(t, 100, nil)
	q := recordsQuery{SessionID: rows[0].Session, Source: closedHistory, pageRequest: pageRequest{Limit: 20}}
	first := mustRecords(t, c, q)
	q.Cursor = first.Next
	scan := c.e.recordingIndex.scans[0]
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	if _, err := c.listRecords(&cancelDuringRead{ctx, cancel, 10}, q); !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
	if len(c.e.reads.slots) != 0 || !scan.mu.TryLock() {
		t.Fatal("canceled reader retained a slot or query lock")
	}
	scan.mu.Unlock()
	if scan.scanned != first.Scanned || len(scan.hits) != first.Matched {
		t.Fatal("published the canceled page")
	}
	second := mustRecords(t, c, q)
	if second.Scanned != 40 || second.Items[0].Ref.RecordID != rows[79].ID {
		t.Fatal(second)
	}
	scan.expires = time.Now().Add(-time.Second)
	q.Cursor = ""
	fresh := mustRecords(t, c, q)
	if fresh.Scanned != 20 || fresh.Version != first.Version {
		t.Fatal("expired scan not rebuilt", fresh)
	}
	q.Cursor = first.Next
	if _, err := c.listRecords(t.Context(), q); !errors.Is(err, errReadCursor) {
		t.Fatal("old handle attached to new scan", err)
	}
}

func TestReadLegacyPageCachePreservesOrderAndRefreshesEdits(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id := importShop(t, e, root)
	get := func(term string, offset int64) []diskIndex {
		t.Helper()
		page := diskCall(t, e, command{Op: "recordPage", Path: root, Session: id, Token: term, Rev: offset})
		if page["Partial"] != false {
			t.Fatal("legacy page reported damage", page)
		}
		return page["Rows"].([]diskIndex)
	}
	first := get("items", 0)
	if len(first) != 4 {
		t.Fatal(first)
	}
	original := e.recordingIndex.scans[0]
	for range 3 {
		if len(get("css", 0)) != 1 || len(get("cart", 0)) != 1 ||
			!slices.Equal(get("  ITEMS ", 1), first[1:]) || e.recordingIndex.scans[2] != original {
			t.Fatal("alternating searches lost order or evicted one another")
		}
	}
	if err := e.annotate(id, first[0].ID, "blue", ""); err != nil {
		t.Fatal(err)
	}
	got := get("items", 0)
	if len(got) != len(first) || !got[0].Marked || got[0].ID != first[0].ID || got[0].Offset == first[0].Offset {
		t.Fatal("annotation append did not invalidate the cached offsets", got)
	}
}

package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"sync"
	"testing"

	"dev.axiomcap/engine/internal/query"
)

type queryCase struct {
	Name   string
	Filter recordFilter
	IDs    []int
}

func shopQueries(t *testing.T) []queryCase {
	t.Helper()
	raw, err := os.ReadFile("../tools/fixtures/core/query-baseline.json")
	if err != nil {
		t.Fatal(err)
	}
	var cases struct {
		NowMs int64
		Shop  []queryCase
	}
	// This file contains many independent requests. The 4 KiB HTTP limit
	// applies to each request in the remote tests, not to the entire corpus.
	if !decodeBounded(raw, &cases, maxLocalQuery) || len(cases.Shop) == 0 {
		t.Fatal("invalid query baseline")
	}
	return cases.Shop
}

// The same sample ordinals are checked by Android against RecordFilter,
// snapshot_select and the typed JNI reader.
func TestQueryShop(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id := importShop(t, e, root)
	reader := e.localReader(root)
	before := e.snapshot(0)
	for _, tc := range shopQueries(t) {
		t.Run(tc.Name, func(t *testing.T) {
			for _, source := range []string{workingSet, closedHistory} {
				q := recordsQuery{Source: source, SessionID: id, Filter: tc.Filter, pageRequest: pageRequest{Limit: 2}}
				var got []int
				for {
					page := mustRecords(t, reader, q)
					for _, item := range page.Items {
						got = append(got, slices.Index(e.order, item.Ref.RecordID)+1)
					}
					if page.Next == "" {
						if !page.ScanComplete || page.Incomplete || page.Matched != len(tc.IDs) ||
							!slices.Equal(got, tc.IDs) || page.Total != 6 {
							t.Fatalf("%s: ids %v, want %v, page %+v", source, got, tc.IDs, page)
						}
						break
					}
					q.Cursor = page.Next
				}
			}
		})
	}
	if !reflect.DeepEqual(before, e.snapshot(0)) {
		t.Fatal("query changed incremental snapshot")
	}
}

func TestQuerySnapshotBindingAndFrozenSets(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id := importShop(t, e, root)
	other := importShop(t, e, root)
	view := e.snapshotFor(0, true).(map[string]any)
	rev := view["Rev"].(int64)
	old := e.order[2]
	added := e.record(flow{}, id)
	added.Code, added.At = 503, e.rows[old].At+1
	e.put(added)
	q := snapshotQuery{Revision: rev, SessionID: id, Filter: recordFilter{Category: "failures"}}
	check := func(ids ...string) {
		t.Helper()
		data, _ := json.Marshal(q)
		got, err := e.selectSnapshot(data)
		if err != nil || !slices.Equal(got.IDs, ids) || got.Matched != len(ids) || got.Revision != rev {
			t.Fatalf("wanted %v, got %+v %v", ids, got, err)
		}
	}
	check(old)
	q.Results.TextIDs = []string{}
	check()
	q.Results.TextIDs = []string{old, e.order[8]}
	q.Filter.Query = "only-in-body"
	check()
	q.Results.InlineIDs = []string{old, e.order[8]}
	check(old)
	q.Results.WithinIDs = []string{e.order[8]}
	check()
	q.SessionID = other
	check(e.order[8])
	q.SessionID = ""
	q.Results.WithinIDs = []string{}
	check()
	q.SessionID, q.Results, q.Filter = id, query.Results{}, recordFilter{Category: "failures"}
	raw, _ := json.Marshal(q)
	delta := e.snapshotFor(rev, true).(map[string]any)
	if _, err := e.selectSnapshot(raw); !errors.Is(err, errReadRevision) {
		t.Fatalf("stale snapshot silently switched versions: %v", err)
	}
	rev = delta["Rev"].(int64)
	q.Revision = rev
	check(added.ID, old)
	if len(delta["Rows"].([]androidSummary)) != 1 || len(delta["Order"].([]string)) != 13 {
		t.Fatal("lost incremental refresh")
	}
	for _, raw := range []string{
		`{"revision":1,"sessionId":"one","filter":{"inline":true}}`,
		`{"revision":1,"sessionId":"one","filter":{"text":{"term":"secret"}}}`,
		`{"revision":1,"filter":{}}`, `{"revision":1,"sessionId":"s","rows":[]}`,
	} {
		if _, err := e.selectSnapshot([]byte(raw)); err != errReadInvalid {
			t.Fatalf("accepted invalid selection: %s", raw)
		}
	}
}

func TestQueryInvalidAndCanceled(t *testing.T) {
	e := newEngine()
	id := importShop(t, e, t.TempDir())
	c := e.localReader(t.TempDir())
	for _, filter := range []string{
		`{"status":6}`, `{"category":"unknown"}`, `{"content":"missing"}`, `{"order":"random"}`,
		`{"minutes":5}`, `{"minutes":-1,"nowMs":10}`, `{"minBytes":-1}`, `{"minMillis":-1}`,
		`{"query":"12:23","timeZone":"../secrets"}`, `{"scope":[{"address":"https://a.test/#x"}]}`,
		`{"text":{"term":"[","scope":"headers","regex":true}}`, `{"text":{"term":"x","scope":"tags"}}`,
		`{"tags":{"tagged":false}}`, `{"textIds":[]}`, `{"inline":true}`, `{"scope":[{"address":"a.test","include":true}]}`,
	} {
		input := []byte(`{"sessionId":"` + id + `","source":"workingSet","filter":` + filter + `}`)
		if _, err := callRead(t.Context(), input, c.listRecords); err == nil {
			t.Fatalf("accepted %s", filter)
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	q := recordsQuery{Source: workingSet, SessionID: id, Filter: recordFilter{Text: &query.TextQuery{Term: "x", Scope: "all"}}}
	if _, err := c.listRecords(&cancelDuringRead{ctx, cancel, 5}, q); !errors.Is(err, context.Canceled) || len(e.reads.slots) != 0 {
		t.Fatalf("canceled preview scan: %v", err)
	}
}

func TestQueryPresetsKeepOnlyReusableConditions(t *testing.T) {
	input := []byte(`{"items":[{"name":"demo","filter":{"minutes":5,"nowMs":12345,"sinceMs":123,"untilMs":456,"category":"http","order":"size","content":"encrypted","scope":[{"address":"secret.test"}],"tags":{"tagged":false},"text":{"term":"find","scope":"headers","negative":true}}}]}`)
	out, err := queryPresets(input)
	if err != nil {
		t.Fatal(err)
	}
	b, _ := json.Marshal(out)
	for _, denied := range []string{"secret.test", "123", "456", "Ids", "Excerpt"} {
		if strings.Contains(string(b), denied) {
			t.Fatalf("retained %s: %s", denied, b)
		}
	}
	for _, need := range []string{`"Category":1`, `"Minutes":5`, `"Order":"SIZE"`, `"Content":3`, `"Scope":true`, `"Tagged":false`, `"Term":"find"`, `"Field":"headers"`, `"Negative":true`} {
		if !strings.Contains(string(b), need) {
			t.Fatalf("missing %s: %s", need, b)
		}
	}
	for _, filter := range []string{`{"textIds":[]}`, `{"minutes":3}`, `{"clientCode":403}`, `{"text":{"term":"[","scope":"all","regex":true}}`} {
		if _, err := queryPresets([]byte(`{"items":[{"name":"demo","filter":` + filter + `}]}`)); err == nil {
			t.Fatal("accepted invalid preset", filter)
		}
	}
}

func TestQueryGlobalHistoryOrderingAndCancellation(t *testing.T) {
	const count = historyReadRows + 15
	root, session := t.TempDir(), uid()
	rows := make([]Exchange, count)
	for i := range rows {
		rows[i] = Exchange{Summary: Summary{ID: uid(), Session: session, At: int64(count - i), Code: 200,
			Duration: int64(count - i), Size: int64(count - i)}}
	}
	// One equal timestamp / duration pair straddles a page boundary.
	rows[24].At, rows[24].Duration = rows[25].At, rows[25].Duration
	if err := newEngine().importRows(root, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	e := newEngine()
	c := e.localReader(root)
	q := recordsQuery{SessionID: session, Source: closedHistory, Filter: recordFilter{Order: "duration"}, pageRequest: pageRequest{Limit: 25}}
	first := mustRecords(t, c, q)
	if first.Scanned != historyReadRows || first.Matched != historyReadRows || first.ScanComplete || first.Next == "" || len(first.Items) != 0 {
		t.Fatalf("published an unsorted prefix: %+v", first)
	}
	q.Cursor = first.Next
	for _, f := range []recordFilter{{Order: "size"}, {Order: "duration", Minutes: 5, NowMs: 1}, {Order: "duration", Query: "200"}} {
		changed := q
		changed.Filter = f
		if _, err := c.listRecords(t.Context(), changed); err != errReadCursor {
			t.Fatal("changed query reused cursor", err)
		}
	}
	entry := e.recordingIndex.scans[0]
	before := slices.Clone(entry.hits)
	// Cancel as we start materializing the globally sorted first page.
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	if _, err := c.listRecords(&cancelDuringRead{ctx, cancel, 25}, q); !errors.Is(err, context.Canceled) {
		t.Fatal("did not cancel read", err)
	}
	if len(e.reads.slots) != 0 || !slices.Equal(entry.hits, before) || entry.scanned != historyReadRows || entry.keys == nil {
		t.Fatal("cancellation published partial sort")
	}
	var got []string
	for q.Cursor != "" {
		page := mustRecords(t, c, q)
		if page.Version != first.Version || !page.ScanComplete || page.Incomplete || page.Matched != count || len(page.Items) == 0 {
			t.Fatal(page)
		}
		for _, item := range page.Items {
			got = append(got, item.Ref.RecordID)
		}
		q.Cursor = page.Next
	}
	if len(got) != count || entry.keys != nil || len(e.rows) != 0 || e.rev != 1 {
		t.Fatal("duplicate, retained sort scratch or opened working set")
	}
	for i, id := range got {
		j := i
		if i == 24 || i == 25 {
			j = 49 - i
		}
		if id != rows[j].ID {
			t.Fatalf("out of order at %d", i)
		}
	}
}

func TestQueryHistorySortCacheBudget(t *testing.T) {
	var cache recordIndexCache
	for _, key := range []string{"one", "two", "three"} {
		cache.historyScan(key, maxFrames, false, true)
	}
	first := cache.historyScan("one", maxFrames, true, true)
	if first == nil {
		t.Fatal("did not retain three queries")
	}
	cache.historyScan("four", maxFrames, false, true)
	if cache.historyScan("two", maxFrames, true, true) != nil || cache.historyScan("one", maxFrames, true, true) != first {
		t.Fatal("wrong LRU eviction")
	}
	cost := 0
	for _, entry := range cache.scans {
		cost += entry.reserved
	}
	if cost > historyCacheBytes {
		t.Fatal("unbounded history sort cache", cost)
	}
}

func TestQueryHistoryExactMetadataAndPartialSearch(t *testing.T) {
	e, root, id := newEngine(), t.TempDir(), uid()
	x := Exchange{Summary: Summary{ID: uid(), Session: id, At: 1, Method: "POST", Protocol: "HTTPS/3", Application: "DoH",
		Hits: []Hit{{Action: "response"}}, RequestAction: "修改放行", Code: 503, Path: "/a%2Fb?item=x", Comment: "备注", Highlight: "red",
		App: "demo", Duration: 72, Size: 20, CanReplay: true},
		Request:   &Message{Method: "POST", URL: "https://example.test/a%2Fb?item=x"},
		Delivered: &Message{Code: 202, Partial: true, Body: []byte("result")}}
	if err := e.importRows(root, []Exchange{x}, nil, nil); err != nil {
		t.Fatal(err)
	}
	filter := recordFilter{Category: "failures", Methods: []string{"POST"}, Protocols: []string{"DNS"}, Status: 2,
		Annotation: "red", Content: "modified", Breakpoint: true, WithParameters: true, Target: "demo",
		Scope: &[]query.Rule{{Address: "https://example.test/a%2Fb", Exact: true}}, Order: "oldest"}
	for _, source := range []string{workingSet, closedHistory} {
		q := recordsQuery{Source: source, SessionID: id, Filter: filter}
		page := mustRecords(t, e.localReader(root), q)
		if page.Matched != 1 || page.Items[0].ClientCode != 202 || page.PartialRecords != 1 || page.Incomplete {
			t.Fatal(source, page)
		}
		q.Filter.Text = &query.TextQuery{Term: "result", Scope: "responseBody"}
		page = mustRecords(t, e.localReader(root), q)
		if page.Matched != 1 || !page.Incomplete || !page.ScanComplete || page.PartialRecords != 1 {
			t.Fatal(source, page)
		}
		q.Filter.Text.Negative = true
		page = mustRecords(t, e.localReader(root), q)
		if page.Matched != 0 || !page.Incomplete {
			t.Fatal(source, page)
		}
	}
}

func TestQueryLegacyFrameMissingDerivedHTTPFields(t *testing.T) {
	e, root, session := newEngine(), t.TempDir(), uid()
	store, err := openStore(root, session)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(store.dir, 0700); err != nil {
		t.Fatal(err)
	}
	file, err := os.Create(filepath.Join(store.dir, "traffic"))
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	w := recordWriter{recordStore: store, f: file, seen: map[string]diskChecks{},
		meta: recordingStatus{ID: session, Limit: 1 << 20, Ended: 10}}
	// Bypass writeImport / putLocked, which normally compute these fields.
	x := Exchange{Summary: Summary{Session: session, ID: uid(), Method: "POST", Code: 503, Path: "/order"},
		Request: &Message{URL: "https://APP.example.test:443/order", Body: []byte("a=1"),
			Headers: http.Header{"Content-Type": {"application/x-www-form-urlencoded"}}},
		Response:  &Message{Headers: http.Header{"Content-Type": {"text/html"}}},
		Delivered: &Message{Code: 200, Body: []byte("ok"), Headers: http.Header{"Content-Type": {"application/json; charset=utf-8"}}}}
	if err := w.appendRow(x); err != nil {
		t.Fatal(err)
	}
	if err := store.writeMeta(w.meta); err != nil {
		t.Fatal(err)
	}
	reader := e.localReader(root)
	for _, filter := range []recordFilter{
		{Mime: "application/json"}, {WithParameters: true}, {Query: "https://app.example.test"},
		{Scope: &[]query.Rule{{Address: "https://app.example.test/order"}}, Order: "newest"},
		{Site: &query.Site{Origin: "https://app.example.test"}, Mime: "application/json",
			Text: &query.TextQuery{Term: "ok", Scope: "responseBody"}, WithParameters: true, Order: "size"},
	} {
		page := mustRecords(t, reader, recordsQuery{SessionID: session, Source: closedHistory, Filter: filter})
		if page.Matched != 1 || page.Items[0].ClientCode != 200 || page.Items[0].Ref.RecordID != x.ID || page.Incomplete {
			t.Fatal(filter, page)
		}
	}
	if len(e.rows) != 0 || e.rev != 1 {
		t.Fatal("opened history in the working set")
	}
}

func TestQueryDefaultOrderAndLegacyStreaming(t *testing.T) {
	e, root, session := newEngine(), t.TempDir(), uid()
	rows := []Exchange{
		{Summary: Summary{ID: uid(), Session: session, At: 90, Code: 200, Method: "GET"}},
		{Summary: Summary{ID: uid(), Session: session, At: 10, Code: 200, Method: "GET"}},
		{Summary: Summary{ID: uid(), Session: session, At: 90, Code: 200, Method: "GET"}},
		{Summary: Summary{ID: uid(), Session: session, At: 5, Code: 200, Method: "GET"}},
	}
	if err := e.importRows(root, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	reader := e.localReader(root)
	for _, filter := range []recordFilter{{Order: "newest"}, {Category: "all"}, {Methods: []string{"GET"}}, {Status: 2}} {
		for _, source := range []string{workingSet, closedHistory} {
			q := recordsQuery{SessionID: session, Source: source, Filter: filter, pageRequest: pageRequest{Limit: 1}}
			for i, position := range []int{2, 0, 1, 3} {
				p := mustRecords(t, reader, q)
				if p.Matched != 4 || len(p.Items) != 1 || p.Items[0].Ref.RecordID != rows[position].ID || (i == 3) != (p.Next == "") {
					t.Fatal(filter, source, i, p)
				}
				q.Cursor = p.Next
			}
		}
	}
	q := recordsQuery{SessionID: session, Source: closedHistory, Filter: recordFilter{UpstreamCode: new(200)}, pageRequest: pageRequest{Limit: 1}}
	if p := mustRecords(t, reader, q); p.Scanned != 1 || p.Items[0].Ref.RecordID != rows[3].ID {
		t.Fatal(p)
	}
}

// Includes the Android selection JSON in both directions. The Android test
// separately counts actual Bridge invocations at 1, 80 and 500 records.
func BenchmarkQuerySnapshot(b *testing.B) {
	e, session := newEngine(), uid()
	for n := range rowLimit {
		x := e.record(flow{Protocol: "HTTPS/2", Host: "api.example.test"}, session)
		x.Method, x.Path, x.State, x.At, x.Code = "GET", "/v2/orders?x=1", "已完成", int64(n), 200
		x.Request = &Message{Method: x.Method, URL: "https://api.example.test" + x.Path}
		if n%6 == 2 {
			x.Code = 503
		}
		e.put(x)
	}
	e.snapshotFor(0, true)
	for _, test := range []struct {
		name    string
		filter  recordFilter
		matched int
	}{
		{"Failures", recordFilter{Category: "failures"}, 83},
		{"Scope", recordFilter{Scope: &[]query.Rule{{Address: "example.test/v2", Subdomains: true}}, Methods: []string{"GET"}, WithParameters: true}, 500},
		{"Keyword", recordFilter{Query: "absent", Order: "size"}, 0},
	} {
		b.Run(test.name, func(b *testing.B) {
			raw, err := json.Marshal(snapshotQuery{Revision: e.rev, SessionID: session, Filter: test.filter})
			if err != nil {
				b.Fatal(err)
			}
			for b.Loop() {
				out, err := e.selectSnapshot(raw)
				if err != nil || out.Matched != test.matched {
					b.Fatal(err, out.Matched)
				}
				if _, err := json.Marshal(out); err != nil {
					b.Fatal(err)
				}
			}
		})
	}
}

// One iteration starts with an empty engine and walks three interleaved
// queries over the same full archive. Use -benchtime=1x. Timestamps come
// in pairs and the fastest and slowest requests are adjacent on disk.
func BenchmarkQueryHistoryMaxFrames(b *testing.B) {
	root, session := b.TempDir(), uid()
	rows := make([]Exchange, maxFrames)
	for i := range rows {
		rows[i] = Exchange{Summary: Summary{ID: uid(), Session: session, Method: "GET", Code: 200,
			At: int64(i/2 + 1), Duration: int64(maxFrames - (i+maxFrames/2)%maxFrames)}}
	}
	if err := newEngine().importRows(root, rows, nil, nil); err != nil {
		b.Fatal(err)
	}
	for b.Loop() {
		reader := newEngine().localReader(root)
		cases := []struct {
			order  string
			index  func(int) int
			cursor string
			seen   int
		}{
			{order: "newest", index: func(i int) int { return maxFrames - 1 - i }},
			{order: "oldest", index: func(i int) int { return i }},
			{order: "duration", index: func(i int) int { return (i + maxFrames/2) % maxFrames }},
		}
		requests := 0
		for pending := true; pending; {
			pending = false
			for i := range cases {
				tc := &cases[i]
				if tc.seen == maxFrames {
					continue
				}
				q := recordsQuery{Source: closedHistory, SessionID: session, Filter: recordFilter{Order: tc.order},
					pageRequest: pageRequest{Cursor: tc.cursor}}
				page, err := reader.listRecords(b.Context(), q)
				requests++
				if err != nil || page.Total != maxFrames || page.Incomplete || len(page.Items) != 0 && !page.ScanComplete {
					b.Fatal(tc.order, page.Scanned, err)
				}
				for _, item := range page.Items {
					if tc.seen >= maxFrames || item.Ref.RecordID != rows[tc.index(tc.seen)].ID {
						b.Fatal(tc.order, "incorrect ID at", tc.seen)
					}
					tc.seen++
				}
				tc.cursor = page.Next
				if tc.cursor == "" && (tc.seen != maxFrames || page.Matched != maxFrames) ||
					tc.cursor != "" && tc.seen == maxFrames {
					b.Fatal(tc.order, tc.seen, page.Matched)
				}
				pending = pending || tc.cursor != ""
			}
		}
		b.ReportMetric(float64(requests), "requests/op")
	}
}

func TestQueryAlternateOrderedArchivePages(t *testing.T) {
	// Long previews force a byte-budget boundary before the row budget.
	// All three readers must finish the scan before emitting any results.
	const count = historyReadBytes/bodyLimit + 1
	client, rows := readArchive(t, count, []byte(strings.Repeat("x", bodyLimit-6)+"needle"))
	session := rows[0].Session
	cases := []struct {
		filter recordFilter
		want   []Exchange
		got    []string
		cursor string
		done   bool
	}{
		{filter: recordFilter{Order: "oldest", Methods: []string{"GET"}}, want: rows},
		{filter: recordFilter{Order: "duration", Text: &query.TextQuery{Term: "needle", Scope: "responseBody"}}, want: slices.Clone(rows)},
		{filter: recordFilter{Order: "size", Status: 2}, want: slices.Clone(rows[1:])},
	}
	slices.Reverse(cases[1].want)
	slices.Reverse(cases[2].want)
	var version string
	for n := 0; n < len(rows); n++ {
		pending := false
		for i := range cases {
			tc := &cases[i]
			if tc.done {
				continue
			}
			q := recordsQuery{SessionID: session, Source: closedHistory, Filter: tc.filter, pageRequest: pageRequest{Cursor: tc.cursor, Limit: 24}}
			page := mustRecords(t, client, q)
			if version == "" {
				version = page.Version
			}
			if page.Version != version || page.Incomplete || n == 0 && (page.ScanComplete || page.Next == "" || len(page.Items) != 0 || page.Scanned >= count) {
				t.Fatalf("scan %d step %d: %+v", i, n, page)
			}
			for _, x := range page.Items {
				tc.got = append(tc.got, x.Ref.RecordID)
			}
			tc.cursor = page.Next
			tc.done = tc.cursor == ""
			if tc.done && (!page.ScanComplete || page.Matched != len(tc.want)) {
				t.Fatal(i, page)
			}
			pending = pending || !tc.done
		}
		if !pending {
			break
		}
	}
	for i, tc := range cases {
		if !tc.done || len(tc.got) != len(tc.want) {
			t.Fatal("incomplete", i, len(tc.got))
		}
		for j, x := range tc.want {
			if tc.got[j] != x.ID {
				t.Fatal("wrong order", i, j)
			}
		}
	}
	if len(client.e.rows) != 0 || len(client.e.reads.slots) != 0 {
		t.Fatal("retained rows or reader slot")
	}
}

func TestQueryWorkingScratchIsolation(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	first, second := importShop(t, e, root), importShop(t, e, root)
	request := func(session string) recordsQuery {
		return recordsQuery{SessionID: session, Source: workingSet, Filter: recordFilter{Query: "page=2"}}
	}
	assertCleared := func() {
		t.Helper()
		if count := len(e.reads.buffers); count < 1 || count > 2 {
			t.Fatal("scratch count", count)
		}
		for len(e.reads.buffers) > 0 {
			scratch := <-e.reads.buffers
			if len(scratch) != 0 || cap(scratch) > rowLimit {
				t.Fatal("unbounded scratch")
			}
			for _, row := range scratch[:cap(scratch)] {
				if row != (query.Row{}) {
					t.Fatal("retained a record after the request")
				}
			}
		}
	}
	old := mustRecords(t, e.localReader(root), request(first))
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	if _, err := e.localReader(root).listRecords(&cancelDuringRead{ctx, cancel, 4}, request(second)); !errors.Is(err, context.Canceled) {
		t.Fatal("expected cancellation", err)
	}
	assertCleared()
	var readers sync.WaitGroup
	for i := range 8 {
		session := []string{first, second}[i%2]
		c := readClient{e: e, root: root, grant: uid(), sessions: map[string]bool{session: true}, queryFields: []string{"targets", "annotations"}}
		readers.Go(func() {
			for range 12 {
				page, err := c.listRecords(t.Context(), request(session))
				if err != nil || page.Matched != 2 || len(page.Items) != 2 || page.Items[0].Ref.SessionID != session || page.Items[1].Ref.SessionID != session {
					t.Error("crossed reader snapshots", session, page, err)
					return
				}
			}
		})
	}
	readers.Wait()
	assertCleared()
	if !reflect.DeepEqual(old, mustRecords(t, e.localReader(root), request(first))) {
		t.Fatal("returned page mutated after reuse")
	}
}

func TestDisplayedSnapshotSurvivesEvictionUntilMerge(t *testing.T) {
	e := newEngine()
	session := importShop(t, e, t.TempDir())
	view := e.snapshotFor(0, true).(map[string]any)
	base := view["Rev"].(int64)
	failed := e.order[2]
	q := snapshotQuery{Displayed: true, Revision: base, SessionID: session, Filter: recordFilter{Category: "failures"}}
	raw, _ := json.Marshal(q)
	report := snapshotAnalysis{Displayed: true, Revision: base, SessionID: session, IDs: []string{failed}, Kind: "overview"}
	e.mu.Lock()
	e.evictLocked(2)
	e.mu.Unlock()
	// Cancel the first merge, then request a fresh delta from the same base.
	var latest int64
	for i := 1; i <= 2; i++ {
		e.put(e.record(flow{}, session))
		delta := e.snapshotFor(base, true).(map[string]any)
		latest = delta["Rev"].(int64)
		if len(delta["Rows"].([]androidSummary)) != i || slices.Contains(delta["Order"].([]string), failed) {
			t.Fatal("unexpected delta or evicted row")
		}
		got, err := e.selectSnapshot(raw)
		if err != nil || !slices.Equal(got.IDs, []string{failed}) {
			t.Fatalf("displayed selection changed: %+v %v", got, err)
		}
		summary, err := e.analyzeSnapshot(t.Context(), report)
		if err != nil || summary.Overview.Failures != 1 || summary.Revision != base {
			t.Fatalf("displayed analysis changed: %+v %v", summary, err)
		}
	}
	if e.snapshotFor(latest, true) != nil {
		t.Fatal("unchanged snapshot produced a delta")
	}
	if _, err := e.selectSnapshot(raw); err != errReadRevision {
		t.Fatal("kept obsolete selection after publication", err)
	}
	if _, err := e.analyzeSnapshot(t.Context(), report); err != errReadRevision {
		t.Fatal("kept obsolete analysis after publication", err)
	}
}

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"reflect"
	"slices"
	"strings"
	"testing"

	"dev.axiomcap/engine/internal/query"
)

func mustAnalyze(t *testing.T, c readClient, q analysisQuery) analysisPage {
	t.Helper()
	page, err := c.analyzeRecords(t.Context(), q)
	if err != nil || page.InstanceID != c.e.reads.instance || page.SessionID != q.SessionID || page.Source != q.Source ||
		page.Version == "" || page.Scanned > page.Total || page.Matched > page.Scanned || (page.Report == nil) != (page.Next != "") {
		t.Fatalf("analysis %+v: %+v %v", q, page, err)
	}
	return page
}

func TestAnalysisShop(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id := importShop(t, e, root)
	client := e.localReader(root)
	shop := baseline(t).Shop
	ref := recordRef{e.reads.instance, id, e.order[2]}
	before := e.snapshot(0)
	var working *analysisReport
	for _, source := range []string{workingSet, closedHistory} {
		req := recordsQuery{Source: source, SessionID: id, pageRequest: pageRequest{Limit: 1}}
		list := mustRecords(t, client, req)
		req.Limit = 5
		q := analysisQuery{recordsQuery: req, Version: list.Version, Ref: &ref}
		page := mustAnalyze(t, client, q)
		report := page.Report
		if page.Incomplete || !page.ScanComplete || page.Matched != 6 || page.Scanned != 6 || report.HTTP != 6 ||
			report.Failures != 1 || report.Sites.Origins != shop.Origins || report.Sites.Routes != shop.Routes ||
			report.Latency.Count != 6 || *report.Latency.P50 != shop.P50Ms || *report.Latency.P95 != shop.P95Ms ||
			report.Span != 2004 || report.Start != shop.StartMs || report.Ranked[0].ID != ref.RecordID ||
			len(report.Ranked) != 5 || report.Ranked[0].Duration != 910 || report.Diagnosis["failure"].IDs[0] != ref.RecordID {
			t.Fatal(page, report)
		}
		if working != nil && !reflect.DeepEqual(report, working) {
			t.Fatalf("source difference: %+v vs %+v", report, working)
		}
		working = report
		for _, tc := range []struct {
			group query.Group
			want  []int
		}{
			{report.Relations.SameRoute, shop.SameRoute}, {report.Relations.LaterSameTarget, shop.LaterSameTarget},
		} {
			if tc.group.Count != len(tc.want) || len(tc.group.IDs) != len(tc.want) {
				t.Fatal(tc)
			}
			for i, n := range tc.want {
				if tc.group.IDs[i] != e.order[n-1] {
					t.Fatal(tc)
				}
			}
		}
		for _, tc := range shopQueries(t) {
			q.Filter = tc.Filter
			q.Limit = 1
			page := mustAnalyze(t, client, q)
			if page.Matched != len(tc.IDs) || page.Report.Latency.Count != len(tc.IDs) || len(page.Report.Ranked) > 1 ||
				page.Report.Relations.SameRoute.Count != 3 || page.Report.Relations.LaterSameTarget.IDs[0] != e.order[3] {
				t.Fatalf("%s %s: %+v %+v", source, tc.Name, page, page.Report)
			}
		}
		q.Version = "old"
		if _, err := client.analyzeRecords(t.Context(), q); err != errReadRevision {
			t.Fatal(err)
		}
	}
	if !reflect.DeepEqual(before, e.snapshot(0)) {
		t.Fatal("analysis changed the working set")
	}
}

func TestAnalysisSnapshot(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	session := importShop(t, e, root)
	importShop(t, e, root)
	view := e.snapshotFor(0, true).(map[string]any)
	q := snapshotAnalysis{Revision: view["Rev"].(int64), SessionID: session, IDs: slices.Clone(e.order[:6])}
	slices.Reverse(q.IDs)
	run := func(kind string) snapshotReport {
		t.Helper()
		q.Kind = kind
		raw, _ := json.Marshal(q)
		result, err := e.execute(command{Op: "snapshot_analyze", Read: raw}, nil)
		if err != nil {
			t.Fatal(err)
		}
		return result.(snapshotReport)
	}
	if out := run("overview"); out.Overview.Failures != 1 || out.Overview.Ranked[0].ID != e.order[2] {
		t.Fatal(out)
	}
	if out := run("timeline"); len(out.Routes) != 3 || out.Routes[0].Scope.Path != "/v2/items" || out.Routes[0].Count != 4 {
		t.Fatal(out)
	}
	if out := run("diagnosis"); out.Diagnosis["failure"].IDs[0] != e.order[2] {
		t.Fatal(out)
	}
	q.RecordID = e.order[2]
	if out := run("relations"); out.Relations.SameRoute.Count != 3 {
		t.Fatal(out)
	}
	q.Term = " get /v2/items "
	if out := run("sites"); len(out.Sites) != 1 || out.Sites[0].Count != 4 {
		t.Fatal(out)
	}
	q.IDs = q.IDs[:1]
	if out := run("overview"); out.Overview.HTTP != 1 || out.Overview.Failures != 0 {
		t.Fatal(out)
	}
	q.IDs = []string{}
	if out := run("overview"); out.Overview.HTTP != 0 || out.Overview.Latency.Count != 0 {
		t.Fatal(out)
	}
	for _, ids := range [][]string{{e.order[6]}, {e.order[0], e.order[0]}} {
		q.IDs = ids
		if _, err := e.analyzeSnapshot(t.Context(), q); err != errReadRevision {
			t.Fatal("accepted foreign or duplicate ID", err)
		}
	}
	q.IDs = e.order[:1]
	e.put(e.record(flow{}, session))
	run("overview")
	e.snapshotFor(0, true)
	if _, err := e.analyzeSnapshot(t.Context(), q); err != errReadRevision {
		t.Fatal(err)
	}
}

func TestAnalysisContinuationAndCoverage(t *testing.T) {
	for _, tc := range []struct {
		name  string
		count int
		body  []byte
	}{
		{"rows", historyReadRows + 1, nil}, {"bytes", historyReadBytes/bodyLimit + 1, bytes.Repeat([]byte("x"), bodyLimit)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c, rows := readArchive(t, tc.count, tc.body)
			q := analysisQuery{recordsQuery: recordsQuery{SessionID: rows[0].Session, Source: closedHistory}}
			first := mustAnalyze(t, c, q)
			if first.Next == "" || first.Report != nil || first.ScanComplete || first.Scanned == 0 || first.Scanned >= tc.count {
				t.Fatal(first)
			}
			q.Cursor = first.Next
			wrong := q
			wrong.IncludeContext = true
			if _, err := c.analyzeRecords(t.Context(), wrong); err != errReadCursor {
				t.Fatal("cursor accepted a context change", err)
			}
			wrong = q
			wrong.Filter.Status = 2
			if _, err := c.analyzeRecords(t.Context(), wrong); err != errReadCursor {
				t.Fatal(err)
			}
			other := c
			other.clientID = uid()
			if _, err := other.analyzeRecords(t.Context(), q); err != errReadCursor {
				t.Fatal(err)
			}
			ctx, cancel := context.WithCancel(t.Context())
			cancel()
			if _, err := c.analyzeRecords(ctx, q); !errors.Is(err, context.Canceled) {
				t.Fatal(err)
			}
			end := mustAnalyze(t, c, q)
			if !end.ScanComplete || end.Incomplete || end.Next != "" || end.Version != first.Version || end.Matched != tc.count ||
				end.Report.Outcomes.KnownNonFailures != tc.count-1 || end.Report.Outcomes.ConfirmedFailures != 1 ||
				end.Report.Latency.Count != tc.count || end.Report.Failures != 1 || end.Report.Diagnosis["failure"].IDs[0] != rows[0].ID {
				t.Fatal(end)
			}
			if len(c.e.reads.analyses) != 0 || len(c.e.rows) != 0 {
				t.Fatal("retained finished scan or opened history")
			}
			if _, err := c.analyzeRecords(t.Context(), q); err != errReadCursor {
				t.Fatal("reused cursor", err)
			}
		})
	}
}

func TestAnalysisRemoteGrants(t *testing.T) {
	d := startRemoteTest(t)
	id := importShop(t, d.e, d.root)
	other := importShop(t, d.e, d.root)
	web, ai := d.pair("web"), d.pair("mcp")
	for _, source := range []string{workingSet, closedHistory} {
		q := analysisQuery{recordsQuery: recordsQuery{SessionID: id, Source: source}}
		var basic analysisPage
		raw := d.post(ai, "records_analyze", q, 200, &basic)
		if basic.Report.Sites == nil || basic.Report.Messages == nil || basic.Report.HTTP != 6 ||
			strings.Contains(raw, "shop.example.test") || strings.Contains(raw, "/v2/items") {
			t.Fatal(raw)
		}
		display := q
		display.IncludeContext, display.Version = true, basic.Version
		var labeled analysisPage
		raw = d.post(ai, "records_analyze", display, 200, &labeled)
		sites := labeled.Report.Sites
		first := sites.TopRoutes[0]
		if sites.TopSites[0].Host != "shop.example.test" || first.Host != "shop.example.test" ||
			first.Method != "GET" || first.Path != "/v2/items" || first.Count != 4 || first.Masked ||
			first.ID != basic.Report.Sites.TopRoutes[0].ID || first.OriginID != basic.Report.Sites.TopRoutes[0].OriginID ||
			labeled.Version != basic.Version || labeled.Matched != basic.Matched || strings.Contains(raw, "page=") {
			t.Fatal(source, raw)
		}
		q.Ref = &recordRef{d.e.reads.instance, id, d.e.order[2]}
		d.post(ai, "records_analyze", q, 200, nil)
		var result analysisPage
		raw = d.post(web, "records_analyze", q, 200, &result)
		if result.Report.Sites.Origins != 2 || result.Report.Relations.SameRoute.Count != 3 || result.Report.Messages == nil ||
			strings.Contains(raw, "/v2/items") || strings.Contains(raw, "page=") {
			t.Fatal(raw)
		}
		q.Filter.Text = &query.TextQuery{Term: "test", Scope: "responseBody"}
		d.post(web, "records_analyze", q, 200, nil)
		q.Filter = recordFilter{}
		q.Ref.SessionID = other
		d.post(web, "records_analyze", q, 404, nil)
		q.Ref.SessionID = id
		q.Ref.RecordID = d.e.order[6]
		d.post(web, "records_analyze", q, 404, nil)
		q.SessionID = other
		d.post(web, "records_analyze", q, 404, nil)
	}
	d.post(web, "snapshot_analyze", "{}", 404, nil)
	d.post(web, "records_analyze", `{"sessionId":"`+id+`","source":"workingSet","ref":null}`, 400, nil)
	d.host(command{Op: "remoteRevoke", ID: web.id})
	d.post(web, "records_analyze", "{}", 401, nil)
}

func TestAnalysisPathLabels(t *testing.T) {
	for _, tc := range []struct {
		raw, want         string
		masked, truncated bool
	}{
		{"/v1/a%2Fb//items/?q=private", "/v1/a%2Fb//items/", false, false},
		{"/v1/users/42/7a931783-8cc5-49b8-b51c-bb5b74f30ab2#private", "/v1/users/{id}/{id}", true, false},
		{"/token/short/%61uth/abc?password=private", "/token/{hidden}/%61uth/{hidden}", true, false},
		{"/token//value", "/token//{hidden}", true, false},
		{"/id/" + strings.Repeat("a", 48), "/id/{hidden}", true, false},
		{"/email/name%40example.org", "/email/{hidden}", true, false},
		{"/v1/" + strings.Repeat("x", 300), "/v1/…", false, true},
	} {
		path, masked, truncated := analysisPath(tc.raw)
		if path != tc.want || masked != tc.masked || truncated != tc.truncated {
			t.Errorf("%q: %q, masked=%v truncated=%v", tc.raw, path, masked, truncated)
		}
	}
}

func TestLiveAnalysisContextUsesPinnedSnapshot(t *testing.T) {
	c := liveReader(t)
	e := c.e
	first := liveRow(e, 0)
	e.put(first)
	q := analysisQuery{recordsQuery: recordsQuery{SessionID: e.session, Source: liveHistory}, IncludeContext: true}
	page := mustAnalyze(t, c, q)
	q.Version = page.Version
	e.put(liveRow(e, 1))
	again := mustAnalyze(t, c, q)
	route := again.Report.Sites.TopRoutes[0]
	if !reflect.DeepEqual(again.Report, page.Report) || again.Matched != 1 ||
		route.Host != "local.test" || route.ID != first.ID || route.Path != "/test/{id}" || !route.Masked {
		t.Fatalf("unexpected label or snapshot: %+v", route)
	}
}

func TestAnalysisEvictionAndAbandonedScan(t *testing.T) {
	c, rows := readArchive(t, historyReadRows+5, nil)
	id := rows[0].Session
	q := analysisQuery{recordsQuery: recordsQuery{SessionID: id, Source: closedHistory}}
	var cursors []string
	for i := range 4 {
		q.Filter.SinceMs = int64(i)
		page := mustAnalyze(t, c, q)
		cursors = append(cursors, page.Next)
	}
	if len(c.e.reads.analyses) != 3 {
		t.Fatal("unbounded cache")
	}
	q.Filter.SinceMs = 0
	q.Cursor = cursors[0]
	if _, err := c.analyzeRecords(t.Context(), q); err != errReadCursor {
		t.Fatal(err)
	}
	for i := 1; i < 3; i++ {
		q.Cursor = cursors[i]
		q.Filter.SinceMs = int64(i)
		if end := mustAnalyze(t, c, q); end.Matched != len(rows)-i+1 || end.Report == nil {
			t.Fatal(end)
		}
	}
	c.e.reads.dropAnalyses(c.clientID)
	if len(c.e.reads.analyses) != 0 {
		t.Fatal("abandoned progress")
	}
	q.Cursor = cursors[3]
	q.Filter.SinceMs = 3
	if _, err := c.analyzeRecords(t.Context(), q); err != errReadCursor {
		t.Fatal(err)
	}
}

func TestAnalysisEdgesAgreeAcrossSources(t *testing.T) {
	e, root, session := newEngine(), t.TempDir(), uid()
	original := uid()
	rows := []Exchange{
		{Summary: Summary{ID: original, Code: 503, DeliveredCode: 200, State: "已修改", WaitMs: 700, Duration: 30, ScriptRuns: []scriptRun{{Result: "跳过"}}}},
		{Summary: Summary{ID: uid(), Code: 200, State: "已完成", Simulation: &simulation{}, Duration: 450}},
		{Summary: Summary{ID: uid(), Code: 200, State: "已完成", TimingMissing: true, Duration: 500}},
		{Summary: Summary{ID: uid(), DeliveredCode: 403, State: "已阻断"}},
		{Summary: Summary{ID: uid(), Code: 200, State: "已完成", GRPCStatus: "7", Duration: 0}},
		{Summary: Summary{ID: uid(), Parent: original, Code: 201, State: "已完成", Duration: 10}},
	}
	for i := range rows {
		x := &rows[i]
		x.At, x.Method, x.Session, x.Path = int64(i+1), "GET", session, "/p?q"
		x.Request = &Message{Method: x.Method, URL: "https://test.example/p?q"}
		x.describeHistory()
	}
	if err := e.importRows(root, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	c := e.localReader(root)
	for _, source := range []string{workingSet, closedHistory} {
		q := analysisQuery{recordsQuery: recordsQuery{SessionID: session, Source: source}, Ref: &recordRef{e.reads.instance, session, original}}
		r := mustAnalyze(t, c, q).Report
		if r.Failures != 2 || r.Latency.Count != 3 || *r.Latency.P50 != 10 || *r.Latency.P95 != 30 ||
			r.Span != 730 || r.Diagnosis["skipped"].Count != 1 || r.Diagnosis["captured"].Count != 5 ||
			r.Relations.Replays.Count != 1 || r.Relations.SameRoute.Count != 4 {
			t.Fatal(source, r, r.Relations)
		}
	}
}

// Run with -benchtime=1x. Each call must respect the same per-read limits
// as records_list. The last batch must still include the first measurement.
func BenchmarkAnalysisHistoryMaxFrames(b *testing.B) {
	root, session := b.TempDir(), uid()
	rows := make([]Exchange, maxFrames)
	for i := range rows {
		rows[i] = Exchange{Summary: Summary{ID: uid(), Session: session, Method: "GET", Code: 200, State: "已完成",
			At: int64(i + 1), Duration: int64(maxFrames - i), Path: "/orders?item=1"}, Request: &Message{Method: "GET", URL: "https://example.test/orders?item=1"}}
	}
	anchor := rows[0].ID
	if err := newEngine().importRows(root, rows, nil, nil); err != nil {
		b.Fatal(err)
	}
	rows = nil
	for b.Loop() {
		c := newEngine().localReader(root)
		q := analysisQuery{recordsQuery: recordsQuery{Source: closedHistory, SessionID: session}, Ref: &recordRef{c.e.reads.instance, session, anchor}}
		for n := 1; ; n++ {
			page, err := c.analyzeRecords(b.Context(), q)
			if err != nil || page.Incomplete || page.Total != maxFrames {
				b.Fatal(n, page, err)
			}
			q.Cursor = page.Next
			if q.Cursor != "" {
				continue
			}
			r := page.Report
			if !page.ScanComplete || r.Latency.Count != maxFrames || *r.Latency.P50 != maxFrames/2 || *r.Latency.P95 != maxFrames*95/100 ||
				r.Ranked[0].ID != anchor || r.Sites.Routes != 1 || r.Relations.SameRoute.Count != maxFrames-1 {
				b.Fatalf("complete=%t count=%d P50=%v P95=%v first=%s routes=%d related=%d", page.ScanComplete, r.Latency.Count, *r.Latency.P50, *r.Latency.P95, r.Ranked[0].ID, r.Sites.Routes, r.Relations.SameRoute.Count)
			}
			b.ReportMetric(float64(n), "requests/op")
			break
		}
	}
}

func TestAnalysisCancelAndResumeWithRelations(t *testing.T) {
	c, rows := readArchive(t, historyReadRows+100, nil)
	q := analysisQuery{recordsQuery: recordsQuery{SessionID: rows[0].Session, Source: closedHistory}, Ref: &recordRef{c.e.reads.instance, rows[0].Session, rows[0].ID}}
	initial := mustAnalyze(t, c, q)
	q.Cursor = initial.Next
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	if _, err := c.analyzeRecords(&cancelDuringRead{ctx, cancel, 40}, q); !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
	if len(c.e.reads.slots) != 0 || len(c.e.reads.analyses) != 1 || c.e.reads.analyses[0].Scanned != initial.Scanned {
		t.Fatal("committed a canceled batch")
	}
	end := mustAnalyze(t, c, q)
	if end.Report.Latency.Count != len(rows) || end.Matched != len(rows) || !end.ScanComplete || end.Next != "" {
		t.Fatal(end)
	}
}

func TestAnalysisConcurrentCursorAndRevision(t *testing.T) {
	c, rows := readArchive(t, historyReadRows+1, nil)
	q := analysisQuery{recordsQuery: recordsQuery{SessionID: rows[0].Session, Source: closedHistory}}
	initial := mustAnalyze(t, c, q)
	q.Cursor = initial.Next
	results := make(chan error, 2)
	for range 2 {
		go func() {
			p, err := c.analyzeRecords(t.Context(), q)
			if err == nil && (p.Report == nil || p.Report.Latency.Count != len(rows)) {
				t.Error("invalid final count")
			}
			results <- err
		}()
	}
	first, second := <-results, <-results
	if first == nil {
		first, second = second, first
	}
	if second != nil || first != errReadBusy && first != errReadCursor {
		t.Fatalf("one step committed twice: %v %v", first, second)
	}
	q.Cursor = ""
	q.Cursor = mustAnalyze(t, c, q).Next
	store, err := openStore(c.root, q.SessionID)
	if err != nil {
		t.Fatal(err)
	}
	m, err := store.metadata()
	if err != nil {
		t.Fatal(err)
	}
	m.Missed++
	if err := store.writeMeta(m); err != nil {
		t.Fatal(err)
	}
	if _, err := c.analyzeRecords(t.Context(), q); err != errReadCursor {
		t.Fatal("resumed across metadata versions", err)
	}
	c.e.reads.dropAnalyses(c.clientID)
}

func TestAnalysisRevokeDiscardsOnlyThatPeer(t *testing.T) {
	d := startRemoteTest(t)
	id := uid()
	rows := make([]Exchange, historyReadRows+1)
	for i := range rows {
		rows[i] = Exchange{Summary: Summary{ID: uid(), Session: id, Code: 200, At: int64(i + 1)}}
	}
	if err := d.e.importRows(d.root, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	web, ai := d.pair("web"), d.pair("mcp")
	q := analysisQuery{recordsQuery: recordsQuery{SessionID: id, Source: closedHistory}}
	start := func(peer testPeer) string {
		var page analysisPage
		d.post(peer, "records_analyze", q, 200, &page)
		if page.Report != nil || page.Next == "" {
			t.Fatal(page)
		}
		return page.Next
	}
	left, right := start(web), start(ai)
	d.host(command{Op: "remoteRevoke", ID: web.id})
	d.e.reads.mu.Lock()
	pending := len(d.e.reads.analyses)
	d.e.reads.mu.Unlock()
	if pending != 1 {
		t.Fatal("revoked progress", pending)
	}
	q.Cursor = left
	d.post(web, "records_analyze", q, 401, nil)
	d.post(ai, "records_analyze", q, 409, nil)
	q.Cursor = right
	var end analysisPage
	d.post(ai, "records_analyze", q, 200, &end)
	if !end.ScanComplete || end.Matched != len(rows) || end.Report == nil {
		t.Fatal(end)
	}
}

func TestAnalysisOutcomesUseMatchesAndReasonsUseScan(t *testing.T) {
	e, root, session := newEngine(), t.TempDir(), uid()
	rows := []Exchange{
		{Summary: Summary{Method: "GET", Code: 200, Partial: true}},
		{Summary: Summary{Method: "GET", Code: 301}},
		{Summary: Summary{Method: "POST", Code: 200, Application: "gRPC"}},
		{Summary: Summary{Method: "POST", Code: 200, Application: "gRPC", GRPCStatus: "7"}},
		{Summary: Summary{Protocol: "TLS"}},
	}
	for i := range rows {
		x := &rows[i]
		x.ID, x.At, x.Session = uid(), int64(i+1), session
		if x.Method != "" {
			x.Request = &Message{Method: x.Method, URL: "https://example.test/items"}
			x.Response = &Message{Code: x.Code, Partial: x.Partial}
		}
		x.describeHistory()
	}
	if err := e.importRows(root, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	for _, source := range []string{workingSet, closedHistory} {
		q := analysisQuery{recordsQuery: recordsQuery{SessionID: session, Source: source}}
		c := e.localReader(root)
		for _, filtered := range []bool{false, true} {
			want := analysisOutcomes{ConfirmedFailures: 1, KnownNonFailures: 2, Unknown: 2, PartialRecords: 1, EncryptedConnections: 1}
			if filtered {
				q.Filter.Methods = []string{"GET"}
				want = analysisOutcomes{KnownNonFailures: 2, PartialRecords: 1}
			}
			page := mustAnalyze(t, c, q)
			if !page.Incomplete || !slices.Equal(page.IncompleteReasons, []string{"unknownOutcome"}) ||
				page.PartialRecords != 1 || page.UnknownFailures != 2 || page.Report.Outcomes != want || page.Report.Failures != want.ConfirmedFailures {
				t.Fatal(source, filtered, page, page.Report.Outcomes)
			}
		}
	}
}

func TestAnalysisIncompleteReasons(t *testing.T) {
	p := analysisProgress{recordCoverage: recordCoverage{PartialRecords: 3}}
	if len(p.incompleteReasons(false)) != 0 || !slices.Equal(p.incompleteReasons(true), []string{"partialSearch"}) {
		t.Fatal(p)
	}
	p.Incomplete = true
	if !slices.Equal(p.incompleteReasons(false), []string{"sourceGap"}) {
		t.Fatal(p)
	}
	p.Missed, p.BodyMisses, p.Unreadable, p.StreamsLimited = new(1), new(2), 3, true
	if !slices.Equal(p.incompleteReasons(false), []string{"recordingMissed", "bodyMisses", "streamsLimited", "unreadable"}) {
		t.Fatal(p)
	}
}

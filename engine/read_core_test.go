package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/query"
)

func mustRecords(t *testing.T, c readClient, q recordsQuery) recordsPage {
	t.Helper()
	p, err := c.listRecords(t.Context(), q)
	if err != nil {
		t.Fatalf("%+v: %v", q, err)
	}
	if len(p.Items) > q.size() || p.Version == "" || p.Source != q.Source || p.Scanned > p.Total ||
		p.Matched > p.Scanned || p.ScanComplete && p.Scanned != p.Total {
		t.Fatalf("inconsistent page: %+v", p)
	}
	return p
}

func TestReadShopInBothSources(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id := importShop(t, e, root)
	c := e.localReader(root)
	shop := baseline(t).Shop
	caps := c.capabilities()
	if caps.InstanceID == "" || caps.MaxPageSize != readPageLimit || caps.RowLimit != rowLimit ||
		caps.WeightLimit != byteLimit || caps.InstanceID == newEngine().reads.instance {
		t.Fatal(caps)
	}
	before := e.snapshot(0)
	var ref recordRef
	for _, source := range []string{workingSet, closedHistory} {
		q := recordsQuery{Source: source, SessionID: id}
		page := mustRecords(t, c, q)
		if len(page.Items) != len(shop.Rows) || !page.ScanComplete || page.Incomplete || page.Next != "" {
			t.Fatal(page)
		}
		var failures []int
		for i, item := range page.Items {
			n := shop.NewestFirst[i]
			want := shop.Rows[n-1]
			if item.Ref != (recordRef{caps.InstanceID, id, e.order[n-1]}) || item.Method != want.Method ||
				item.AtMs != shop.StartMs+want.OffsetMs || item.DurationMs == nil || *item.DurationMs != want.DurationMs ||
				item.UpstreamCode != want.Code || item.ClientCode != want.Code || item.IsFailure == nil {
				t.Fatalf("%s sample %d: %+v", source, n, item)
			}
			if *item.IsFailure {
				failures = append(failures, n)
			}
		}
		if !slices.Equal(failures, shop.Failures) {
			t.Fatalf("%s failures: %v", source, failures)
		}
		q.Filter.UpstreamCode = new(503)
		page = mustRecords(t, c, q)
		if page.Matched != 1 || len(page.Items) != 1 || !page.ScanComplete {
			t.Fatal(page)
		}
		if ref.InstanceID != "" && page.Items[0].Ref != ref {
			t.Fatal("source switched record identity")
		}
		ref = page.Items[0].Ref
		detail, err := c.getRecord(t.Context(), recordLookup{ref, source, page.Version})
		if err != nil || !reflect.DeepEqual(detail.recordSummary, page.Items[0]) || !detail.HasRequest ||
			!detail.HasResponse || detail.HasDelivered || detail.HasSent || detail.Simulated {
			t.Fatalf("%+v %v", detail, err)
		}
	}
	if !reflect.DeepEqual(before, e.snapshot(0)) {
		t.Fatal("read changed the working set")
	}
}

func TestReadStatusSemantics(t *testing.T) {
	b := baseline(t)
	e, root, id := newEngine(), t.TempDir(), uid()
	var rows []Exchange
	for i, tc := range b.Statuses {
		x := Exchange{Summary: tc.Row}
		x.ID, x.Session, x.At = uid(), id, int64(i+1)
		rows = append(rows, x)
		r := x.queryFacts().summary("test")
		if r.UpstreamCode != x.Code || r.ClientCode != tc.ClientCode || r.IsFailure == nil || *r.IsFailure != tc.IsFailure {
			t.Fatal(tc, r)
		}
	}
	if err := e.importRows(root, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	for _, source := range []string{workingSet, closedHistory} {
		for _, tc := range []struct {
			filter recordFilter
			want   []int
		}{
			{recordFilter{IsFailure: new(true)}, []int{2, 1}},
			{recordFilter{IsFailure: new(false)}, []int{0}},
			{recordFilter{ClientCode: new(403)}, []int{0}},
			{recordFilter{ClientCode: new(200), UpstreamCode: new(503)}, []int{1}},
			{recordFilter{GRPCStatus: new(7)}, []int{2}},
			{recordFilter{GRPCStatus: new(0)}, nil},
			{recordFilter{SinceMs: 2, UntilMs: 3}, []int{1}},
		} {
			p := mustRecords(t, e.localReader(root), recordsQuery{SessionID: id, Source: source, Filter: tc.filter})
			if len(p.Items) != len(tc.want) || !p.ScanComplete {
				t.Fatal(tc, p)
			}
			for i, j := range tc.want {
				if p.Items[i].Ref.RecordID != rows[j].ID {
					t.Fatal(tc, p.Items)
				}
			}
		}
	}
	for _, state := range []string{"解析失败", "请求不完整", "响应不完整", "交付中断", "请求无效"} {
		r := recordFacts{State: state}.summary("test")
		if r.IsFailure == nil || !*r.IsFailure {
			t.Errorf("missed %q", state)
		}
	}
	for _, x := range []recordFacts{{State: "等待上游"}, {Code: 200, Application: "gRPC"}, {Code: 200, GRPCStatus: "corrupt"}} {
		r := x.summary("test")
		plan, err := e.localReader(root).compileFilter(recordFilter{IsFailure: new(false)})
		row := (*query.Row)(&x)
		if err != nil || r.IsFailure != nil || r.GRPCStatus != nil || plan.Match(row, row.Outcome(), nil) {
			t.Fatalf("unknown marked successful: %+v", r)
		}
	}
}

func TestReadScopeAndProjection(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id, other := importShop(t, e, root), importShop(t, e, root)
	x := e.record(flow{App: "private-app", Host: "private-host"}, id)
	x.State, x.Code, x.Method = "已完成", 200, "GET"
	x.Ticket, x.Comment, x.Path, x.Note = "private-ticket", "private-comment", "/private-path", "private-note"
	x.Request = &Message{URL: "https://private-host/private-path", Body: []byte("sensitive body"),
		Headers: http.Header{"Authorization": {"private-credential"}}}
	e.put(x)
	c := readClient{e: e, root: root, grant: uid(), sessions: map[string]bool{id: true}}
	if _, err := c.captureStatus(); err == nil || slices.Contains(c.capabilities().Operations, "capture_status") {
		t.Fatal("restricted reader received device status")
	}
	list, err := c.listSessions(t.Context(), pageRequest{})
	if err != nil || list.Total != 1 || len(list.Items) != 1 || list.Items[0].SessionID != id {
		t.Fatal(list, err)
	}
	check := func(v any) {
		t.Helper()
		raw, err := json.Marshal(v)
		if err != nil {
			t.Fatal(err)
		}
		for _, denied := range []string{root, other, "private-", "c2Vuc2l0aXZl", "shop.example", "page=", "example=demo", "第一次库存记录", "Authorization", "Ticket", "Offset"} {
			if strings.Contains(string(raw), denied) {
				t.Fatalf("exposed %q: %s", denied, raw)
			}
		}
	}
	check(list)
	for _, source := range []string{workingSet, closedHistory} {
		q := recordsQuery{Source: source, SessionID: id}
		p := mustRecords(t, c, q)
		check(p)
		for _, item := range p.Items {
			d, err := c.getRecord(t.Context(), recordLookup{item.Ref, source, p.Version})
			if err != nil {
				t.Fatal(err)
			}
			check(d)
		}
		q.SessionID = other
		if _, err := c.listRecords(t.Context(), q); !errors.Is(err, errReadMissing) {
			t.Fatal("ungranted session", err)
		}
		for _, ref := range []recordRef{
			{e.reads.instance, other, e.order[6]}, {e.reads.instance, id, e.order[6]},
			{uid(), id, e.order[0]}, {e.reads.instance, id, uid()},
		} {
			if _, err := c.getRecord(t.Context(), recordLookup{Ref: ref, Source: source}); !errors.Is(err, errReadMissing) {
				t.Fatal("unexpected cross-scope result", ref, err)
			}
		}
	}
}

func TestReadCursorsAndRevisions(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id, other := importShop(t, e, root), importShop(t, e, root)
	c := e.localReader(root)
	for _, source := range []string{workingSet, closedHistory} {
		q := recordsQuery{Source: source, SessionID: id, pageRequest: pageRequest{Limit: 2}}
		first := mustRecords(t, c, q)
		if len(first.Items) != 2 || first.Next == "" {
			t.Fatal(first)
		}
		q.Cursor = first.Next
		for _, mutate := range []func(*recordsQuery){
			func(q *recordsQuery) { q.Filter.ClientCode = new(200) },
			func(q *recordsQuery) { q.SessionID = other },
			func(q *recordsQuery) { q.Limit++ },
			func(q *recordsQuery) {
				if q.Source == workingSet {
					q.Source = closedHistory
				} else {
					q.Source = workingSet
				}
			},
		} {
			invalid := q
			mutate(&invalid)
			if _, err := c.listRecords(t.Context(), invalid); !errors.Is(err, errReadCursor) {
				t.Fatal(invalid, err)
			}
		}
		restricted := readClient{e: e, root: root, grant: uid(), sessions: map[string]bool{id: true}}
		if _, err := restricted.listRecords(t.Context(), q); !errors.Is(err, errReadCursor) {
			t.Fatalf("reused cursor under a different grant: %v", err)
		}
		// An unrelated edit and an intervening archive lookup must not
		// invalidate the original view.
		if _, err := e.execute(command{Op: "annotate", Session: other, ID: e.order[6], Comment: source}, nil); err != nil {
			t.Fatal(err)
		}
		mustRecords(t, c, recordsQuery{Source: closedHistory, SessionID: other})
		second := mustRecords(t, c, q)
		if len(second.Items) != 2 || second.Items[0].Ref.RecordID != e.order[3] || second.Version != first.Version {
			t.Fatal(second)
		}
		if _, err := e.execute(command{Op: "annotate", Session: id, ID: e.order[0], Comment: source}, nil); err != nil {
			t.Fatal(err)
		}
		if _, err := c.listRecords(t.Context(), q); !errors.Is(err, errReadCursor) {
			t.Fatalf("joined different revisions: %v", err)
		}
		if _, err := c.getRecord(t.Context(), recordLookup{first.Items[0].Ref, source, first.Version}); !errors.Is(err, errReadRevision) {
			t.Fatalf("stale detail: %v", err)
		}
	}
	p, err := c.listSessions(t.Context(), pageRequest{Limit: 1})
	if err != nil || p.Total != 2 || len(p.Items) != 1 || p.Next == "" {
		t.Fatal(p, err)
	}
	r := pageRequest{Limit: 1, Cursor: p.Next}
	next, err := c.listSessions(t.Context(), r)
	if err != nil || next.Next != "" || next.Items[0].SessionID == p.Items[0].SessionID {
		t.Fatal(next, err)
	}
	e.reads.cursors[len(e.reads.cursors)-1].expires = time.Now().Add(-time.Second)
	if _, err := c.listSessions(t.Context(), r); !errors.Is(err, errReadCursor) {
		t.Fatal("expired cursor", err)
	}
}

func TestReadRejectsInvalidQueries(t *testing.T) {
	e := newEngine()
	for _, raw := range []string{
		`{}`, `null`, `{"sessionId":"a","source":"all"}`, `{"sessionId":"a","source":"workingSet","limit":81}`,
		`{"sessionId":"a","source":"workingSet","filter":{"clientCode":999}}`,
		`{"sessionId":"a","source":"workingSet","filter":{"upstreamCode":0}}`,
		`{"sessionId":"a","source":"workingSet","filter":{"sinceMs":5,"untilMs":4}}`,
		`{"sessionId":"a","source":"workingSet","filter":{"grpcStatus":17}}`,
		`{"sessionId":"a","source":"workingSet","filter":{"errors":true}}`,
		`{"sessionId":"a","source":"workingSet","grant":"android"}`,
		`{"sessionId":"a","source":"workingSet","path":"/tmp"}`,
	} {
		if _, err := e.execute(command{Op: "records_list", Read: json.RawMessage(raw)}, nil); err == nil {
			t.Errorf("accepted %s", raw)
		}
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := e.localReader(t.TempDir()).listRecords(ctx, recordsQuery{}); !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
}

func BenchmarkReadWorkingSet(b *testing.B) {
	e := newEngine()
	id := uid()
	for n := range rowLimit {
		x := e.record(flow{Protocol: "HTTPS/2"}, id)
		x.Method, x.State, x.At, x.Code = "GET", "已完成", int64(n), 200
		if n%6 == 2 {
			x.Code = 503
		}
		e.put(x)
	}
	c := e.localReader(b.TempDir())
	q := recordsQuery{SessionID: id, Source: workingSet, Filter: recordFilter{IsFailure: new(true)}}
	p, err := c.listRecords(b.Context(), q)
	if err != nil || p.Matched != 83 {
		b.Fatal(p.Matched, err)
	}
	b.Run("List", func(b *testing.B) {
		for b.Loop() {
			if out, err := c.listRecords(b.Context(), q); err != nil || out.Matched != 83 || len(out.Items) != readPageLimit {
				b.Fatal(out.Matched, err)
			}
		}
	})
	b.Run("Get", func(b *testing.B) {
		lookup := recordLookup{p.Items[0].Ref, workingSet, p.Version}
		for b.Loop() {
			if out, err := c.getRecord(b.Context(), lookup); err != nil || out.UpstreamCode != 503 {
				b.Fatal(out, err)
			}
		}
	})
}

func TestReadUnknownsAndEqualTimestamps(t *testing.T) {
	e, root, id := newEngine(), t.TempDir(), uid()
	rows := []Exchange{
		{Summary: Summary{Session: id, ID: uid(), At: 12, TimingMissing: true}},
		{Summary: Summary{Session: id, ID: uid(), At: 12, Code: 200, Application: "gRPC", GRPCStatus: "0"}},
		{Summary: Summary{Session: id, ID: uid(), At: 12, Code: 503, WaitMs: 80, Simulation: &simulation{DelayMs: 20}},
			Request: &Message{}, Sent: &Message{}, Response: &Message{Code: 503}, Delivered: &Message{Code: 204, Partial: true}},
	}
	if err := e.importRows(root, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	c := e.localReader(root)
	for _, source := range []string{workingSet, closedHistory} {
		q := recordsQuery{Source: source, SessionID: id}
		page := mustRecords(t, c, q)
		if len(page.Items) != 3 || page.UnknownFailures != 1 {
			t.Fatal(page)
		}
		for i, x := range page.Items {
			if x.Ref.RecordID != rows[2-i].ID {
				t.Fatal("unstable equal timestamps", page.Items)
			}
		}
		changed, rpc, unknown := page.Items[0], page.Items[1], page.Items[2]
		if changed.ClientCode != 204 || !changed.Partial || rpc.GRPCStatus == nil || *rpc.GRPCStatus != 0 ||
			rpc.DurationMs == nil || *rpc.DurationMs != 0 || unknown.DurationMs != nil || unknown.IsFailure != nil {
			t.Fatal(page.Items)
		}
		detail, err := c.getRecord(t.Context(), recordLookup{changed.Ref, source, page.Version})
		if err != nil || detail.WaitMs != 80 || !detail.Simulated || !detail.HasRequest || !detail.HasResponse ||
			!detail.HasSent || !detail.HasDelivered || !reflect.DeepEqual(detail.recordSummary, changed) {
			t.Fatalf("lost version metadata: %+v, %v", detail, err)
		}
		q.Filter.IsFailure = new(false)
		page = mustRecords(t, c, q)
		if len(page.Items) != 1 || page.Items[0].Ref != rpc.Ref || !page.Incomplete || page.UnknownFailures != 1 {
			t.Fatalf("unknown statuses treated as success: %+v", page)
		}
		q.Filter = recordFilter{GRPCStatus: new(0)}
		if p := mustRecords(t, c, q); len(p.Items) != 1 || p.Items[0].Ref != rpc.Ref {
			t.Fatalf("zero RPC status matched missing values: %+v", p)
		}
	}
}

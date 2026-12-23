package main

import (
	"context"
	"encoding/json"
	"errors"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/query"
)

func extensionInput(t *testing.T, c readClient, id, source string) extensionQuery {
	t.Helper()
	q := recordsQuery{SessionID: id, Source: source}
	return extensionQuery{q, mustRecords(t, c, q).Version}
}

func TestExtensionsMessagesAndChecks(t *testing.T) {
	e, root, id := newEngine(), t.TempDir(), uid()
	low := finding{Plugin: "sample", Version: "1", issueSpec: issueSpec{ID: "rule", Title: "Title", Severity: "low"}}
	high := low
	high.Version, high.Severity = "2", "high"
	rows := make([]Exchange, 8)
	for i, state := range []string{"done", "done", "failed", "skipped", "", "done", "done", "partial"} {
		rows[i] = Exchange{Summary: Summary{Session: id, ID: uid(), Host: "private.example", Scan: state, Protocol: "MQTT/5", At: int64(i + 1)}}
	}
	rows[0].Findings = []finding{low, high}
	rows[1].Findings = []finding{low}
	rows[2].Partial = true
	rows[6].Findings = []finding{low}
	rows[6].Host = "different.test"
	rows[0].MessageCount = 12
	rows[0].Messages = []StreamMessage{{At: 2, Kind: "PUBLISH", Body: []byte("MiXeD"), Outgoing: true}, {At: 5, Kind: "PUBLISH", Topic: "mixed", Partial: true}}
	rows[1].MessageCount = 2
	rows[1].Application, rows[1].Protocol = "WebSocket", "HTTPS/1.1"
	rows[1].Messages = []StreamMessage{{At: 1, Kind: "binary", Body: []byte{0, 1, 2}}, {At: 5, Kind: "text", Body: []byte("mixed")}}
	if err := e.importRows(root, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	c := e.localReader(root)
	before := e.snapshot(0)
	local, err := e.messageHistory(id, messageQuery{Search: searchOptions{Term: "mixed"}})
	if err != nil || local.Count != 3 {
		t.Fatal(local, err)
	}
	for _, source := range []string{workingSet, closedHistory} {
		base := extensionInput(t, c, id, source)
		q := streamQuery{extensionQuery: base, Term: "mixed"}
		q.Limit = 1
		for i, want := range local.Items {
			result, err := c.readMessages(t.Context(), q)
			m := result.Messages
			if err != nil || !result.Incomplete || !result.ScanComplete || m == nil || m.Count != 3 || m.Total != 14 || m.Retained != 4 || m.Connections != 2 || len(m.Items) != 1 {
				t.Fatalf("%s: %+v %+v %v", source, result, m, err)
			}
			item := m.Items[0]
			if item.Index != want.Index || item.ID != want.ID || item.Topic != want.Topic || item.Preview != want.Preview || (result.Next != "") != (i < 2) {
				t.Fatal(item, want)
			}
			q.Cursor = result.Next
			if q.Cursor != "" {
				wrong := q
				wrong.Oldest = true
				if _, err := c.readMessages(t.Context(), wrong); err != errReadCursor {
					t.Fatal(err)
				}
			}
		}
		q.Protocol, q.Direction, q.Kind = "MQTT", "out", "PUBLISH"
		got, err := c.readMessages(t.Context(), q)
		if err != nil || got.Messages.Count != 1 || got.Messages.Items[0].Index != 11 {
			t.Fatal(got, err)
		}
		base.Limit = 1
		for i := range 3 {
			page, err := c.readChecks(t.Context(), base)
			s := page.Checks
			if err != nil || s == nil || s.Checked != 4 || s.Clean != 1 || s.Failed != 1 || s.Unscanned != 1 || s.Incomplete != 3 || s.Limited != 1 || s.High != 1 || s.Flagged != 3 || s.Findings != 4 || s.Groups != 3 || len(s.Items) != 1 {
				t.Fatal(s, err)
			}
			if g := s.Items[0]; g.Host != "" || i == 0 && g.Issue != high || i == 1 && g.IDs[0] != rows[6].ID || i == 2 && !slices.Equal(g.IDs, []string{rows[1].ID, rows[0].ID}) {
				t.Fatal(g)
			}
			base.Cursor = page.Next
		}
		if base.Cursor != "" {
			t.Fatal("trailing page")
		}
		base.Filter = recordFilter{Protocols: []string{"WebSocket"}}
		if p, err := c.readChecks(t.Context(), base); err != nil || p.Matched != 1 || p.Checks.Findings != 1 {
			t.Fatal(p, err)
		}
	}
	if !reflect.DeepEqual(before, e.snapshot(0)) {
		t.Fatal("analysis changed source")
	}
	e.snapshotFor(0, true)
	report, err := e.analyzeSnapshot(t.Context(), snapshotAnalysis{Revision: e.rev, SessionID: id, IDs: e.order, Kind: "checks"})
	if err != nil || report.Checks.Items[0].Host != "private.example" || !slices.Equal(report.Checks.Items[1].IDs, e.order[:2]) {
		t.Fatal(report.Checks, err)
	}
}

func TestExtensionsHeadlessTagsAndInvalidation(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id := importShop(t, e, root)
	c := e.localReader(root)
	base := extensionInput(t, c, id, workingSet)
	q := tagsQuery{extensionQuery: base, Term: "absent", Negative: true}
	initial, err := c.readTags(t.Context(), q)
	if err != nil || initial.Tags.Unscanned.Count != 6 || initial.Tags.Untagged.Count != 0 || initial.Tags.Selected.Count != 0 {
		t.Fatal(initial, err)
	}
	p := installTestPlugin(t, e, pluginZip(t, "manifest.json", `{"id":"test.extra.tags","version":"1.0.0","name":"source","apiVersion":1,
        "contributes":{"annotations":[{"id":"one"},{"id":"two"},{"id":"three"}]}}`,
		"main.js", `const label=ctx=>ctx.method==="POST"?{text:"match",color:"red"}:null;
        axiom.registerAnnotation("one",label);axiom.registerAnnotation("two",label);
        axiom.registerAnnotation("three",ctx=>{if(ctx.status===503||ctx.method==="POST")throw Error("secret");return null});`))
	pluginCall(t, e, p)
	for _, source := range []string{workingSet, closedHistory} {
		q.extensionQuery = extensionInput(t, c, id, source)
		result, err := c.readTags(t.Context(), q)
		s := result.Tags
		if err != nil || !result.Incomplete || s.Failed.Count != 2 || s.Selected.Count != 4 || s.Tagged.Count != 1 || s.Untagged.Count != 4 || s.Groups != 0 {
			t.Fatal(source, s, err)
		}
		selectNone := tagsQuery{extensionQuery: q.extensionQuery, Tags: &query.TagFilter{Tagged: false}}
		none, err := c.readTags(t.Context(), selectNone)
		if err != nil || !reflect.DeepEqual(none.Tags.Selected, s.Selected) {
			t.Fatal(none, err)
		}
		positive, err := c.readTags(t.Context(), tagsQuery{extensionQuery: q.extensionQuery, Term: "sour.e", Regex: true})
		if err != nil || positive.Tags.Selected.Count != 1 || positive.Tags.Counts[0].Count != 1 || positive.Tags.Counts[0].Text != "match" {
			t.Fatal(positive, err)
		}
	}
	// Go also supplies negative IDs and positive excerpts to Android. The
	// view has not needed to open a detail or make one call per annotation.
	e.snapshotFor(0, true)
	snap := snapshotTagQuery{Rows: map[string]int64{}, Version: e.plugins.currentTags(), Session: id, Search: &query.TextQuery{Term: "absent", Scope: "all", Negative: true}}
	for _, x := range e.rows {
		snap.Rows[x.ID] = x.changedAt
	}
	result, err := e.snapshotTags(t.Context(), snap)
	if err != nil || result.Search.TagFailures != 2 || len(result.Search.Unmatched) != 4 || len(result.Rows) != 6 {
		t.Fatal(result, err)
	}
	report, err := e.analyzeSnapshot(t.Context(), snapshotAnalysis{Revision: e.rev, SessionID: id, IDs: e.order, Kind: "tags", TagVersion: snap.Version})
	if err != nil || report.Tags.Groups != 1 || report.Tags.Counts[0].Count != 1 || report.Tags.Untagged.Count != 4 {
		t.Fatal(report, err)
	}
	x := e.rows[e.order[2]]
	x.Code = 200
	e.put(x)
	stale, err := e.snapshotTags(t.Context(), snap)
	if err != nil || len(stale.Rows) != 5 {
		t.Fatal(stale, err)
	}
	snap.Rows[x.ID] = e.rows[x.ID].changedAt
	fresh, err := e.snapshotTags(t.Context(), snap)
	if err != nil || fresh.Rows[x.ID].Failed || len(fresh.Search.Unmatched) != 5 {
		t.Fatal(fresh, err)
	}
	p.Action = "disable"
	pluginCall(t, e, p)
	if _, err := e.snapshotTags(t.Context(), snap); err != errReadRevision || len(e.plugins.tags) != 0 {
		t.Fatal(err)
	}
}

func TestExtensionsRemotePermissionsAndCursors(t *testing.T) {
	d := startRemoteTest(t)
	id := importShop(t, d.e, d.root)
	plugin := installTestPlugin(t, d.e, bundled(t, "business"))
	pluginCall(t, d.e, plugin)
	web, ai := d.pair("web"), d.pair("mcp")
	d.host(command{Op: "remoteApprove", ID: web.id, IDs: []string{id}, QueryFields: queryFields})
	d.host(command{Op: "remoteApprove", ID: ai.id, IDs: []string{id}, DetailFields: []string{"checks", "messages", "tags"}})
	var caps remoteCapabilities
	d.post(ai, "capabilities", "{}", 200, &caps)
	if slices.Contains(caps.Operations, "records_inspect") {
		t.Fatal(caps)
	}
	for _, op := range []string{"snapshot_tags", "cancel_tags", "recheck", "plugin"} {
		d.post(ai, op, "{}", 404, nil)
	}
	for _, source := range []string{workingSet, closedHistory} {
		base := extensionInput(t, d.e.localReader(d.root), id, source)
		base.Limit = 1
		for _, op := range []string{"records_messages", "records_checks", "records_tags"} {
			if !slices.Contains(caps.Operations, op) {
				t.Fatal(caps)
			}
			d.post(web, op, base, 403, nil)
			bad := base
			bad.SessionID = uid()
			d.post(ai, op, bad, 404, nil)
			bad = base
			bad.Filter.Host = "example.test"
			d.post(ai, op, bad, 403, nil)
			bad = base
			bad.Version = "stale"
			d.post(ai, op, bad, 409, nil)
			for _, field := range []string{`"ids":[]`, `"path":"x"`, `"filter":null`, `"recheck":true`, `"limit":81`} {
				d.post(ai, op, `{"sessionId":"`+id+`","source":"`+source+`","version":"v",`+field+`}`, 400, nil)
			}
			var page extensionPage
			raw := d.post(ai, op, base, 200, &page)
			if strings.Contains(raw, "shop.example") || strings.Contains(raw, "try again") || strings.Contains(raw, "/v2/") {
				t.Fatal(raw)
			}
			if op == "records_tags" {
				tags := page.Tags
				if tags.Tagged.Count != 4 || tags.Untagged.Count != 2 || tags.Counts[0].Count != 3 || page.Next == "" {
					t.Fatal(tags)
				}
				next := base
				next.Cursor = page.Next
				d.post(ai, "records_checks", next, 409, nil)
				d.post(ai, op, tagsQuery{extensionQuery: next, Term: "none"}, 409, nil)
				d.post(ai, op, next, 200, &page)
				if label := page.Tags.Counts[0]; label.Text != "业务异常 1001" || label.Count != 1 {
					t.Fatal(label)
				}
				d.post(ai, op, next, 409, nil)
			}
		}
	}
	q := extensionInput(t, d.e.localReader(d.root), id, workingSet)
	q.Limit = 1
	var out extensionPage
	d.post(ai, "records_tags", q, 200, &out)
	q.Cursor = out.Next
	plugin.Action = "disable"
	pluginCall(t, d.e, plugin)
	d.post(ai, "records_tags", q, 409, nil)
	d.host(command{Op: "remoteRevoke", ID: ai.id})
	d.post(ai, "records_tags", q, 401, nil)
	if len(d.e.reads.extensions) != 0 {
		t.Fatal("retained revoked pages")
	}
}

func TestExtensionsContinuationAndCancellation(t *testing.T) {
	c, rows := readArchive(t, historyReadRows+1, nil)
	base := extensionInput(t, c, rows[0].Session, closedHistory)
	first, err := c.readChecks(t.Context(), base)
	if err != nil || first.Checks != nil || first.Next == "" || first.ScanComplete {
		t.Fatal(first, err)
	}
	for first.Next != "" {
		base.Cursor = first.Next
		first, err = c.readChecks(t.Context(), base)
		if err != nil {
			t.Fatal(err)
		}
	}
	if !first.ScanComplete || first.Checks.Unscanned != len(rows) || len(c.e.rows) != 0 {
		t.Fatal(first)
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := c.readChecks(ctx, base); !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
	e := c.e
	// Interrupt a real JNI scan waiting for its execution slot.
	e.tagJobs.gate <- struct{}{}
	token := uid()
	done := make(chan error, 1)
	go func() {
		_, err := e.execute(command{Op: "snapshot_tags", Token: token, Read: json.RawMessage(`{"rows":{}}`)}, nil)
		done <- err
	}()
	timeout := time.After(2 * time.Second)
	for {
		e.tagJobs.mu.Lock()
		ready := e.tagJobs.cancels[token] != nil
		e.tagJobs.mu.Unlock()
		if ready {
			break
		}
		select {
		case <-timeout:
			t.Fatal("scan not queued")
		case <-time.After(time.Millisecond):
		}
	}
	e.execute(command{Op: "cancel_tags", Token: token}, nil)
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) {
			t.Fatal(err)
		}
	case <-timeout:
		t.Fatal("cancel did not interrupt wait")
	}
	<-e.tagJobs.gate
}

func TestExtensionsExampleOrder(t *testing.T) {
	for _, order := range []string{"newest", "oldest", "duration", "size"} {
		filter := query.Filter{Order: order}
		var g examples
		var keys []query.Key
		var ids []string
		var positions []uint32
		for i := range 37 {
			id := uid()
			row := query.Row{At: int64(i % 3), Duration: int64(i % 5), Size: int64(i % 4)}
			key := filter.Key(&row)
			g.add(example{id: id, rank: exampleRank{key, uint32(i), order == "oldest"}})
			ids = append(ids, id)
			keys = append(keys, key)
			positions = append(positions, uint32(i))
		}
		filter.Sort(positions, keys)
		if g.Count != len(ids) || len(g.IDs) != extensionExamples {
			t.Fatalf("%s: %+v", order, g)
		}
		for i, id := range g.IDs {
			if id != ids[positions[i]] {
				t.Fatalf("%s example %d is not in list order", order, i)
			}
		}
	}
}

func TestExtensionsCancelActiveAnnotation(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id := importShop(t, e, root)
	p := installTestPlugin(t, e, pluginZip(t, "manifest.json", `{"id":"test.cancel.tags","version":"1.0.0","name":"cancel","apiVersion":1,
        "contributes":{"annotations":[{"id":"one"}]}}`,
		"main.js", `axiom.registerAnnotation("one",()=>{ for(;;){} });`))
	pluginCall(t, e, p)
	c := e.localReader(root)
	q := tagsQuery{extensionQuery: extensionInput(t, c, id, workingSet)}
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	done := make(chan error, 1)
	go func() {
		_, err := c.readTags(ctx, q)
		done <- err
	}()
	timeout := time.After(2 * time.Second)
	for len(pluginSlots) == 0 {
		select {
		case err := <-done:
			t.Fatalf("scan finished before entering plugin: %v", err)
		case <-timeout:
			t.Fatal("plugin did not run")
		case <-time.After(time.Millisecond):
		}
	}
	cancel()
	select {
	case err := <-done:
		if !errors.Is(err, context.Canceled) || len(e.plugins.tags) != 0 || len(e.tagJobs.gate) != 0 || len(pluginSlots) != 0 {
			t.Fatalf("scan left results or an occupied slot: %v", err)
		}
	case <-timeout:
		t.Fatal("active annotation did not stop")
	}
}

func TestExtensionsExamplesFollowListAcrossSources(t *testing.T) {
	e, root, id := newEngine(), t.TempDir(), uid()
	rows := make([]Exchange, 15)
	for i := range rows {
		rows[i] = Exchange{Summary: Summary{Session: id, ID: uid(), At: int64(100 - i), Scan: "done",
			Findings: []finding{{Plugin: "sample", Version: "1", issueSpec: issueSpec{ID: "rule", Severity: "low"}}}}}
	}
	if err := e.importRows(root, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	c := e.localReader(root)
	for _, source := range []string{workingSet, closedHistory} {
		for _, order := range []string{"", "newest", "oldest"} {
			q := recordsQuery{SessionID: id, Source: source, Filter: recordFilter{Order: order}}
			list := mustRecords(t, c, q)
			page, err := c.readChecks(t.Context(), extensionQuery{q, list.Version})
			if err != nil || len(page.Checks.Items) != 1 || len(page.Checks.Items[0].IDs) != extensionExamples {
				t.Fatal(page, err)
			}
			for i, exampleID := range page.Checks.Items[0].IDs {
				if exampleID != list.Items[i].Ref.RecordID {
					t.Fatalf("%s %q: example %d diverged from list", source, order, i)
				}
			}
		}
	}
}

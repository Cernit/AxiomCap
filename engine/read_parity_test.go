package main

import (
	"bytes"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
)

func TestRemoteTimelineFieldsAndSnapshots(t *testing.T) {
	d := startRemoteTest(t)
	p := d.pair("mcp")
	e := d.e
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: &recordingOptions{Dir: d.root, BudgetMiB: 32, BodyKiB: 256}})
	session := e.session
	defer func() {
		if e.cfg.Mode == "debug" {
			stopDisk(t, e)
		}
	}()
	e.traffic.up.Store(88)
	e.traffic.down.Store(99)
	var status captureStatus
	d.post(p, "capture_status", "{}", 200, &status)
	if status.UpBytes != 88 || status.DownBytes != 99 || !status.Running {
		t.Fatal(status)
	}
	mark := func(label string) {
		e.mu.Lock()
		defer e.mu.Unlock()
		if _, err := e.markMomentLocked(session, label); err != nil {
			t.Fatal(err)
		}
	}
	mark("start")
	x := liveRow(e, 1)
	x.Path = "/orders/13?q=ok&api_key=REDACTED_FIXTURE"
	x.Duration, x.PreparationMs, x.UpstreamMs = 91, 10, 70
	x.Connection, x.ALPN, x.Transport = "test-connection", "h2", "TCP"
	x.Request.URL = "http://local.test" + x.Path
	x.Response.Body = []byte(`{"items":[{"sku":"B"}],"nested":{"pwd":"REDACTED_FIXTURE"}}`)
	x.Response.Size = int64(len(x.Response.Body))
	e.put(x)
	var sessions sessionPage
	d.post(p, "sessions_list", "{}", 200, &sessions)
	if len(sessions.Items) != 1 || sessions.Items[0].RecommendedSource != liveHistory {
		t.Fatal(sessions.Items)
	}
	var snapshot sessionDetail
	d.post(p, "session_get", sessionLookup{SessionID: session, Source: liveHistory}, 200, &snapshot)
	if len(snapshot.Moments) != 1 || snapshot.Moments[0].Label != "start" || snapshot.Incomplete || snapshot.Total != 1 || snapshot.Limit != 32<<20 || snapshot.BodyKiB != 256 || snapshot.Bytes <= 0 || snapshot.Version == "" {
		t.Fatal(snapshot)
	}
	mark("finish")
	e.put(liveRow(e, 2))
	q := listRequest{recordsQuery: recordsQuery{Source: liveHistory, SessionID: session}, Version: snapshot.Version, IncludeContext: true}
	// Keep the filter larger than the default 4 KiB request budget.
	q.Filter.Methods = []string{"GET"}
	for i := range 128 {
		q.Filter.Methods = append(q.Filter.Methods, fmt.Sprintf("X-SAMPLE-METHOD-%032d", i))
	}
	q.Filter.Host, q.Filter.ExactHost = "local.test", true
	var page recordsPage
	raw := d.post(p, "records_list", q, 200, &page)
	if strings.Contains(raw, "REDACTED_FIXTURE") || page.Total != 1 || len(page.Items) != 1 || page.Items[0].Context.Path != "/orders/13" || page.Items[0].Context.Host != "local.test" {
		t.Fatal(raw)
	}
	var same sessionDetail
	d.post(p, "session_get", snapshot.sessionLookup, 200, &same)
	if len(same.Moments) != 1 || same.Version != page.Version || same.SnapshotMs != page.SnapshotMs {
		t.Fatal(same)
	}
	ref := page.Items[0].Ref
	for _, source := range []string{workingSet, liveHistory} {
		in := detailRequest{recordLookup: recordLookup{Ref: ref, Source: source}}
		if source == liveHistory {
			in.Version = page.Version
		}
		var detail recordDetail
		d.post(p, "records_get", in, 200, &detail)
		if detail.Context != nil {
			t.Fatal("implicit metadata")
		}
		in.IncludeContext = true
		raw = d.post(p, "records_get", in, 200, &detail)
		v := detail.Context
		if strings.Contains(raw, "REDACTED_FIXTURE") || v == nil || v.Path != "/orders/13" || v.Transport != "TCP" || v.ALPN != "h2" || v.Connection != "test-connection" || v.Timing == nil || *v.Timing != (phaseTiming{10, 70, 11}) {
			t.Fatal(raw)
		}
	}
	query := fieldsQuery{recordLookup: recordLookup{ref, liveHistory, page.Version}, pageRequest: pageRequest{Limit: 2}}
	var all []fieldItem
	for {
		var result fieldsPage
		raw = d.post(p, "records_explore", query, 200, &result)
		if strings.Contains(raw, "REDACTED_FIXTURE") || result.Incomplete || result.Pattern != "/orders/{id}" || result.Version != page.Version || len(result.Items) > 2 {
			t.Fatal(raw)
		}
		all = append(all, result.Items...)
		if result.Next == "" {
			if result.Total != len(all) {
				t.Fatal(result)
			}
			break
		}
		if len(all) > 15 {
			t.Fatal("cursor did not advance")
		}
		query.Cursor = result.Next
	}
	report := fieldGroupQuery{extensionQuery: extensionQuery{recordsQuery: q.recordsQuery, Version: page.Version}, Name: "api_key"}
	var groups extensionPage
	raw = d.post(p, "records_fields", report, 200, &groups)
	if strings.Contains(raw, "REDACTED_FIXTURE") || strings.Contains(raw, "local.test") || groups.Fields == nil || groups.Fields.Groups != 1 || groups.Fields.Items[0].Hidden != 1 || groups.Fields.Items[0].RecordID != x.ID {
		t.Fatal(raw)
	}
	if len(all) != 5 || !all[2].Hidden || !all[4].Hidden || all[3].Value != "B" {
		t.Fatal(all)
	}
	query.Version = uid()
	d.post(p, "records_explore", query, 409, nil)
	stopDisk(t, e)
	for _, source := range []string{workingSet, closedHistory} {
		var saved sessionDetail
		d.post(p, "session_get", sessionLookup{SessionID: session, Source: source}, 200, &saved)
		if saved.Total != 2 || len(saved.Moments) != 2 || saved.Incomplete {
			t.Fatal(saved)
		}
		if source == closedHistory && saved.Ended == 0 {
			t.Fatal(saved)
		}
	}
}

func TestRemoteOfflineHTTPSampleAndCompareSessions(t *testing.T) {
	d := startRemoteTest(t)
	p := d.pair("mcp")
	var pages []recordsPage
	for i, format := range []string{"http", "https"} {
		data := []byte("GET /sample HTTP/1.1\r\nHost: sample.test\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\n" + string(rune('a'+i)))
		id := d.upload(p, "sample."+strings.ToUpper(format), data)
		var task mutationResult
		d.post(p, "session_import", importRequest{uid(), id}, 200, &task)
		if task.State != "pending" || task.Preview.Format != format || task.Count != 1 {
			t.Fatal(task)
		}
		r := d.runTask(p)
		if r.State != "succeeded" || r.Record == "" || r.Session == "" {
			t.Fatal(r)
		}
		var page recordsPage
		source := []string{closedHistory, workingSet}[i]
		d.post(p, "records_list", recordsQuery{SessionID: r.Session, Source: source}, 200, &page)
		if len(page.Items) != 1 || page.Items[0].Ref.RecordID != r.Record || page.Items[0].UpstreamCode != 200 {
			t.Fatal(page)
		}
		pages = append(pages, page)
	}
	left, right := pages[0], pages[1]
	q := compareQuery{messageQueryOptions: messageQueryOptions{Source: left.Source, Version: left.Version, Direction: "response", Part: "body"}, Left: left.Items[0].Ref, Right: right.Items[0].Ref}
	d.post(p, "records_compare", q, 404, nil)
	q.RightSource = right.Source
	d.post(p, "records_compare", q, 400, nil)
	q.RightVersion = right.Version
	var diff comparisonPage
	d.post(p, "records_compare", q, 200, &diff)
	if diff.Changed != 1 || diff.RightSource != right.Source || diff.RightVersion != right.Version {
		t.Fatal(diff)
	}
	q.RightVersion = left.Version
	d.post(p, "records_compare", q, 409, nil)
	d.post(p, "files_stage", stageChunk{Upload: uid(), Name: "big.http", Size: 1<<20 + 1, Data: []byte("x")}, 400, nil)
}

func TestLiveHistoryStorageUnavailable(t *testing.T) {
	e, o := newEngine(), diskTestOptions(t)
	o.Dir = filepath.Join(o.Dir, "blocked")
	if err := os.WriteFile(o.Dir, []byte("occupied"), 0600); err != nil {
		t.Fatal(err)
	}
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: o})
	r := e.lastRecorder
	defer func() {
		e.switchMode(Config{Mode: "off"})
		select {
		case <-r.done:
		case <-time.After(3 * time.Second):
			t.Error("recorder blocked")
		}
	}()
	c := readClient{e: e, root: o.Dir, clientID: uid()}
	e.put(liveRow(e, 1))
	q := recordsQuery{Source: liveHistory, SessionID: e.session}
	page := mustRecords(t, c, q)
	if !page.Incomplete || page.Total != 1 || *page.StoredCount != 0 || *page.OverlayCount != 1 {
		t.Fatal(page)
	}
	s, err := c.getSession(t.Context(), sessionLookup{e.session, liveHistory, page.Version})
	if err != nil || !s.StorageIssue || !s.Incomplete {
		t.Fatal(s, err)
	}
	b, err := c.body(t.Context(), bodyQuery{recordLookup: recordLookup{page.Items[0].Ref, liveHistory, page.Version}, Encoding: "utf8", Direction: "response"})
	if err != nil || !b.Incomplete || b.Data != "ok" {
		t.Fatal(b, err)
	}
}

func TestLiveHistoryGrowingBody(t *testing.T) {
	c := liveReader(t)
	e := c.e
	x := liveRow(e, 1)
	x.State = "传输中"
	x.Response = &Message{Code: 200, Body: bytes.Repeat([]byte("a"), bodyLimit), Size: bodyLimit + tailChunk, Partial: true}
	tail := e.bodyTail(x.Session, x.ID, "res")
	tail.add(bytes.Repeat([]byte("b"), tailChunk))
	e.put(x)
	q := recordsQuery{Source: liveHistory, SessionID: x.Session}
	first := mustRecords(t, c, q)
	b := bodyQuery{recordLookup: recordLookup{first.Items[0].Ref, liveHistory, first.Version}, Direction: "response", Encoding: "utf8", Offset: bodyLimit}
	last := []byte("last")
	tail.add(last)
	tail.flush()
	x.State = "已完成"
	m := *x.Response
	m.Size += int64(len(last))
	x.Response = &m
	e.put(x)
	page, err := c.body(t.Context(), b)
	if err != nil || page.Next != nil || !page.Partial || page.Retained != bodyLimit+tailChunk || !slices.Equal([]byte(page.Data), bytes.Repeat([]byte("b"), tailChunk)) {
		t.Fatal(page.Bytes, page.Retained, page.Partial, err)
	}
	b.Offset = bodyLimit + tailChunk
	b.Version = mustRecords(t, c, q).Version
	page, err = c.body(t.Context(), b)
	if err != nil || page.Next != nil || page.Partial || page.Data != "last" {
		t.Fatal(page, err)
	}
	b.Offset++
	b.Limit = bodyLimit + 1
	if _, err := c.body(t.Context(), b); !errors.Is(err, errReadInvalid) {
		t.Fatal(err)
	}
}

func TestFieldGroupsScanAcrossPagesAndEvictions(t *testing.T) {
	c := liveReader(t)
	const count = historyReadRows + 32
	for i := range count {
		x := liveRow(c.e, i)
		x.Response.Body = []byte(fmt.Sprintf(`{"sku":"SAMPLE_VALUE","v%d":1,"other%d":true}`, i, i))
		x.Response.Size = int64(len(x.Response.Body))
		if i == count-1 {
			x.State = "传输中"
		}
		c.e.put(x)
	}
	q := recordsQuery{SessionID: c.e.session, Source: liveHistory}
	page := mustRecords(t, c, q)
	q.Limit = 3
	base := fieldGroupQuery{extensionQuery: extensionQuery{recordsQuery: q, Version: page.Version}}
	run := func(name string) extensionPage {
		t.Helper()
		ask := base
		ask.Name = name
		for i := 0; i < 20; i++ {
			p, err := c.readFieldGroups(t.Context(), ask)
			if err != nil || p.Total != count || p.Version != page.Version {
				t.Fatal(i, p.recordCoverage, err)
			}
			if p.Fields != nil {
				if !p.ScanComplete || p.Matched != count {
					t.Fatal(p.recordCoverage)
				}
				return p
			}
			if p.Next == "" || p.Scanned == 0 {
				t.Fatal("scan stalled", p.recordCoverage)
			}
			c.e.put(liveRow(c.e, count+i))
			ask.Cursor = p.Next
		}
		t.Fatal("scan did not finish")
		return extensionPage{}
	}
	full := run("")
	if !full.Incomplete || !full.Fields.Truncated || full.Fields.Groups != fieldGroupLimit || len(full.Fields.Items) != 3 || full.Next == "" {
		t.Fatal(full.recordCoverage, full.Fields)
	}
	base.Cursor = full.Next
	next, err := c.readFieldGroups(t.Context(), base)
	if err != nil || next.Fields == nil || next.Fields.Groups != fieldGroupLimit || next.Fields.Items[0].Name == full.Fields.Items[0].Name {
		t.Fatal(next.recordCoverage, err)
	}
	if _, err = c.readFieldGroups(t.Context(), base); !errors.Is(err, errReadCursor) {
		t.Fatal("repeated cursor", err)
	}
	base.Cursor = ""
	exact := run("sku")
	if exact.Next != "" || exact.Incomplete || exact.Fields.Groups != 1 || exact.Fields.Truncated {
		t.Fatal(exact.recordCoverage, exact.Fields)
	}
	item := exact.Fields.Items[0]
	if item.Records != count || item.Occurrences != count || item.Name != "sku" || item.Hidden != 0 || !item.Response || item.Message || item.Kind != "string" {
		t.Fatal(item)
	}
	if _, ok := c.e.lookup(item.RecordID); ok {
		t.Fatal("expected example outside of memory window")
	}
	ref := recordRef{c.e.reads.instance, q.SessionID, item.RecordID}
	example, err := c.fields(t.Context(), fieldsQuery{recordLookup: recordLookup{ref, liveHistory, page.Version}})
	if err != nil || len(example.Items) < 2 || example.Items[1].Value != "SAMPLE_VALUE" {
		t.Fatal(example, err)
	}
}

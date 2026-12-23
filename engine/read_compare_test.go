package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"testing"
	"unicode/utf8"

	"dev.axiomcap/engine/internal/inspect"
)

func mustCompare(t *testing.T, c readClient, q compareQuery) comparisonPage {
	t.Helper()
	result, err := c.compareRecords(t.Context(), q)
	if err != nil || result.Source != q.Source || result.Version != q.Version || result.Left.Ref != q.Left || result.Right.Ref != q.Right ||
		result.Total < result.Changed || len(result.Fields) > q.size() {
		t.Fatalf("compare %+v: %+v, %v", q, result, err)
	}
	return result
}

func mustInspect(t *testing.T, c readClient, q inspectQuery) inspectionPage {
	t.Helper()
	result, err := c.inspectRecord(t.Context(), q)
	if err != nil || result.Source != q.Source || result.Version != q.Version || result.Record.Ref != q.Ref || len(result.Fields) > q.size() {
		t.Fatalf("inspect %+v: %+v, %v", q, result, err)
	}
	return result
}

// Measure the complete first-page path, including revision and JSON budget
// checks. Only the last retained byte differs.
func BenchmarkMessagePage(b *testing.B) {
	e, id := newEngine(), uid()
	first, last := uid(), uid()
	e.order = []string{first, last}
	for i, key := range e.order {
		data := make([]byte, bodyLimit)
		data[len(data)-1] = byte(i)
		e.rows[key] = Exchange{Summary: Summary{ID: key, Session: id}, Response: &Message{Body: data, Size: int64(len(data))}}
	}
	c := e.localReader("")
	records, err := c.listRecords(b.Context(), recordsQuery{Source: workingSet, SessionID: id})
	if err != nil {
		b.Fatal(err)
	}
	opt := messageQueryOptions{Source: workingSet, Version: records.Version, Direction: "response", Part: "bytes"}
	opt.Limit = 40
	left, right := records.Items[0].Ref, records.Items[1].Ref
	b.Run("inspect", func(b *testing.B) {
		for b.Loop() {
			p, err := c.inspectRecord(b.Context(), inspectQuery{messageQueryOptions: opt, Ref: left})
			if err != nil || p.Total != bodyLimit/8 || len(p.Fields) != opt.Limit || p.Next == "" {
				b.Fatal(err)
			}
		}
	})
	for _, only := range []bool{false, true} {
		b.Run(fmt.Sprintf("compare/onlyChanged=%v", only), func(b *testing.B) {
			q := compareQuery{messageQueryOptions: opt, Left: left, Right: right, OnlyChanged: only}
			for b.Loop() {
				p, err := c.compareRecords(b.Context(), q)
				if err != nil || p.Total != bodyLimit/8 || p.Changed != 1 || *p.ByteChanges != 1 || only && len(p.Fields) != 1 {
					b.Fatal(err)
				}
			}
		})
	}
}

func TestCompareShop(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id := importShop(t, e, root)
	c := e.localReader(root)
	want := baseline(t).Shop.Comparison
	before := e.snapshot(0)
	for _, source := range []string{workingSet, closedHistory} {
		req := recordsQuery{Source: source, SessionID: id, Filter: recordFilter{UpstreamCode: new(503)}}
		list := mustRecords(t, c, req)
		ref := list.Items[0].Ref
		links := mustAnalyze(t, c, analysisQuery{recordsQuery: req, Ref: &ref, Version: list.Version}).Report.Relations
		if links.SameRoute.Count != 3 || links.LaterSameTarget.Count != 1 {
			t.Fatal(links)
		}
		right := recordRef{ref.InstanceID, id, links.LaterSameTarget.IDs[0]}
		options := messageQueryOptions{Source: source, Version: list.Version, Direction: "response", Part: "body"}
		q := compareQuery{messageQueryOptions: options, Left: ref, Right: right, OnlyChanged: true}
		q.Limit = 2
		var fields []inspect.Difference
		for {
			d := mustCompare(t, c, q)
			if d.Left.Code != 503 || d.Right.Code != 200 || d.Left.Message != "Response" || d.Right.Message != "Response" ||
				*d.Left.DurationMs != 910 || *d.Right.DurationMs != 254 || *d.DurationDeltaMs != want.DurationDeltaMs || d.Kind != "json" ||
				d.Changed != len(want.ResponseFields) || d.Total != d.Changed || d.Incomplete || d.Truncated {
				t.Fatal(d)
			}
			fields = append(fields, d.Fields...)
			q.Cursor = d.Next
			if d.Next == "" {
				break
			}
		}
		if len(fields) != len(want.ResponseFields) {
			t.Fatal(fields)
		}
		for i, f := range fields {
			w := want.ResponseFields[i]
			if f.Name != w.Name || !reflect.DeepEqual(f.A, w.A) || !reflect.DeepEqual(f.B, w.B) || !f.Changed {
				t.Fatal(f, w)
			}
		}
		q.Limit = 0
		q.Part = "summary"
		if d := mustCompare(t, c, q); d.Changed != 3 || *d.Fields[1].A != "910" || *d.Fields[1].B != "254" {
			t.Fatal(d)
		}
		q.Part = "bytes"
		if d := mustCompare(t, c, q); *d.ByteChanges != want.ByteChanges || d.Total != 8 {
			t.Fatal(d)
		}
		q.Part, q.Direction = "query", "request"
		if d := mustCompare(t, c, q); d.Changed != 0 || d.Total != 3 || len(d.Fields) != 0 {
			t.Fatal(d)
		}
		q.Left, q.Right = q.Right, q.Left
		q.Part, q.Direction = "headers", "response"
		if d := mustCompare(t, c, q); d.Changed != 0 || *d.DurationDeltaMs != -want.DurationDeltaMs {
			t.Fatal(d)
		}
		iq := inspectQuery{messageQueryOptions: options, Ref: ref}
		if p := mustInspect(t, c, iq); p.Kind != "json" || p.Total != 1 || p.Fields[0].Value != "try again" || p.Record.Code != 503 {
			t.Fatal(p)
		}
		iq.Direction, iq.Part = "request", "query"
		iq.Ref.RecordID = e.order[0]
		if p := mustInspect(t, c, iq); p.Total != 4 || p.Fields[2].Value != "fruit" || p.Fields[3].Value != "local" {
			t.Fatal(p)
		}
		iq.Part = "headers"
		if p := mustInspect(t, c, iq); p.Fields[p.Total-1].Kind != "cookie" || p.Fields[p.Total-1].Value != "demo-only" {
			t.Fatal(p)
		}
		iq.Ref.RecordID = e.order[4]
		iq.Part = "form"
		if p := mustInspect(t, c, iq); p.Total != 2 || *p.Fields[1].Raw != "qty=2" {
			t.Fatal(p)
		}
	}
	if !reflect.DeepEqual(before, e.snapshot(0)) {
		t.Fatal("comparison changed the working set")
	}
}

func TestCompareSelectedMessagesAndJNI(t *testing.T) {
	e, root, id := newEngine(), t.TempDir(), uid()
	m := func(data string, code int) *Message {
		return &Message{Code: code, Size: int64(len(data)), Body: []byte(data)}
	}
	x := Exchange{Summary: Summary{ID: uid(), Session: id, At: 1, Code: 503, Method: "GET", State: "已修改", Duration: 15},
		Request:  &Message{Method: "GET", URL: "https://example.test/?flag"},
		Sent:     &Message{Method: "GET", URL: "https://example.test/?flag="},
		Response: m(`{"stock":0}`, 503), Delivered: m(`{"stock":1}`, 200)}
	x.Response.Headers = http.Header{"content-encoding": {"gzip"}, "content-type": {"application/json"}}
	x.Response.Body = compressed(t, "gzip", x.Response.Body)
	x.Response.Size = int64(len(x.Response.Body))
	x.Delivered.Headers = x.Response.Headers
	x.Delivered.Decoded = true
	y := Exchange{Summary: Summary{ID: uid(), Session: id, At: 2, TimingMissing: true}, Delivered: m(`{"stock":2}`, 403)}
	y.Delivered.Partial = true
	if err := e.importRows(root, []Exchange{x, y}, nil, nil); err != nil {
		t.Fatal(err)
	}
	c := e.localReader(root)
	for _, source := range []string{workingSet, closedHistory} {
		page := mustRecords(t, c, recordsQuery{SessionID: id, Source: source})
		ref := recordRef{e.reads.instance, id, x.ID}
		opt := messageQueryOptions{Source: source, Version: page.Version, Direction: "response", Part: "body"}
		q := compareQuery{messageQueryOptions: opt, Left: ref, Right: ref, RightActual: true}
		d := mustCompare(t, c, q)
		if d.Left.Code != 503 || d.Left.ClientCode != 200 || !d.Left.Decompressed || d.Right.Code != 200 ||
			d.Right.Message != "Delivered" || !d.Right.Decoded || d.Right.Decompressed || d.Kind != "json" || d.Changed != 1 ||
			*d.Fields[0].A != "0" || *d.Fields[0].B != "1" {
			t.Fatal(d)
		}
		q.Direction, q.Part = "request", "query"
		d = mustCompare(t, c, q)
		if d.Left.Message != "Request" || d.Right.Message != "Sent" || *d.Fields[2].A != "（无等号）" || *d.Fields[2].B != "\"\"" {
			t.Fatal(d)
		}
		q.LeftActual, q.RightActual = true, false
		q.Direction, q.Part = "response", "body"
		q.Right.RecordID = y.ID
		d = mustCompare(t, c, q)
		if d.Left.Code != 200 || d.Right.Message != "Delivered" || d.Right.Code != 403 || d.DurationDeltaMs != nil || !d.Incomplete || d.Kind != "text" {
			t.Fatal(d)
		}
		q.Direction = "request"
		if p := mustCompare(t, c, q); p.Right.Message != "" || !p.Incomplete {
			t.Fatal(p)
		}
		lookup := inspectQuery{messageQueryOptions: opt, Ref: ref, Actual: true}
		if v := mustInspect(t, c, lookup); v.Record.Message != "Delivered" || v.Fields[0].Value != "1" {
			t.Fatal(v)
		}
		for op, args := range map[string]any{"records_inspect": lookup, "records_compare": q} {
			input, _ := json.Marshal(args)
			if _, err := e.execute(command{Op: op, Path: root, Read: input}, nil); err != nil {
				t.Fatal(op, err)
			}
		}
	}
	native := func(op string, args any) any {
		raw, _ := json.Marshal(args)
		value, err := e.execute(command{Op: op, ID: x.ID, Action: "view", Read: raw}, nil)
		if err != nil {
			t.Fatal(err)
		}
		return value
	}
	view, _ := json.Marshal(native("detail", nil))
	if !bytes.Contains(view, []byte(`"Versions":{"request":"Request","sent":"Sent","response":"Response","delivered":"Delivered"}`)) {
		t.Fatal("missing version choices")
	}
	parsed := native("snapshot_inspect", inspectInput{x.Request, x.Response}).(inspect.Inspector)
	if parsed.Response.Fields[0].Value != "0" || !parsed.Groups[0].Fields[0].Flag {
		t.Fatal(parsed)
	}
	diff := native("snapshot_compare", compareInput{A: x.Response, B: x.Delivered, Part: "body",
		Times: &snapshotTimes{new(int64(910)), new(int64(254))}}).(snapshotComparison)
	if diff.Kind != "json" || !diff.Fields[0].Changed || *diff.DurationDeltaMs != -656 ||
		!diff.Summary.Fields[0].Changed || *diff.Summary.Fields[0].A != "503" || *diff.Summary.Fields[0].B != "200" {
		t.Fatal(diff)
	}
	bad := &Message{Body: []byte("bad"), Headers: http.Header{"Content-Encoding": {"gzip"}}}
	fallback := native("snapshot_compare", compareInput{A: bad, B: x.Delivered, Part: "body"}).(snapshotComparison)
	if fallback.Kind != "bytes" || len(fallback.Notices) < 2 {
		t.Fatal(fallback)
	}
	if !bytes.Equal(x.Response.Body, e.rows[x.ID].Response.Body) {
		t.Fatal("mutated body")
	}
}

func TestCompareGrantsAndRevocation(t *testing.T) {
	d := startRemoteTest(t)
	id := importShop(t, d.e, d.root)
	other := importShop(t, d.e, d.root)
	web, ai := d.pair("web"), d.pair("mcp")
	for _, bad := range [][]string{{"targets"}, {"headers", "headers"}, {"annotations"}} {
		if _, err := d.e.remoteCommand(command{Op: "remoteApprove", ID: web.id, IDs: []string{id}, DetailFields: bad}); err != errReadInvalid {
			t.Fatal(err)
		}
	}
	d.host(command{Op: "remoteApprove", ID: web.id, IDs: []string{id}, QueryFields: queryFields})
	d.host(command{Op: "remoteApprove", ID: ai.id, IDs: []string{id, other}, DetailFields: []string{"bodies"}})
	var caps remoteCapabilities
	d.post(web, "capabilities", "{}", 200, &caps)
	if len(caps.DetailFields) != 0 || slices.Contains(caps.Operations, "records_inspect") || !slices.Contains(caps.Operations, "records_compare") {
		t.Fatal(caps)
	}
	d.post(ai, "capabilities", "{}", 200, &caps)
	if len(caps.QueryFields) != 0 || !slices.Equal(caps.DetailFields, []string{"bodies"}) || !slices.Contains(caps.Operations, "records_inspect") {
		t.Fatal(caps)
	}
	for _, source := range []string{workingSet, closedHistory} {
		var page recordsPage
		d.post(web, "records_list", recordsQuery{SessionID: id, Source: source}, 200, &page)
		opt := messageQueryOptions{Source: source, Version: page.Version, Direction: "response", Part: "summary"}
		q := compareQuery{messageQueryOptions: opt, Left: page.Items[3].Ref, Right: page.Items[2].Ref}
		var comparison comparisonPage
		raw := d.post(web, "records_compare", q, 200, &comparison)
		if strings.Contains(raw, "try again") || strings.Contains(raw, "Orange") || *comparison.DurationDeltaMs != -656 {
			t.Fatal("unapproved content")
		}
		for _, part := range []string{"query", "headers", "body", "bytes", "form"} {
			q.Part, q.Direction = part, "request"
			lookup := inspectQuery{messageQueryOptions: q.messageQueryOptions, Ref: q.Left}
			d.post(web, "records_compare", q, 403, nil)
			d.post(web, "records_inspect", lookup, 403, nil)
			if part == "query" || part == "headers" {
				d.post(ai, "records_inspect", lookup, 403, nil)
				d.post(ai, "records_compare", q, 403, nil)
			}
		}
		q.Direction, q.Part, q.Limit = "response", "body", 1
		raw = d.post(ai, "records_compare", q, 200, &comparison)
		if comparison.Next == "" || !strings.Contains(raw, "try again") || comparison.Changed != 5 || len(comparison.Fields) != 1 {
			t.Fatal(comparison)
		}
		q.Cursor = comparison.Next
		d.post(web, "records_compare", q, 403, nil)
		d.post(ai, "records_compare", q, 200, &comparison)
		if comparison.Fields[0].Name != "code" {
			t.Fatal(comparison)
		}
		q.OnlyChanged = true
		d.post(ai, "records_compare", q, 409, nil)
		q.Cursor = ""
		q.Right.SessionID = other
		d.post(ai, "records_compare", q, 404, nil)
		q.Right.SessionID = id
		q.Right.InstanceID = uid()
		d.post(ai, "records_compare", q, 404, nil)
		q.Right.InstanceID = q.Left.InstanceID
		q.Right.RecordID = d.e.order[6]
		d.post(ai, "records_compare", q, 404, nil)
		q.Left.SessionID, q.Right.SessionID = other, other
		d.post(web, "records_compare", compareQuery{messageQueryOptions: opt, Left: q.Left, Right: q.Right}, 404, nil)
		lookup := inspectQuery{messageQueryOptions: q.messageQueryOptions, Ref: page.Items[3].Ref}
		d.post(ai, "records_inspect", lookup, 200, nil)
		lookup.Version = "stale"
		d.post(ai, "records_inspect", lookup, 409, nil)
		lookup.Version = ""
		d.post(ai, "records_inspect", lookup, 400, nil)
		lookup.Version = opt.Version
		lookup.Part = "query"
		d.post(ai, "records_inspect", lookup, 400, nil)
		lookup.Part = "all"
		d.post(ai, "records_inspect", lookup, 400, nil)
	}
	for _, op := range []string{"records_inspect", "records_compare"} {
		for _, bad := range []string{`{"detailFields":["bodies"]}`, `{"part":"body","actual":null}`, `{"Original":{}}`, `{"path":"x"}`, `{"limit":81}`} {
			d.post(ai, op, bad, 400, nil)
		}
	}
	d.post(ai, "snapshot_compare", "{}", 404, nil)
	d.post(ai, "snapshot_inspect", "{}", 404, nil)
	d.host(command{Op: "remoteRevoke", ID: ai.id})
	d.post(ai, "records_compare", "{}", 401, nil)
	d.post(ai, "records_inspect", "{}", 401, nil)
	d.post(web, "capabilities", "{}", 200, nil)
}

func TestCompareBudgetAndIsolation(t *testing.T) {
	e, root, id := newEngine(), t.TempDir(), uid()
	prefix := strings.Repeat("🍊", 16000)
	newRow := func(v string) Exchange {
		m := &Message{Headers: make(http.Header), Body: []byte(prefix + v), Size: int64(len(prefix) + len(v))}
		for i := 0; i < 24; i++ {
			m.Headers[fmt.Sprintf("X-%02d", i)] = []string{strings.Repeat("<", 5000) + v}
		}
		return Exchange{Summary: Summary{ID: uid(), Session: id, At: 1}, Response: m}
	}
	a, b := newRow("a"), newRow("b")
	if err := e.importRows(root, []Exchange{a, b}, nil, nil); err != nil {
		t.Fatal(err)
	}
	local := e.localReader(root)
	c := readClient{e: e, root: root, grant: uid(), sessions: map[string]bool{id: true}, detailFields: []string{"headers", "bodies"}}
	for _, source := range []string{workingSet, closedHistory} {
		page := mustRecords(t, local, recordsQuery{SessionID: id, Source: source})
		q := compareQuery{messageQueryOptions: messageQueryOptions{Source: source, Version: page.Version, Direction: "response", Part: "body"},
			Left: page.Items[1].Ref, Right: page.Items[0].Ref}
		result := mustCompare(t, c, q)
		f := result.Fields[0]
		if !result.Truncated || result.Incomplete || !f.Truncated || !f.Changed || !strings.HasSuffix(*f.A, "a") || !strings.HasSuffix(*f.B, "b") || !utf8.ValidString(*f.A) {
			t.Fatal("lost long tail")
		}
		q.Part = "bytes"
		q.OnlyChanged = true
		if p := mustCompare(t, c, q); p.Total != 8001 || p.Changed != 1 || *p.ByteChanges != 1 || p.Fields[0].Name != "0xfa00" || p.Next != "" {
			t.Fatal(p)
		}
		q.Part = "headers"
		q.OnlyChanged = false
		count := 0
		for {
			p := mustCompare(t, c, q)
			count += len(p.Fields)
			raw, _ := json.Marshal(p)
			if len(raw) > 128<<10 || !p.Truncated || len(p.Fields) == 0 || p.Total != 24 {
				t.Fatal("page bound")
			}
			q.Cursor = p.Next
			if q.Cursor == "" {
				break
			}
			fresh := c
			fresh.grant = uid()
			if _, err := fresh.compareRecords(t.Context(), q); err != errReadCursor {
				t.Fatal("cursor shared", err)
			}
			changed := q
			changed.RightActual = true
			if _, err := c.compareRecords(t.Context(), changed); err != errReadCursor {
				t.Fatal("changed version preference", err)
			}
		}
		if count != 24 {
			t.Fatal(count)
		}
		iq := inspectQuery{messageQueryOptions: q.messageQueryOptions, Ref: q.Left}
		v := mustInspect(t, c, iq)
		if !v.Truncated || v.Next == "" || len(v.Fields) >= 24 {
			t.Fatal("inspection bound")
		}
		q.Cursor = v.Next
		if _, err := c.compareRecords(t.Context(), q); err != errReadCursor {
			t.Fatal(err)
		}
		q.Cursor = ""
		ctx, cancel := context.WithCancel(t.Context())
		cancel()
		if _, err := c.compareRecords(ctx, q); err != context.Canceled {
			t.Fatal(err)
		}
		if _, err := c.inspectRecord(ctx, iq); err != context.Canceled {
			t.Fatal(err)
		}
		for range cap(e.reads.slots) {
			if err := e.reads.acquire(t.Context()); err != nil {
				t.Fatal(err)
			}
		}
		if _, err := c.inspectRecord(t.Context(), iq); err != errReadBusy {
			t.Fatal(err)
		}
		if _, err := c.compareRecords(t.Context(), q); err != errReadBusy {
			t.Fatal(err)
		}
		for range cap(e.reads.slots) {
			e.reads.release()
		}
		q.Version = "stale"
		if _, err := c.compareRecords(t.Context(), q); err != errReadRevision {
			t.Fatal(err)
		}
	}
}

func TestCompareFieldProjection(t *testing.T) {
	d, session := startRemoteTest(t), uid()
	const address, header, body = "value-url", "value-cookie", "value-body"
	makeRow := func(i int) Exchange {
		suffix := strconv.Itoa(i)
		text := "key=" + body + suffix
		return Exchange{
			Summary: Summary{ID: uid(), Session: session, At: int64(i), Method: "POST"},
			Request: &Message{
				Method: "POST", URL: "https://example.test/?" + address + "=" + suffix,
				Headers: http.Header{"Cookie": {"id=" + header + suffix}, "Content-Type": {"application/x-www-form-urlencoded"}},
				Body:    []byte(text), Size: int64(len(text)),
			},
		}
	}
	if err := d.e.importRows(d.root, []Exchange{makeRow(1), makeRow(2)}, nil, nil); err != nil {
		t.Fatal(err)
	}
	families := []struct {
		part, field, marker string
	}{
		{"summary", "", ""}, {"query", "url", address}, {"headers", "headers", header},
		{"form", "bodies", body}, {"body", "bodies", body}, {"bytes", "bodies", "6b 65 79 3d"},
	}
	for mask := 0; mask < 8; mask++ {
		var granted []string
		for i, field := range []string{"url", "headers", "bodies"} {
			if mask&(1<<i) != 0 {
				granted = append(granted, field)
			}
		}
		peer := d.pair("web")
		d.host(command{Op: "remoteApprove", ID: peer.id, IDs: []string{session}, DetailFields: granted})
		for _, source := range []string{workingSet, closedHistory} {
			var list recordsPage
			d.post(peer, "records_list", recordsQuery{SessionID: session, Source: source}, 200, &list)
			left, right := list.Items[0].Ref, list.Items[1].Ref
			// Reading a field never implicitly grants a search across it.
			d.post(peer, "records_analyze", analysisQuery{recordsQuery: recordsQuery{SessionID: session, Source: source},
				Ref: &left, Version: list.Version}, 403, nil)
			for _, family := range families {
				opts := messageQueryOptions{Source: source, Version: list.Version, Direction: "request", Part: family.part}
				status := 200
				if family.field != "" && !slices.Contains(granted, family.field) {
					status = 403
				}
				verify := func(raw string) {
					t.Helper()
					for _, marker := range []string{address, header, body, "6b 65 79 3d"} {
						if strings.Contains(raw, marker) != (status == 200 && marker == family.marker) {
							t.Fatalf("unexpected field projection for %v %s %s", granted, source, family.part)
						}
					}
				}
				if family.part != "summary" {
					verify(d.post(peer, "records_inspect", inspectQuery{messageQueryOptions: opts, Ref: left}, status, nil))
				}
				verify(d.post(peer, "records_compare", compareQuery{messageQueryOptions: opts, Left: left, Right: right}, status, nil))
			}
		}
		d.host(command{Op: "remoteRevoke", ID: peer.id})
	}
}

func TestComparePreviewBounds(t *testing.T) {
	// Content removed by the retention policy is never read into either
	// a field or a difference, even when it is present in an old import.
	prefix := bytes.Repeat([]byte{'x'}, bodyLimit)
	view := func(suffix string) *inspect.Message {
		data := append(bytes.Clone(prefix), suffix...)
		return inspectionMessage(&Message{Body: data, Size: int64(len(data))}, "body")
	}
	a, b := view("first"), view("second")
	d, err := inspect.Compare(t.Context(), a, b, "body")
	if err != nil || !d.Incomplete || d.Fields[0].Changed || len(*d.Fields[0].A) != bodyLimit {
		t.Fatal("read past preview", err)
	}
	oversize := compressed(t, "gzip", bytes.Repeat([]byte("z"), decodedLimit+1))
	m := inspectionMessage(&Message{Body: oversize, Headers: http.Header{"Content-Encoding": {"gzip"}}}, "body")
	if m.Decoded != nil || !strings.Contains(m.Issue, "256 KiB") {
		t.Fatal("decoder budget")
	}
	// Clipping must be defined at every position, including inside a
	// multi-byte character and in a header containing arbitrary octets.
	for _, raw := range []string{strings.Repeat("🍊", 1800), strings.Repeat("\x80", 5000)} {
		for _, at := range []int{0, 1, 257, len(raw) - 2, len(raw)} {
			cut := false
			got := clipValue(raw, at, &cut)
			if !cut || !utf8.ValidString(got) || len(got) > messageValueBytes+10 {
				t.Fatal("invalid clipped window", at, len(got))
			}
		}
	}
}

func TestCompareUnavailableRecords(t *testing.T) {
	e, root, session := newEngine(), t.TempDir(), uid()
	x := Exchange{Summary: Summary{Session: session, ID: uid(), At: 1, TimingMissing: true}}
	if err := e.importRows(root, []Exchange{x}, nil, nil); err != nil {
		t.Fatal(err)
	}
	c := e.localReader(root)
	for _, source := range []string{workingSet, closedHistory} {
		list := mustRecords(t, c, recordsQuery{Source: source, SessionID: session})
		ref := list.Items[0].Ref
		opts := messageQueryOptions{Source: source, Version: list.Version, Direction: "response", Part: "body"}
		iq := inspectQuery{messageQueryOptions: opts, Ref: ref}
		p := mustInspect(t, c, iq)
		if !p.Incomplete || p.Kind != "missing" || p.Total != 0 || p.Fields == nil || p.Record.Message != "" {
			t.Fatal("absent response appeared readable", p)
		}
		q := compareQuery{messageQueryOptions: opts, Left: ref, Right: ref, OnlyChanged: true}
		q.Part = "summary"
		d := mustCompare(t, c, q)
		if !d.Incomplete || d.Changed != 0 || d.Total != 3 || d.DurationDeltaMs != nil || d.Fields == nil || len(d.Fields) != 0 {
			t.Fatal("compared unknown values as measured", d)
		}
		iq.Cursor = uid()
		if _, err := c.inspectRecord(t.Context(), iq); err != errReadCursor {
			t.Fatal(err)
		}
		iq.Cursor, iq.Part = "", "summary"
		if _, err := c.inspectRecord(t.Context(), iq); err != errReadInvalid {
			t.Fatal(err)
		}
		q.Left.RecordID = uid()
		if _, err := c.compareRecords(t.Context(), q); err != errReadMissing {
			t.Fatal(err)
		}
		q.Left, q.Source = ref, "archive"
		if _, err := c.compareRecords(t.Context(), q); err != errReadScope {
			t.Fatal(err)
		}
	}
	if _, err := inspectSnapshot(t.Context(), inspectInput{}); err != errReadInvalid {
		t.Fatal(err)
	}
	if _, err := compareSnapshot(t.Context(), compareInput{Part: "all"}); err != errReadInvalid {
		t.Fatal(err)
	}
}

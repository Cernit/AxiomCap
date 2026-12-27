package main

import (
	"bytes"
	"encoding/json"
	"net/http"
	"os"
	"strings"
	"testing"
)

func sampleHAR(t *testing.T) []byte {
	t.Helper()
	b, err := os.ReadFile("../tools/shop.har")
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func commitHAR(t *testing.T, e *Engine, data []byte) importReport {
	t.Helper()
	return commitImport(t, e, "", "har", data)
}

func TestHAROfflineImportAndRoundTrip(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "guard"})
	defer e.switchMode(Config{Mode: "off"})
	report := commitHAR(t, e, append([]byte{0xef, 0xbb, 0xbf}, sampleHAR(t)...))
	if report.Count != 6 || report.Hosts != 2 || report.Failures != 1 || report.Comments != 1 ||
		report.Partial != 0 || report.Skipped != 0 || len(e.guardLog) != 0 {
		t.Fatalf("report: %+v", report)
	}
	rows := e.workingArchive(report.Session).Rows
	x := rows[0]
	if x.Source != harSource || x.CanReplay || !x.ReadOnly || x.Host != "shop.example.test" || x.Port != 443 ||
		!x.HasParameters || x.Protocol != "HTTPS/2" || x.ResponseType != "application/json" || x.Comment != "第一次库存记录" ||
		x.Duration != 135 || x.PreparationMs != 2 || x.UpstreamMs != 121 || x.TimingMissing || x.At != 1797466326000 {
		t.Fatalf("first: %+v", x.Summary)
	}
	if !rows[4].HasParameters || string(rows[4].Request.Body) != "item=Lime&qty=2" {
		t.Fatal("lost form")
	}
	if _, err := e.replay(x, x.Request); err == nil {
		t.Fatal("HAR must be read-only")
	}
	if r, err := e.search(report.Session, searchOptions{Term: "Lime", Scope: "responseBody"}); err != nil || len(r.Matches) != 3 {
		t.Fatalf("search: %v %v", r, err)
	}
	b, r := exportFixture(t, e, t.TempDir(), exportRequest{Session: report.Session, Format: "har"})
	if r.Count != 6 || r.OmittedBodies != 7 {
		t.Fatalf("preview: %+v", r)
	}
	for _, omitted := range []string{"page=1", "Lime", "第一次库存记录", "qty="} {
		if bytes.Contains(b, []byte(omitted)) {
			t.Errorf("HAR contains unchecked field %q", omitted)
		}
	}
	if !bytes.Contains(b, []byte("demo-only")) || !bytes.Contains(b, []byte("sample-only")) {
		t.Fatal("missing cookie headers")
	}
	reduced := commitHAR(t, newEngine(), b)
	if reduced.Partial != 6 || reduced.Comments != 0 {
		t.Fatalf("missing content: %+v", reduced)
	}
	opts := exportRequest{Format: "har", Session: report.Session, Query: true, Bodies: true, Comments: true}
	raw, _ := exportFixture(t, e, t.TempDir(), opts)
	again := newEngine()
	imported := commitHAR(t, again, raw)
	if imported.Count != 6 || imported.Partial != 0 {
		t.Fatalf("roundtrip: %+v", imported)
	}
	copyRows := again.workingArchive(imported.Session).Rows
	for i, a := range rows {
		b := copyRows[i]
		if a.ID == b.ID || a.Session == b.Session || b.Code != a.Code || a.Comment != b.Comment ||
			a.Request.URL != b.Request.URL || !bytes.Equal(a.Request.Body, b.Request.Body) ||
			!bytes.Equal(a.Response.Body, b.Response.Body) || a.Duration != b.Duration || a.At != b.At || a.Protocol != b.Protocol {
			t.Fatalf("roundtrip %d: %+v %+v", i, a, b)
		}
	}
	if copyRows[0].Request.Headers.Get("Cookie") != "example=demo-only" {
		t.Fatal("missing cookie header")
	}
	archive := t.TempDir()
	if err := e.importRows(archive, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	if _, err := e.execute(command{Op: "delete", Session: report.Session}, nil); err != nil {
		t.Fatal(err)
	}
	stored, _ := exportFixture(t, e, archive, opts)
	if !bytes.Equal(stored, raw) {
		t.Fatal("saved export changed")
	}
}

func TestHARVersionSelectionHeadersAndContent(t *testing.T) {
	e := newEngine()
	x := e.record(flow{Protocol: "HTTPS/2"}, "s")
	x.Method = "POST"
	x.Request = &Message{URL: "https://u:user-secret@api.example.test/a?x=secret&x=%2B&flag#secret", Method: x.Method,
		Headers: http.Header{"aUthorization": {"secret"}, "X-Tag": {"a", "b"}, "Referer": {"https://api.example.test/?ref=secret"}},
		Body:    []byte("secret"), Trailers: http.Header{"Trailer": {"trailer-secret"}}}
	x.Sent = &Message{URL: "https://api.example.test/edited", Method: "PUT", Body: []byte{0, 0xff}}
	x.Response = &Message{Code: 302, Headers: http.Header{"Location": {"/path?token=secret"}, "Set-Cookie": {"secret=v"}}, Body: []byte{0x00, 0xff}}
	data, _ := transform("gzip.encode", []byte(`{"value":"decoded"}`))
	x.Delivered = &Message{Code: 201, Body: data, Headers: http.Header{"Content-Encoding": {"gzip"}, "Content-Type": {"application/json"}, "X-Api-Key": {"secret"}}}
	x.Duration, x.WaitMs, x.PreparationMs, x.UpstreamMs = 200, 1600, 10, 125
	e.put(x)
	e.put(e.record(flow{Protocol: "DNS"}, "s"))
	summary, meta := exportFixture(t, e, t.TempDir(), exportRequest{Session: "s", Format: "har"})
	if bytes.Contains(summary, []byte("x=secret")) || !bytes.Contains(summary, []byte("/path?token=secret")) ||
		!bytes.Contains(summary, []byte("?ref=secret")) || meta.Skipped != 1 || meta.Count != 1 {
		t.Fatalf("wrong export scope: %s", summary)
	}
	raw, _ := exportFixture(t, e, t.TempDir(), exportRequest{Session: "s", Format: "har", IDs: []string{x.ID}, Bodies: true, Query: true})
	if !bytes.Contains(raw, []byte(`"encoding":"base64"`)) || !bytes.Contains(raw, []byte("user-secret")) ||
		bytes.Contains(raw, []byte("trailer-secret")) {
		t.Fatalf("binary response %s", raw)
	}
	var decoded struct{ Log struct{ Entries []harEntry } }
	if err := json.Unmarshal(raw, &decoded); err != nil {
		t.Fatal(err)
	}
	original := decoded.Log.Entries[0]
	if len(original.Request.QueryString) != 3 || original.Request.QueryString[1].Value != "+" ||
		original.Request.Method != "POST" || original.Response.Status != 302 || original.Timings.Receive != 65 {
		t.Fatalf("%+v", original)
	}
	round := newEngine()
	report := commitHAR(t, round, raw)
	rows := round.workingArchive(report.Session).Rows
	if rows[0].Request.URL != "https://u:user-secret@api.example.test/a?x=secret&x=%2B&flag" || !rows[0].ReadOnly || rows[0].CanReplay ||
		rows[0].Request.Headers.Get("Authorization") != "secret" || rows[0].Response.Headers.Get("Set-Cookie") != "secret=v" ||
		!bytes.Equal(rows[0].Response.Body, []byte{0x00, 0xff}) || strings.Join(rows[0].Request.Headers.Values("X-Tag"), ",") != "a,b" {
		t.Fatal("data lost")
	}
	actual, r := exportFixture(t, e, t.TempDir(), exportRequest{Session: "s", Format: "har", Bodies: true, Actual: true})
	if r.OmittedBodies != 1 || bytes.Contains(actual, []byte("user-secret")) {
		t.Fatalf("actual: %s", actual)
	}
	report = commitHAR(t, round, actual)
	rows = round.workingArchive(report.Session).Rows
	got := rows[0]
	if got.Method != "PUT" || !got.Request.Partial || got.Code != 201 || got.Path != "/edited" || got.WaitMs != 1600 ||
		got.Response.Headers.Get("X-Api-Key") != "secret" || got.Response.Headers.Get("Content-Encoding") != "gzip" || !got.Response.Decoded ||
		string(got.Response.Body) != `{"value":"decoded"}` || bodyPreview(got.Response).Notice != "" {
		t.Fatalf("invalid decoded exchange: %+v", got)
	}
	search, err := round.search(report.Session, searchOptions{Term: "decoded", Scope: "responseBody"})
	if err != nil || len(search.Matches) != 1 {
		t.Fatalf("double-decoded %v %v", search, err)
	}
	if string(x.Request.Body) != "secret" || x.Delivered.Headers.Get("X-Api-Key") != "secret" {
		t.Fatal("mutated original")
	}
}

func TestHARPreservesHeadersAndRepeatedText(t *testing.T) {
	e := newEngine()
	x := e.record(flow{Protocol: "HTTP/1.1"}, "s")
	x.Method = "GET"
	x.Request = &Message{Method: "GET", URL: "http://shop.example.test/cookies",
		Headers: http.Header{"Cookie": {"session=local-only"}, "Authorization": {"Bearer local-only"}}}
	body := []byte(`{"Cookie":"session=local-only","Authorization":"Bearer local-only"}`)
	compressed, err := transform("gzip.encode", body)
	if err != nil {
		t.Fatal(err)
	}
	x.Response = &Message{Code: 200, Headers: http.Header{"Content-Encoding": {"gzip"}}, Body: compressed}
	e.put(x)
	for _, include := range []bool{false, true} {
		data, report := exportFixture(t, e, t.TempDir(), exportRequest{Session: "s", Format: "har", Bodies: include})
		if bytes.Contains(encodeSession(t, report), []byte("local-only")) {
			t.Fatal("unexpected header sample in export summary")
		}
		round := newEngine()
		imported := commitHAR(t, round, data)
		rows := round.workingArchive(imported.Session).Rows
		var wantBody []byte
		if include {
			wantBody = body
		}
		if rows[0].Request.Headers.Get("Cookie") != "session=local-only" || rows[0].Request.Headers.Get("Authorization") != "Bearer local-only" ||
			!bytes.Equal(rows[0].Response.Body, wantBody) {
			t.Fatal("unexpected header or body after import")
		}
	}
}

func TestHARPreservesTokenAndRedirectHeaders(t *testing.T) {
	e := newEngine()
	x := e.record(flow{Protocol: "HTTPS/2"}, "s")
	x.Method = "GET"
	x.Request = &Message{Method: "GET", URL: "https://shop.example.test/?p=2", Headers: http.Header{
		"X-Csrf-Token": {"private"}, "X-Access-Token": {"private"}, "Api-Key": {"private"},
		"Referer": {"https://name:private@shop.example.test/?p=1"},
	}}
	x.Response = &Message{Code: 302, Headers: http.Header{
		"Location": {"https://name:private@shop.example.test/?p=3"}, "X-Api-Token": {"private"},
	}}
	e.put(x)
	data, _ := exportFixture(t, e, t.TempDir(), exportRequest{Session: "s", Format: "har", Query: true})
	round := newEngine()
	imported := commitHAR(t, round, data)
	rows := round.workingArchive(imported.Session).Rows
	if rows[0].Request.URL != x.Request.URL || rows[0].Request.Headers.Get("Referer") != x.Request.Headers.Get("Referer") ||
		rows[0].Response.Headers.Get("Location") != x.Response.Headers.Get("Location") || rows[0].Response.Headers.Get("X-Api-Token") != "private" {
		t.Fatalf("changed request or redirect: %s", data)
	}
	for _, name := range []string{"X-Csrf-Token", "X-Access-Token", "Api-Key"} {
		if rows[0].Request.Headers.Get(name) != "private" {
			t.Fatalf("changed %s header", name)
		}
	}
}

func TestHARCompressedBodiesKeepWireAndDecodedLengthsSeparate(t *testing.T) {
	for _, plain := range []string{"ok", strings.Repeat("ok", 2048)} {
		e := newEngine()
		compressed, err := transform("gzip.encode", []byte(plain))
		if err != nil {
			t.Fatal(err)
		}
		wire := int64(len(compressed))
		h := http.Header{"Content-Type": {"text/plain"}, "Content-Encoding": {"gzip"}}
		x := e.record(flow{Protocol: "HTTP/1.1"}, "live")
		x.Method, x.Code = "POST", 200
		x.Request = &Message{Method: "POST", URL: "http://shop.example.test/orders", Headers: h, Body: compressed, Size: wire}
		x.Response = &Message{Code: 200, Headers: h, Body: compressed, Size: wire}
		e.put(x)
		opts := exportRequest{Format: "har", Session: "live", Bodies: true}
		raw, _ := exportFixture(t, e, t.TempDir(), opts)
		for range 2 {
			next := newEngine()
			report := commitHAR(t, next, raw)
			x, _ := next.lookup(next.order[0])
			for _, m := range []*Message{x.Request, x.Response} {
				if report.Partial != 0 || m.Partial || m.Size != int64(len(plain)) || string(m.Body) != plain {
					t.Fatalf("compressed %d B, decoded %d B, retained %d B, reported %d B, partial %t", wire, len(plain), len(m.Body), m.Size, m.Partial)
				}
			}
			opts.Session = report.Session
			raw, _ = exportFixture(t, next, t.TempDir(), opts)
			var decoded struct{ Log struct{ Entries []harEntry } }
			if err := json.Unmarshal(raw, &decoded); err != nil {
				t.Fatal(err)
			}
			entry := decoded.Log.Entries[0]
			if entry.Request.BodySize != wire || entry.Response.BodySize != wire || entry.Response.Content.Size != int64(len(plain)) {
				t.Fatal("lost transfer or content size")
			}
		}
	}
}

func TestHARPreviewNeverWidensOrMutates(t *testing.T) {
	e := newEngine()
	for range rowLimit - 6 {
		e.put(e.record(flow{}, "s"))
	}
	data := sampleHAR(t)
	v, err := e.testImport("", "har", data, nil)
	if err != nil || v.Evictions != 0 || len(e.rows) != rowLimit-6 {
		t.Fatalf("premature import: %+v", v)
	}
	var expected importConfirmation
	if _, err = e.testImport("", "har", data, &expected); err == nil {
		t.Fatal("missing confirmation")
	}
	expected = v.importConfirmation
	e.put(e.record(flow{}, "s"))
	rev := e.rev
	if _, err = e.testImport("", "har", data, &expected); err == nil || rev != e.rev {
		t.Fatal("unexpected eviction")
	}
	expected.Evictions = 1
	data = append(data, ' ')
	if _, err = e.testImport("", "har", data, &expected); err == nil || rev != e.rev {
		t.Fatal("changed file imported")
	}
	warned, err := e.testImport("", "har", data, nil)
	if err != nil || warned.Evictions != 1 {
		t.Fatalf("no eviction warning: %+v", warned)
	}
	expected = warned.importConfirmation
	if err = e.annotate("s", e.order[0], "blue", "save me"); err != nil {
		t.Fatal(err)
	}
	if _, err = e.testImport("", "har", data, &expected); err == nil || e.dropped != 0 {
		t.Fatal("evicted a newly annotated record after confirmation")
	}
	r := commitHAR(t, e, data)
	if r.Evictions != 1 || len(e.order) != rowLimit || e.dropped != 1 {
		t.Fatal("incorrect eviction report")
	}
	for _, ids := range [][]string{{}, {"missing"}, {e.order[0]}} {
		if _, err = e.execute(phoneExport(t, t.TempDir(), "selection", exportRequest{Session: r.Session, Format: "har", IDs: ids}), nil); err == nil {
			t.Fatal("widened empty export")
		}
	}
	id := e.order[len(e.order)-1]
	q := exportRequest{Session: r.Session, Format: "har", Comments: true, IDs: []string{id}}
	export, _ := reviewPhoneExport(t, e, phoneExport(t, t.TempDir(), "selection", q))
	if err = e.annotate(r.Session, id, "", "new note"); err != nil {
		t.Fatal(err)
	}
	assertStaleExport(t, e, export)
}

func TestHARImportNeverEvictsWaitingBreakpoints(t *testing.T) {
	e := newEngine()
	for range rowLimit - 5 {
		x := e.record(flow{}, "live")
		x.Ticket = x.ID
		e.put(x)
	}
	data := sampleHAR(t) // Six new rows require one eviction.
	rev := e.rev
	if _, err := e.testImport("", "har", data, nil); err == nil || e.rev != rev || e.dropped != 0 {
		t.Fatal("preview should fail before modifying waiting records")
	}
	victim, _ := e.lookup(e.order[3])
	victim.Ticket = ""
	e.put(victim)
	r := commitHAR(t, e, data)
	if r.Evictions != 1 || e.dropped != 1 || len(e.order) != rowLimit {
		t.Fatal("wrong eviction count", r)
	}
	if _, found := e.lookup(victim.ID); found {
		t.Fatal("the released record is the only eligible victim")
	}
	for _, id := range e.order[:rowLimit-6] {
		if e.rows[id].Ticket != id {
			t.Fatal("lost a waiting record")
		}
	}
}

func TestHARStructuredFormAndInvalidResponseRemainDistinct(t *testing.T) {
	entry := harEntry{
		StartedDateTime: "2026-02-03T04:05:06.123+08:00",
		Request: harRequest{
			Method: "POST", URL: "https://shop.example.test/v1/checkout?tag=A&tag=B", HTTPVersion: "h3",
			Headers: harFields{{":method", "POST"}, {"X-Tag", "a"}, {"X-Tag", "b"}},
			PostData: &harPostData{MimeType: "application/x-www-form-urlencoded",
				Params: harFields{{"sku", "one"}, {"sku", "two"}}},
		},
	}
	x, ok := entry.asExchange("s")
	if !ok || x.Protocol != "HTTPS/3" || x.Response != nil || !x.TimingMissing || !x.Request.Partial ||
		len(x.Request.Body) != 0 || !strings.Contains(x.Note, "表单字段") ||
		strings.Join(x.Request.Headers.Values("X-Tag"), ",") != "a,b" || len(x.Request.Headers) != 2 {
		t.Fatal("fabricated response, timing, headers, or form bytes")
	}
	entry.Response = harResponse{Status: 200, Headers: harFields{{"Bad Field", "v"}}}
	if _, ok := entry.asExchange("s"); ok {
		t.Fatal("accepted malformed response field")
	}
	entry.Response.Headers = harFields{{"X-Tag", "line\r\nother: value"}}
	if _, ok := entry.asExchange("s"); ok {
		t.Fatal("accepted embedded line break")
	}
	entry.Response.Headers = nil
	for _, url := range []string{"http://host:0/", "https://host:99999/", "http://host:/"} {
		entry.Request.URL = url
		if _, ok := entry.asExchange("s"); ok {
			t.Fatalf("accepted invalid authority in %q", url)
		}
	}
}

func TestHARImportLimitsAndMalformedEntries(t *testing.T) {
	e := newEngine()
	for _, data := range [][]byte{nil, {0xff}, []byte(`{"log":{"version":"1.2","entries":{}}}`), []byte(`{"log":{"version":"1.2","entries":[]}}`),
		bytes.Repeat([]byte{'a'}, harLimit+1), []byte(`{"log":{"version":"1.2","entries":[` + strings.Repeat("null,", 500) + `null]}}`)} {
		if _, err := e.testImport("", "har", data, nil); err == nil {
			t.Fatal("accepted malformed or oversized HAR")
		}
	}
	huge := strings.Repeat("1", bodyLimit+1)
	entry := `{"startedDateTime":"2026-02-03T04:05:06Z","request":{"url":"https://example.test/a","method":"GET"},"response":{"status":200,"content":{"text":"` + huge + `"}}}`
	doc := `{"log":{"version":"1.2","entries":[{},null,` + entry + `,` + strings.Replace(entry, "https://", "file://", 1) + `]}}`
	r := commitHAR(t, e, []byte(doc))
	if r.Count != 1 || r.Skipped != 3 || r.Partial != 1 {
		t.Fatalf("invalid report: %+v", r)
	}
	x, _ := e.lookup(e.order[0])
	if !x.TimingMissing || len(x.Response.Body) != bodyLimit || x.Response.Size != bodyLimit+1 {
		t.Fatal("truncation or timing")
	}
	for _, enc := range []string{"base64", "weird"} {
		m := Message{Headers: http.Header{}}
		bad := "!not-base64!"
		m.loadHARBody(&bad, enc, "", 120)
		if !m.Partial || len(m.Body) > 0 {
			t.Fatal("corrupt body treated as valid")
		}
	}
}

func TestHARSamplePassiveReviewRequiresExplicitAction(t *testing.T) {
	e := newEngine()
	pluginCall(t, e, installTestPlugin(t, e, examplePlugin(t, "passive")))
	// Importing a second session while capturing must never authorize an
	// automatic review or let findings escape into the live notification.
	e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	report := commitHAR(t, e, sampleHAR(t))
	rows := e.workingArchive(report.Session).Rows
	if len(rows) != 6 {
		t.Fatal(len(rows))
	}
	for _, x := range rows {
		if x.Scan != "" || x.Findings != nil {
			t.Fatal("automatic access to imported row", x.ID)
		}
	}
	if _, err := e.recheck(report.Session); err != nil {
		t.Fatal(err)
	}
	for i, row := range rows {
		x := waitFor(t, e, func(x Exchange) bool { return x.ID == row.ID && x.Scan == "done" })
		want := ""
		if i == 0 {
			want = "cookiePlain,cookieScript"
		}
		if got := strings.Join(fieldIDs(x), ","); got != want {
			t.Fatal(i, got, want)
		}
		raw, _ := json.Marshal(x.Findings)
		if bytes.Contains(raw, []byte("sample-only")) || x.CanReplay {
			t.Fatal("private value or replay leaked")
		}
	}
	status, err := e.execute(command{Op: "health"}, nil)
	if err != nil || status.(map[string]any)["Flagged"] != 0 {
		t.Fatal(status, err)
	}
}

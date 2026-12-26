package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"hash/crc32"
	"io"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"syscall"
	"testing"
	"time"
)

func TestStreamingExportPropagatesWriteFailures(t *testing.T) {
	e := newEngine()
	session := importShop(t, e, "")
	q := exportRequest{Session: session}
	cancelled, cancel := context.WithCancel(t.Context())
	cancel()
	read, broken := io.Pipe()
	read.Close()
	defer broken.Close()
	for _, format := range []string{"json", "har"} {
		q.Format = format
		write := q.writeJSON
		if format == "har" {
			write = q.writeHAR
		}
		for _, tc := range []struct {
			out  limitedExport
			want error
		}{
			{limitedExport{t.Context(), 128, io.Discard}, errReadScope},
			{limitedExport{cancelled, sessionFileLimit, io.Discard}, context.Canceled},
			{limitedExport{t.Context(), sessionFileLimit, broken}, errStorage},
		} {
			source := exportSource{rows: e.workingArchive(session).Rows}
			if err := write(&tc.out, source, &exportReport{}); err != tc.want {
				t.Errorf("%s: expected %v, got %v", format, tc.want, err)
			}
		}
	}
}

func TestExportPreservesExactSelectionInBothSources(t *testing.T) {
	e := newEngine()
	root := t.TempDir()
	session := importShop(t, e, root)
	ids := []string{e.order[4], e.order[1], e.order[0]}
	for _, path := range []string{t.TempDir(), root} {
		b, report := exportFixture(t, e, path, exportRequest{Session: session, Format: "json", IDs: ids})
		var data sessionFile
		if err := json.Unmarshal(b, &data); err != nil {
			t.Fatal(err)
		}
		var got []string
		for _, x := range data.Rows {
			got = append(got, x.ID)
		}
		if !slices.Equal(got, ids) || (path == root) != (report.Source == closedHistory) {
			t.Errorf("%s: selected order changed from %v to %v", report.Source, ids, got)
		}
		for _, bad := range [][]string{{}, {ids[0], ids[0]}, {ids[0], uid()}} {
			cmd := phoneExport(t, path, "selection", exportRequest{Session: session, Format: "json", IDs: bad})
			if _, err := e.execute(cmd, nil); err == nil {
				t.Errorf("accepted empty, repeated or missing selection %v", bad)
			}
		}
	}
	// A caller can select a visible window that looks complete after evictions.
	// Explicit selections must not disclose whole-session markers.
	e.moments[session] = []moment{{ID: uid(), Label: "private"}}
	b, _ := exportFixture(t, e, t.TempDir(), exportRequest{Session: session, Format: "json", IDs: slices.Clone(e.order), Comments: true})
	var data sessionFile
	if err := json.Unmarshal(b, &data); err != nil || len(data.Moments) > 0 {
		t.Fatal("selected rows leaked session markers", err)
	}
}

func TestExportSelectionSpanningSavedAndUnsavedRows(t *testing.T) {
	e := newEngine()
	session := importShop(t, e, "")
	root := persistWorkingSession(t, e, session)
	saved := e.order[1]
	x := e.record(flow{Protocol: "DNS"}, session)
	e.put(x)
	q := exportRequest{Format: "json", Session: session, IDs: []string{x.ID, saved}}
	b, report := exportFixture(t, e, root, q)
	var data sessionFile
	if err := json.Unmarshal(b, &data); err != nil || report.Source != workingSet || len(data.Rows) != 2 ||
		data.Rows[0].ID != x.ID || data.Rows[1].ID != saved {
		t.Fatal("local export must use the entire selection in order", report, err)
	}

	// A paired client explicitly chose the saved file. Do not widen its scope.
	c := readClient{e: e, root: root, clientID: "viewer"}
	r, err := c.openRecording(t.Context(), session)
	if err != nil {
		t.Fatal(err)
	}
	q.Source, q.Version = closedHistory, r.version
	r.f.Close()
	if _, _, err := c.renderExport(t.Context(), q, io.Discard); err != errReadScope {
		t.Fatal("remote export included unsaved rows", err)
	}
	q.Version = "stale"
	if _, _, err := c.renderExport(t.Context(), q, io.Discard); err != errReadRevision {
		t.Fatal("accepted stale recording", err)
	}
}

func phoneExport(t testing.TB, root, action string, q exportRequest) command {
	t.Helper()
	raw, err := json.Marshal(q)
	if err != nil {
		t.Fatal(err)
	}
	return command{Op: "sessionExportPreview", Path: root, Action: action, Read: raw}
}

func reviewPhoneExport(t *testing.T, e *Engine, cmd command) (command, exportReview) {
	t.Helper()
	r, err := e.execute(cmd, nil)
	if err != nil {
		t.Fatal(err)
	}
	review := r.(exportReview)
	if review.Operation == "" || review.Expires <= time.Now().UnixMilli() {
		t.Fatal(review)
	}
	cmd.Op, cmd.Token = "sessionExport", review.Operation
	return cmd, review
}

func writePhoneExport(t *testing.T, e *Engine, cmd command, target *os.File) (any, error) {
	t.Helper()
	e.openExport = func(id string) int {
		if id != cmd.Token {
			t.Fatalf("unexpected document token %q", id)
		}
		fd, err := syscall.Dup(int(target.Fd()))
		if err != nil {
			t.Fatal(err)
		}
		return fd
	}
	return e.execute(cmd, nil)
}

func exportFixture(t *testing.T, e *Engine, root string, q exportRequest) ([]byte, exportReview) {
	t.Helper()
	q.All = q.IDs == nil
	cmd, report := reviewPhoneExport(t, e, phoneExport(t, root, "selection", q))
	return writeReviewedExport(t, e, cmd, report), report
}

func writeReviewedExport(t *testing.T, e *Engine, cmd command, report exportReview) []byte {
	t.Helper()
	f, err := os.CreateTemp(t.TempDir(), "export")
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if _, err := writePhoneExport(t, e, cmd, f); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(f.Name())
	if err != nil || len(data) != report.Bytes || !json.Valid(data) {
		t.Fatal("invalid export", err, len(data), report.Bytes)
	}
	return data
}

func assertStaleExport(t *testing.T, e *Engine, cmd command) {
	t.Helper()
	e.openExport = func(string) int {
		t.Fatal("opened destination after a stale preview")
		return -1
	}
	if _, err := e.execute(cmd, nil); err != errReadRevision {
		t.Fatal("expected a stale export to be rejected", err)
	}
}

func TestPhoneExportPickerBindsSelectionFormatAndGrant(t *testing.T) {
	d := startRemoteTest(t)
	peer := d.pair("web")
	session := importShop(t, d.e, d.root)
	q := exportRequest{Session: session, Format: "json", IDs: []string{d.e.order[4], d.e.order[1]}, Comments: true}
	cmd, review := reviewPhoneExport(t, d.e, phoneExport(t, d.root, "selection", q))
	if review.Source != closedHistory || review.Count != 2 || review.Marks != 0 {
		t.Fatal(review)
	}
	d.post(peer, "operations_get", map[string]string{"operationId": cmd.Token}, 404, nil)
	d.post(peer, "sessionExport", cmd.Read, 404, nil)
	target, err := os.CreateTemp(t.TempDir(), "target")
	if err != nil {
		t.Fatal(err)
	}
	defer target.Close()
	for _, change := range []func(*exportRequest){
		func(q *exportRequest) { q.IDs = []string{q.IDs[1], q.IDs[0]} },
		func(q *exportRequest) { q.All = true; q.IDs = nil },
		func(q *exportRequest) { q.Bodies = true },
		func(q *exportRequest) { q.Format = "har" },
	} {
		altered := q
		change(&altered)
		bad := cmd
		bad.Read, _ = json.Marshal(altered)
		if _, err := writePhoneExport(t, d.e, bad, target); err != errReadRevision {
			t.Fatalf("altered selection accepted: %v", err)
		}
	}
	if pos, _ := target.Seek(0, io.SeekCurrent); pos != 0 {
		t.Fatal("wrote without approval")
	}
	result, err := writePhoneExport(t, d.e, cmd, target)
	if err != nil || result.(mutationResult).State != "succeeded" {
		t.Fatal(result, err)
	}
	if _, err := writePhoneExport(t, d.e, cmd, target); err != nil {
		t.Fatal(err)
	}
	data, err := os.ReadFile(target.Name())
	var got sessionFile
	if err != nil || len(data) != review.Bytes || json.Unmarshal(data, &got) != nil || len(got.Rows) != 2 || got.Rows[0].ID != q.IDs[0] || got.Rows[1].ID != q.IDs[1] {
		t.Fatal("picker result was widened, reordered or written twice", err)
	}
	if len(d.e.mutationLog) != 1 || d.e.mutationLog[0].Client != "android" {
		t.Fatal(d.e.mutationLog)
	}
}

func TestPhoneExportOnlyIncludesMarkersForCompleteSavedLists(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	input, _ := reviewPhoneImport(t, e, command{Path: root, Action: "json", Data: jsonExample(t)})
	result, err := e.execute(input, nil)
	if err != nil {
		t.Fatal(err)
	}
	q := exportRequest{Session: result.(localImportResult).Session, Format: "json", Comments: true, IDs: slices.Clone(e.order)}
	slices.Reverse(q.IDs)
	check := func(action, source string, marks int) {
		t.Helper()
		cmd, review := reviewPhoneExport(t, e, phoneExport(t, root, action, q))
		if review.Source != source || review.Marks != marks || !q.All && review.Count != len(q.IDs) {
			t.Fatalf("%s: expected %d markers from %s, got %+v", action, marks, source, review)
		}
		// The picker counts available markers even when its switch is off.
		// Verify the switch against the actual bytes sent to the provider.
		var saved sessionFile
		if err := json.Unmarshal(writeReviewedExport(t, e, cmd, review), &saved); err != nil {
			t.Fatal(err)
		}
		if !q.Comments {
			marks = 0
		}
		if len(saved.Moments) != marks || len(saved.Rows) != review.Count {
			t.Fatalf("%s: wrote %d markers, %d rows", action, len(saved.Moments), len(saved.Rows))
		}
		for i, id := range q.IDs {
			if saved.Rows[i].ID != id {
				t.Fatalf("%s: row %d was reordered", action, i)
			}
		}
	}
	check("selection", closedHistory, 0)
	check("list", closedHistory, 2)
	q.Comments = false
	check("list", closedHistory, 2)
	q.Comments, q.IDs = true, q.IDs[1:]
	check("list", closedHistory, 0)
	q.IDs, q.All = nil, true
	check("", closedHistory, 2)
	// A complete-looking in-memory window is not evidence of a complete archive.
	root = t.TempDir()
	q.IDs, q.All = slices.Clone(e.order), false
	check("list", workingSet, 0)
}

func TestPhoneExportDuringCaptureAndStalePicker(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	session := importShop(t, e, "")
	q := exportRequest{Session: session, Format: "har", IDs: []string{e.order[0]}}
	cmd, review := reviewPhoneExport(t, e, phoneExport(t, root, "selection", q))
	if review.Source != workingSet {
		t.Fatal(review)
	}
	e.put(e.record(flow{}, session))
	target, err := os.CreateTemp(t.TempDir(), "target")
	if err != nil {
		t.Fatal(err)
	}
	defer target.Close()
	if _, err := writePhoneExport(t, e, cmd, target); err != nil {
		t.Fatal("arrival outside selection broke export", err)
	}
	cmd, _ = reviewPhoneExport(t, e, phoneExport(t, root, "selection", q))
	// The bytes would be identical because HAR doesn't carry highlights.
	// The selected row revision must still invalidate the approval.
	if err := e.annotate(session, q.IDs[0], "purple", ""); err != nil {
		t.Fatal(err)
	}
	if _, err := writePhoneExport(t, e, cmd, target); err != errReadRevision {
		t.Fatal(err)
	}
	r, err := e.localOperation(cmd.Token)
	if err != nil || r.State != "failed" || r.Error != "revision_conflict" {
		t.Fatal(r, err)
	}
	cmd, _ = reviewPhoneExport(t, e, phoneExport(t, root, "selection", q))
	e.localWrites[cmd.Token].expires = time.Now().Add(-time.Second)
	if _, err := writePhoneExport(t, e, cmd, target); err != errConfirmation {
		t.Fatal(err)
	}
	if expired, err := e.localOperation(cmd.Token); err != nil || expired.State != "expired" || expired.Error != errConfirmation.Error() {
		t.Fatal("missing expired receipt", expired, err)
	}
	if pos, _ := target.Seek(0, io.SeekCurrent); pos != int64(review.Bytes) {
		t.Fatal("stale picker wrote more bytes", pos)
	}
	cmd, _ = reviewPhoneExport(t, e, phoneExport(t, root, "selection", q))
	readOnly, err := os.Open(target.Name())
	if err != nil {
		t.Fatal(err)
	}
	if _, err := writePhoneExport(t, e, cmd, readOnly); err != errUnknown {
		t.Fatal("provider failure not retained", err)
	}
	readOnly.Close()
	if _, err := writePhoneExport(t, e, cmd, target); err != errUnknown {
		t.Fatal("retried a provider write", err)
	}
	if r, err := e.localOperation(cmd.Token); err != nil || r.State != "outcome_unknown" {
		t.Fatal(r, err)
	}
}

func TestPhoneReceiptLimitPreservesSubmittedOperations(t *testing.T) {
	e := newEngine()
	session := importShop(t, e, "")
	c := e.localReader("")
	row := e.rows[e.order[0]]
	q := annotationRequest{
		ID: uid(), Session: session, Source: workingSet, Highlight: &row.Highlight,
		Targets: []recordTarget{{row.ID, c.rowRevision(session, row.ID, row.changedAt)}},
	}
	first := q
	for range maxLocalReceipts {
		if result, err := c.annotateRecords(nil, q); err != nil || result.State != "succeeded" || *result.Changed != 0 {
			t.Fatal(result, err)
		}
		q.ID = uid()
	}
	if _, err := c.annotateRecords(nil, q); err != errReadBusy {
		t.Fatal("accepted an operation without receipt space", err)
	}
	if _, err := e.reviewLocal(mutationResult{Action: "session_delete"}, "digest", "check"); err != errReadBusy {
		t.Fatal("a preview displaced a submitted operation", err)
	}
	if r, err := c.annotateRecords(nil, first); err != nil || r.ID != first.ID || len(e.mutationLog) != 64 || e.mutationLog[0].ID == first.ID {
		t.Fatal("lost a receipt once its audit entry aged out", r, err)
	}
	e.localWrites[first.ID].expires = time.Now().Add(-time.Second)
	if _, err := c.annotateRecords(nil, q); err != nil || len(e.localWrites) != maxLocalReceipts {
		t.Fatal("did not reclaim expired space", err)
	}
	if _, err := e.localOperation(first.ID); err != errReadMissing {
		t.Fatal("expired receipt still visible", err)
	}
}

func TestPhoneExportRejectsSameSizeBodyReplacement(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	x := e.record(flow{Protocol: "HTTP/1.1"}, uid())
	x.Request = &Message{URL: "https://example.test/fixture", Method: "GET"}
	x.State = "已完成"
	x.Response = &Message{Code: 200, Body: bytes.Repeat([]byte{'a'}, bodyLimit), Size: bodyLimit + 4, Partial: true}
	if err := e.importRows(root, []Exchange{x}, nil, nil); err != nil {
		t.Fatal(err)
	}
	writeSuffix := func(data string) {
		buf := make([]byte, chunkHeader+len(data))
		binary.BigEndian.PutUint32(buf, uint32(len(data)))
		binary.BigEndian.PutUint32(buf[4:], crc32.ChecksumIEEE([]byte(data)))
		copy(buf[chunkHeader:], data)
		if err := os.WriteFile(filepath.Join(root, x.Session, x.ID+".res"), buf, 0600); err != nil {
			t.Fatal(err)
		}
	}
	writeSuffix("old!")
	q := exportRequest{Session: x.Session, Format: "json", All: true, Bodies: true}
	cmd, review := reviewPhoneExport(t, e, phoneExport(t, root, "", q))
	if !review.ExceedsImportLimits || review.Source != closedHistory {
		t.Fatal(review)
	}
	writeSuffix("new!")
	e.openExport = func(string) int {
		t.Fatal("opened the picker destination for a stale source")
		return -1
	}
	if _, err := e.execute(cmd, nil); err != errReadRevision {
		t.Fatal(err)
	}
}

func reviewPhoneImport(t *testing.T, e *Engine, cmd command) (command, localImportReport) {
	t.Helper()
	cmd.Op = "sessionImportPreview"
	value, err := e.execute(cmd, nil)
	if err != nil {
		t.Fatal(err)
	}
	report := value.(localImportReport)
	if report.Session != "" || report.Operation == "" || report.Count == 0 {
		t.Fatal(report)
	}
	cmd.Op, cmd.Token = "sessionImport", report.Operation
	return cmd, report
}

func TestPhoneImportRechecksFileSchemeAndAllVictims(t *testing.T) {
	for _, input := range []struct {
		format string
		data   []byte
		count  int
	}{
		{"har", sampleHAR(t), 6}, {"json", jsonExample(t), 7},
		{"http", []byte("GET /x HTTP/1.1\r\nHost: example.test\r\n\r\n"), 1},
		{"https", []byte("POST /binary HTTP/2\r\nHost: example.test\r\nContent-Length: 2\r\n\r\n\x00\xff"), 1},
	} {
		t.Run(input.format, func(t *testing.T) {
			e, root := newEngine(), t.TempDir()
			other := uid()
			for i := range rowLimit {
				x := e.record(flow{}, other)
				if i == 0 {
					x.Ticket = uid()
				}
				e.put(x)
			}
			before := e.rev
			cmd, preview := reviewPhoneImport(t, e, command{Path: root, Action: input.format, Data: input.data})
			if e.rev != before || e.dropped != 0 || preview.Count != input.count || preview.Evictions != input.count || !slices.Equal(preview.EvictedSessions, []string{other}) {
				t.Fatal(preview)
			}
			for _, changed := range []command{
				{Op: cmd.Op, Token: cmd.Token, Path: root, Action: input.format, Data: append(bytes.Clone(input.data), ' ')},
				{Op: cmd.Op, Token: cmd.Token, Path: t.TempDir(), Action: input.format, Data: input.data},
			} {
				if _, err := e.execute(changed, nil); err != errReadRevision {
					t.Fatal("changed document accepted", err)
				}
			}
			if input.format == "http" {
				changed := cmd
				changed.Action = "https"
				if _, err := e.execute(changed, nil); err != errReadRevision {
					t.Fatal("scheme changed", err)
				}
			}
			pinned, victim := e.order[0], e.order[1]
			if err := e.annotate(other, victim, "red", "review again"); err != nil {
				t.Fatal(err)
			}
			if _, err := e.execute(cmd, nil); err != errReadRevision {
				t.Fatal("approved new eviction set", err)
			}
			if entries, _ := os.ReadDir(root); len(entries) != 0 || e.dropped != 0 {
				t.Fatal("preview published data")
			}
			cmd.Token = ""
			cmd, _ = reviewPhoneImport(t, e, cmd)
			var wg sync.WaitGroup
			results := make([]localImportResult, 8)
			for i := range results {
				wg.Go(func() {
					got, err := e.execute(cmd, nil)
					if err != nil {
						t.Error(err)
						return
					}
					results[i] = got.(localImportResult)
				})
			}
			wg.Wait()
			for _, r := range results {
				if r.Session == "" || r.Session != results[0].Session || r.State != "succeeded" || r.Count != input.count {
					t.Fatal(r)
				}
			}
			if entries, _ := os.ReadDir(root); len(entries) != 1 || e.dropped != input.count || e.order[0] != pinned {
				t.Fatal("duplicate import or invalid eviction")
			}
			if row, ok := e.lookup(results[0].Record); input.count == 1 && (!ok || row.Session != results[0].Session || row.Source != "离线明文") {
				t.Fatal("missing plain HTTP row")
			}
			raw, _ := json.Marshal(e.mutationLog)
			if bytes.Contains(raw, []byte("example.test")) || bytes.Contains(raw, []byte(root)) || bytes.Contains(raw, []byte("查看库存")) {
				t.Fatal("content leaked into audit")
			}
		})
	}
}

func TestPhoneExportOpensProviderOnceAcrossConcurrentCallbacks(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	session := importShop(t, e, root)
	q := exportRequest{Session: session, Format: "json", All: true, Bodies: true}
	cmd, preview := reviewPhoneExport(t, e, phoneExport(t, root, "selection", q))
	reader, writer, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer reader.Close()
	defer writer.Close()
	received := make(chan []byte, 1)
	go func() {
		data, err := io.ReadAll(reader)
		if err != nil {
			t.Error(err)
		}
		received <- data
	}()
	entered, release := make(chan struct{}, 12), make(chan struct{})
	var once sync.Once
	unblock := func() { once.Do(func() { close(release) }) }
	defer unblock()
	e.openExport = func(id string) int {
		if id != preview.Operation {
			t.Error(id)
		}
		entered <- struct{}{}
		<-release
		fd, err := syscall.Dup(int(writer.Fd()))
		if err != nil {
			t.Error(err)
			return -1
		}
		return fd
	}
	var wg sync.WaitGroup
	for range cap(entered) {
		wg.Go(func() {
			r, err := e.execute(cmd, nil)
			if err != nil || r.(mutationResult).State != "succeeded" {
				t.Error(r, err)
			}
		})
	}
	select {
	case <-entered:
	case <-time.After(3 * time.Second):
		t.Fatal("provider not requested")
	}
	// Abandoned picker switches must not evict the in-flight receipt.
	var first string
	for range maxLocalPreviews + 1 {
		r, err := e.reviewLocal(mutationResult{Action: "session_export"}, "different", "")
		if err != nil {
			t.Fatal(err)
		}
		if first == "" {
			first = r.Operation
		}
	}
	if _, err := e.localOperation(first); err != errReadMissing {
		t.Fatal("oldest abandoned preview still retained", err)
	}
	if r, err := e.localOperation(cmd.Token); err != nil || r.State != "executing" {
		t.Fatal(r, err)
	}
	unblock()
	wg.Wait()
	writer.Close()
	data := <-received
	if len(entered) != 0 || len(data) != preview.Bytes || !json.Valid(data) || len(e.mutationLog) != 1 {
		t.Fatal("duplicate output", len(data), preview.Bytes, len(entered), e.mutationLog)
	}
	e.mu.Lock()
	e.localWrites[cmd.Token].expires = time.Now().Add(-time.Second)
	e.mu.Unlock()
	if _, err := e.execute(cmd, nil); err != errConfirmation || len(entered) != 0 {
		t.Fatal("a forgotten receipt must not become a new approval", err)
	}
}

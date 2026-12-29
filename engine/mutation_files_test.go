package main

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

type pendingMutation struct {
	Token string
	mutationResult
}

// Simulate Android's automatic dispatch at a deterministic point in tests.
func (d *remoteTest) task(p testPeer) pendingMutation {
	d.t.Helper()
	for _, task := range d.host(command{Op: "remoteStatus"}).Tasks {
		if task.ID == p.id && task.Action != "config_apply" {
			d.e.remote.mu.Lock()
			defer d.e.remote.mu.Unlock()
			d.e.mu.Lock()
			defer d.e.mu.Unlock()
			return pendingMutation{task.Token, d.e.remote.current.peers[p.key].proposal.result}
		}
	}
	d.t.Fatal("no queued task")
	return pendingMutation{}
}

func (d *remoteTest) runTask(p testPeer) mutationResult {
	d.t.Helper()
	cmd := command{Op: "mutationRun", ID: p.id, Token: d.task(p).Token}
	r, err := d.e.runMutation(cmd)
	if err != nil {
		d.t.Fatal(err)
	}
	if _, err = d.e.runMutation(cmd); err != errConfirmation {
		d.t.Fatal("task was reusable", err)
	}
	var queried mutationResult
	d.post(p, "operations_get", map[string]string{"operationId": r.ID}, 200, &queried)
	if r.State != "executing" && (queried.State != r.State || queried.Error != r.Error) {
		d.t.Fatal(r, queried)
	}
	return queried
}

func (d *remoteTest) upload(p testPeer, name string, data []byte) string {
	d.t.Helper()
	q := stageChunk{Upload: uid(), Name: name, Size: len(data)}
	var r fileChunk
	for q.Offset < len(data) {
		q.Data = data[q.Offset:min(q.Offset+chunkLimit, len(data))]
		d.post(p, "files_stage", q, 200, &r)
		if r.Next != q.Offset+len(q.Data) || r.File == "" || len(r.Data) != 0 {
			d.t.Fatal(r.Next)
		}
		q.Offset = r.Next
	}
	return r.File
}

func TestSessionTransfersBoundToGrantContentAndSelection(t *testing.T) {
	d := startRemoteTest(t)
	web, ai := d.pair("web"), d.pair("mcp")
	session := importShop(t, d.e, d.root)
	shop, err := os.ReadFile("../tools/shop.har")
	if err != nil {
		t.Fatal(err)
	}
	u := stageChunk{Upload: uid(), Name: "shop.har", Size: len(shop), Data: shop[:36]}
	var file fileChunk
	d.post(web, "files_stage", u, 200, &file)
	q := importRequest{uid(), file.File}
	d.post(web, "session_import", q, 404, nil)
	d.post(web, "files_stage", u, 200, &file)
	u.Data = bytes.Repeat([]byte(" "), 36)
	d.post(web, "files_stage", u, 409, nil)
	u.Offset, u.Data = 36, shop[36:]
	d.post(web, "files_stage", u, 200, &file)
	d.post(web, "files_read", readChunk{File: file.File}, 404, nil)
	q.ID = uid()
	d.post(ai, "session_import", q, 404, nil)
	var r mutationResult
	raw := d.post(web, "session_import", q, 200, &r)
	if r.State != "pending" || r.Count != 6 || r.Preview.Bytes != len(shop) || strings.Contains(raw, "confirmationId") {
		t.Fatal(raw)
	}
	confirm := d.task(web)
	d.post(web, "mutationDecide", "{}", 404, nil)
	d.post(web, "session_import", map[string]any{"operationId": q.ID, "fileId": q.File, "confirmed": true}, 400, nil)
	if _, err := d.e.runMutation(command{ID: ai.id, Token: confirm.Token}); err != errConfirmation {
		t.Fatal(err)
	}
	d.post(web, "session_import", importRequest{uid(), q.File}, 429, nil)
	imported := d.runTask(web)
	if imported.State != "succeeded" || imported.Session == session || imported.Session == "" {
		t.Fatal(imported)
	}
	d.post(web, "session_import", q, 200, &r)
	if r.Session != imported.Session {
		t.Fatal("retry created a second session")
	}
	d.post(web, "records_list", recordsQuery{Source: workingSet, SessionID: imported.Session}, 200, nil)
	d.post(web, "session_import", importRequest{uid(), q.File}, 404, nil)
	for _, source := range []string{workingSet, closedHistory} {
		var page recordsPage
		d.post(web, "records_list", recordsQuery{SessionID: session, Source: source}, 200, &page)
		if len(page.Items) != 6 {
			t.Fatal(page)
		}
		for _, format := range []string{"har", "json"} {
			ex := exportRequest{ID: uid(), Instance: d.e.reads.instance, Session: session, Source: source, Version: page.Version, Format: format, IDs: []string{page.Items[0].Ref.RecordID}, Bodies: true}
			d.post(ai, "session_export", ex, 200, nil)
			if second := d.runTask(ai); second.State != "succeeded" {
				t.Fatal(second)
			}
			d.post(web, "session_export", ex, 200, &r)
			if r.Count != 1 || r.State != "pending" {
				t.Fatal(r)
			}
			done := d.runTask(web)
			if done.State != "succeeded" || done.File == "" {
				t.Fatal(done)
			}
			d.post(ai, "files_read", readChunk{File: done.File}, 404, nil)
			d.post(web, "files_read", map[string]string{"fileId": done.File}, 400, nil)
			var data fileChunk
			d.post(web, "files_read", readChunk{File: done.File}, 200, &data)
			if len(data.Data) != r.Preview.Bytes || !json.Valid(data.Data) {
				t.Fatal("invalid download")
			}
			var a struct {
				Rows []json.RawMessage
				Log  struct {
					Entries []json.RawMessage `json:"entries"`
				} `json:"log"`
			}
			if err := json.Unmarshal(data.Data, &a); err != nil || len(a.Rows)+len(a.Log.Entries) != 1 {
				t.Fatal("selection widened", err)
			}
			d.post(web, "files_read", readChunk{File: done.File, Offset: data.Size}, 400, nil)
		}
	}
}

func TestStagedSessionUsesDiskWithinTheTransferQuota(t *testing.T) {
	d := startRemoteTest(t)
	web := d.pair("web")
	for name, limit := range map[string]int{"large.har": 512 << 20, "large.axcap": 8 << 30, "large.json": 8 << 30} {
		d.post(web, "files_stage", stageChunk{Upload: uid(), Name: name, Size: limit + 1, Data: []byte{1}}, 400, nil)
	}
	rows := make([]Exchange, rowLimit+1)
	for i := range rows {
		rows[i].Summary = Summary{ID: uid(), Session: "s", At: int64(i + 1), Protocol: "TCP"}
	}
	file := d.upload(web, "archive.axcap", encodeSession(t, archiveData{Version: 1, Rows: rows}))
	d.post(web, "session_import", importRequest{uid(), file}, 200, nil)
	r := d.runTask(web)
	if r.State != "succeeded" || r.Count != len(rows) || len(d.e.workingArchive(r.Session).Rows) != rowLimit {
		t.Fatal("expected the full recording and a bounded working set", r)
	}
	page := diskCall(t, d.e, command{Op: "recordPage", Path: d.root, Session: r.Session, Rev: rowLimit})
	if page["Count"] != len(rows) || page["Rows"].([]diskIndex)[0].At != 1 {
		t.Fatal("first uploaded record missing from disk")
	}
}

func TestSessionTransferConflictAndRevocation(t *testing.T) {
	d := startRemoteTest(t)
	session := importShop(t, d.e, d.root)
	web := d.pair("web")
	for _, name := range []string{"../shop.har", "a\\shop.har", "shop.har\n", "/tmp/x.proto", "a.txt"} {
		d.post(web, "files_stage", stageChunk{Upload: uid(), Name: name, Size: 1, Data: []byte{1}}, 400, nil)
	}
	shop, _ := os.ReadFile("../tools/shop.har")
	id := d.upload(web, "shop.har", shop)
	d.post(web, "session_import", importRequest{uid(), id}, 200, nil)
	p := d.e.remote.current.peers[web.key]
	p.files.mu.Lock()
	// An externally replaced document with a different, still valid digest.
	_, err := p.files.files[id].file.WriteAt([]byte(" "), int64(len(shop)-1))
	p.files.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	if r := d.runTask(web); r.State != "failed" || r.Error != "revision_conflict" {
		t.Fatal(r)
	}
	var page recordsPage
	d.post(web, "records_list", recordsQuery{SessionID: session, Source: workingSet}, 200, &page)
	q := exportRequest{ID: uid(), Instance: d.e.reads.instance, Session: session, Source: workingSet, Version: page.Version, Format: "har"}
	d.post(web, "session_export", q, 400, nil)
	q.All = true
	d.post(web, "session_export", q, 200, nil)
	if err := d.e.annotate(session, page.Items[0].Ref.RecordID, "red", ""); err != nil {
		t.Fatal(err)
	}
	if r := d.runTask(web); r.State != "failed" || r.Error != "revision_conflict" || r.File != "" {
		t.Fatal(r)
	}
	if err := d.e.waitChanges(session); err != nil {
		t.Fatal(err)
	}
	d.post(web, "records_list", recordsQuery{SessionID: session, Source: closedHistory}, 200, &page)
	q.Source, q.Version, q.ID = closedHistory, page.Version, uid()
	d.post(web, "session_export", q, 200, nil)
	if r := d.runTask(web); r.State != "succeeded" || r.File == "" {
		t.Fatal(r)
	}
	q.ID = uid()
	d.post(web, "session_export", q, 200, nil)
	d.e.mu.Lock()
	p.proposal.result.Expires = time.Now().Add(-time.Second).UnixMilli()
	d.e.mu.Unlock()
	var result mutationResult
	d.post(web, "operations_get", map[string]string{"operationId": q.ID}, 200, &result)
	if result.State != "expired" {
		t.Fatal(result)
	}
	q.ID = uid()
	d.post(web, "session_export", q, 200, nil)
	confirm := d.task(web)
	d.host(command{Op: "remoteRevoke", ID: web.id})
	if _, err := d.e.runMutation(command{ID: web.id, Token: confirm.Token}); err != errUnauthorized {
		t.Fatal(err)
	}
	for range 100 {
		p.files.mu.Lock()
		n := len(p.files.files)
		p.files.mu.Unlock()
		if n == 0 {
			break
		}
		time.Sleep(time.Millisecond)
	}
	p.files.mu.Lock()
	defer p.files.mu.Unlock()
	if len(p.files.files) != 0 {
		t.Fatal("staged files not released")
	}
	if leftover, _ := filepath.Glob(filepath.Join(d.root, ".transfer-*")); len(leftover) != 0 {
		t.Fatal(leftover)
	}
}

func TestFileChunkValidationExpiryQuotaAndRepeatedFailure(t *testing.T) {
	d := startRemoteTest(t)
	web := d.pair("web")
	p := d.e.remote.current.peers[web.key]
	bad := stageChunk{Upload: uid(), Name: "demo.har", Data: []byte{1}, Size: 1}
	raw, _ := json.Marshal(bad)
	for _, badData := range []string{`[1]`, `"A\nQ=="`, `"AR=="`} {
		d.post(web, "files_stage", strings.Replace(string(raw), `"AQ=="`, badData, 1), 400, nil)
	}
	d.post(web, "files_stage", strings.Replace(string(raw), `"offset":0,`, "", 1), 400, nil)
	bad.Name = "x\u202E.har"
	d.post(web, "files_stage", bad, 400, nil)
	bad.Name = "demo.har"
	bad.Data = make([]byte, chunkLimit+1)
	bad.Size = len(bad.Data)
	d.post(web, "files_stage", bad, 400, nil)
	// Never make a failed preview with a given operation ID executable later.
	upload := stageChunk{Upload: uid(), Name: "shop.har", Size: len(sampleHAR(t)), Data: sampleHAR(t)[:1]}
	var file fileChunk
	d.post(web, "files_stage", upload, 200, &file)
	req := importRequest{ID: uid(), File: file.File}
	d.post(web, "session_import", req, 404, nil)
	upload.Offset, upload.Data = 1, sampleHAR(t)[1:]
	d.post(web, "files_stage", upload, 200, &file)
	d.post(web, "session_import", req, 404, nil)
	var state mutationResult
	d.post(web, "operations_get", map[string]string{"operationId": req.ID}, 200, &state)
	if state.State != "failed" || state.Error != "not_found" {
		t.Fatal(state)
	}
	until := time.Now().Add(30 * time.Second).UnixMilli()
	p.files.mu.Lock()
	p.files.files[file.File].expires = until
	p.files.mu.Unlock()
	req.ID = uid()
	d.post(web, "session_import", req, 200, &state)
	if state.State != "pending" || state.Expires <= until {
		t.Fatal(state)
	}
	p.files.mu.Lock()
	p.files.files[file.File].expires = time.Now().Add(-time.Second).UnixMilli()
	p.files.mu.Unlock()
	if got := d.runTask(web); got.State != "failed" || got.Error != "not_found" {
		t.Fatal(got)
	}
	p.releaseFiles(file.File)
	for range maxTransfers {
		d.upload(web, "small.har", []byte("a"))
	}
	d.post(web, "files_stage", stageChunk{Upload: uid(), Name: "small.har", Data: []byte("a"), Size: 1}, 429, nil)
}

func TestExportOptionsAndExpiry(t *testing.T) {
	d := startRemoteTest(t)
	session := importShop(t, d.e, d.root)
	web := d.pair("web")
	var page recordsPage
	d.post(web, "records_list", recordsQuery{SessionID: session, Source: workingSet}, 200, &page)
	if page.Items[0].Revision == "" {
		t.Fatal("missing row version")
	}
	q := exportRequest{ID: uid(), Instance: d.e.reads.instance, Session: session, Source: workingSet, Version: page.Version, Format: "har", IDs: []string{page.Items[0].Ref.RecordID}}
	comments, bodies, allVersions := q, q, q
	comments.Comments, bodies.Bodies, allVersions.Format = true, true, "json"
	for _, opt := range []exportRequest{comments, bodies, allVersions} {
		opt.ID = uid()
		d.post(web, "session_export", opt, 200, nil)
		if got := d.runTask(web); got.State != "succeeded" {
			t.Fatal(got)
		}
	}
	d.post(web, "session_export", q, 200, nil)
	r := d.runTask(web)
	if r.State != "succeeded" || r.File == "" || r.FileExpires <= time.Now().UnixMilli() {
		t.Fatal(r)
	}
	peer := d.e.remote.current.peers[web.key]
	peer.files.mu.Lock()
	peer.files.files[r.File].expires = time.Now().Add(-time.Second).UnixMilli()
	peer.files.mu.Unlock()
	d.post(web, "files_read", readChunk{File: r.File}, 404, nil)
	var same mutationResult
	d.post(web, "session_export", q, 200, &same)
	if same.File != r.File || same.FileExpires != r.FileExpires {
		t.Fatal("reused ID renewed a download")
	}
}

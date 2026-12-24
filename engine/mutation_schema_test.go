package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSchemaChangesRequireReviewAndExactRevision(t *testing.T) {
	d := startRemoteTest(t)
	root := t.TempDir()
	d.e.remote.current.schemaRoot = root
	web, ai := d.pair("web"), d.pair("mcp")
	d.allowWrites(web, nil, "schema_list", "schema_import", "schema_select", "schema_remove")
	d.allowWrites(ai, nil, "schema_list")
	var current schemaCatalog
	d.post(web, "schema_list", "{}", 200, &current)
	if current.Revision == "" || current.Active != "" || current.Groups == nil {
		t.Fatal(current)
	}
	file := netlabSchema(t)
	id := d.upload(web, file.Name, file.Data)
	q := schemaImport{schemaRequest{uid(), current.Revision}, []string{id}}
	d.post(ai, "schema_import", q, 403, nil)
	d.post(web, "schema_import", q, 200, nil)
	if d.e.schemas.active.Load() != nil {
		t.Fatal("preview changed active schema")
	}
	if _, err := os.Stat(filepath.Join(root, "protobuf-schemas.json")); !os.IsNotExist(err) {
		t.Fatal("preview wrote a file")
	}
	r := d.decide(web, true)
	if r.State != "succeeded" || r.Revision == current.Revision || d.e.schemas.active.Load() == nil {
		t.Fatal(r)
	}
	raw := d.post(ai, "schema_list", "{}", 200, &current)
	if current.Revision != r.Revision || current.Active == "" || len(current.Groups) != 1 || strings.Contains(raw, "Data") || strings.Contains(raw, "Types") {
		t.Fatal(raw)
	}
	d.post(web, "schema_select", schemaTarget{schemaRequest{uid(), q.Expected}, new("")}, 409, nil)
	d.post(web, "schema_select", schemaTarget{schemaRequest{uid(), current.Revision}, new("")}, 200, nil)
	r = d.decide(web, true)
	if r.State != "succeeded" || d.e.schemas.active.Load() != nil {
		t.Fatal(r)
	}
	d.post(web, "schema_remove", schemaTarget{schemaRequest{uid(), r.Revision}, &current.Active}, 200, nil)
	fresh, err := d.e.schemas.command(command{Action: "select", ID: current.Active, Path: root, ExpectedRevision: r.Revision})
	if err != nil {
		t.Fatal(err)
	}
	if r = d.decide(web, true); r.Error != "revision_conflict" || d.e.schemas.active.Load() == nil {
		t.Fatal("stale removal applied", r)
	}
	d.post(web, "schema_remove", schemaTarget{schemaRequest{uid(), fresh.Revision}, &current.Active}, 200, nil)
	r = d.decide(web, true)
	d.post(web, "schema_list", "{}", 200, &current)
	if r.State != "succeeded" || len(current.Groups) != 0 || current.Active != "" || d.e.schemas.active.Load() != nil {
		t.Fatal(r, current)
	}
}

func TestSchemaLocalFileSwapAndRemotePhaseIsolation(t *testing.T) {
	e := newEngine()
	preview := command{Op: "schemaPreview", Action: "import", Files: []schemaFile{netlabSchema(t)}, Path: t.TempDir()}
	r, err := e.schemas.command(preview)
	if err != nil || r.FileDigest == "" || r.Active == "" || e.schemas.active.Load() != nil {
		t.Fatal(r, err)
	}
	commit := preview
	commit.Op, commit.Token, commit.ExpectedRevision = "protoSchema", r.FileDigest, r.BaseRevision
	commit.Files = []schemaFile{{"other.proto", []byte(`syntax="proto3";message Another{string text=1;}`)}}
	if _, err := e.schemas.command(commit); err != errReadRevision || e.schemas.active.Load() != nil {
		t.Fatal(err)
	}
}

func TestDeleteSessionAcrossPeersAndLocalPreview(t *testing.T) {
	d := startRemoteTest(t)
	session, other := importShop(t, d.e, d.root), importShop(t, d.e, d.root)
	web, ai := d.pair("web"), d.pair("mcp")
	d.allowWrites(web, []string{session}, "session_delete")
	d.allowWrites(ai, []string{session}, "session_delete", "records_annotate")
	q := deleteRequest{uid(), d.e.reads.instance, session}
	d.post(web, "session_delete", deleteRequest{uid(), q.Instance, other}, 404, nil)
	d.post(web, "session_delete", deleteRequest{uid(), uid(), session}, 404, nil)
	var r mutationResult
	d.post(web, "session_delete", q, 200, &r)
	if r.Preview.History != 6 || r.Preview.Working != 6 {
		t.Fatal(r)
	}
	preview, err := d.e.deleteSession(d.root, session, "", false, nil)
	if err != nil {
		t.Fatal(err)
	}
	mark := d.targets(ai, session)
	mark.Highlight = new("red")
	d.post(ai, "records_annotate", mark, 200, nil)
	if r = d.decide(web, true); r.Error != "revision_conflict" {
		t.Fatal(r)
	}
	if _, err = d.e.deleteSession(d.root, session, preview.Revision, true, nil); err != errReadRevision {
		t.Fatal(err)
	}
	q.ID = uid()
	d.post(web, "session_delete", q, 200, nil)
	d.post(ai, "session_delete", q, 200, nil)
	if r = d.decide(ai, true); r.State != "succeeded" {
		t.Fatal(r)
	}
	if r = d.decide(web, true); r.Error != "not_found" {
		t.Fatal(r)
	}
	var duplicate mutationResult
	d.post(ai, "session_delete", q, 200, &duplicate)
	if duplicate.State != "succeeded" {
		t.Fatal(duplicate)
	}
	if _, err = os.Stat(filepath.Join(d.root, session)); !os.IsNotExist(err) {
		t.Fatal("disk still present")
	}
	if _, err = os.Stat(filepath.Join(d.root, other)); err != nil {
		t.Fatal("unrelated archive lost")
	}
	for _, x := range d.e.rows {
		if x.Session == session {
			t.Fatal("resurrected memory row")
		}
	}
}

func TestDeleteReviewDetectsReplacedRecordingWithSameSizeAndMtime(t *testing.T) {
	d := startRemoteTest(t)
	session := importShop(t, d.e, d.root)
	web := d.pair("web")
	d.allowWrites(web, []string{session}, "session_delete")
	q := deleteRequest{uid(), d.e.reads.instance, session}
	dir := filepath.Join(d.root, session)
	path := filepath.Join(dir, "traffic")
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	before, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	parent, err := os.Stat(dir)
	if err != nil {
		t.Fatal(err)
	}
	d.post(web, "session_delete", q, 200, nil)
	tmp := path + ".replacement"
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(tmp, path); err != nil {
		t.Fatal(err)
	}
	for file, stat := range map[string]os.FileInfo{path: before, dir: parent} {
		if err := os.Chtimes(file, stat.ModTime(), stat.ModTime()); err != nil {
			t.Fatal(err)
		}
	}
	if got := d.decide(web, true); got.Error != "revision_conflict" {
		t.Fatal(got)
	}
	q.ID = uid()
	d.post(web, "session_delete", q, 200, nil)
	if _, err := os.ReadFile(path); err != nil {
		t.Fatal(err)
	}
	if got := d.decide(web, true); got.State != "succeeded" {
		t.Fatal(got)
	}
}

func TestTransferRejectsInvalidScopeAndForeignEvictions(t *testing.T) {
	d := startRemoteTest(t)
	id := importShop(t, d.e, d.root)
	for len(d.e.order) < rowLimit {
		d.e.put(d.e.record(flow{}, id))
	}
	peer := d.pair("web")
	d.allowWrites(peer, nil, "session_import")
	file := d.upload(peer, "shop.har", sampleHAR(t))
	if !strings.Contains(d.post(peer, "session_import", importRequest{uid(), file}, 403, nil), "forbidden") {
		t.Fatal("preview leaked another session")
	}
	if len(d.e.order) != rowLimit {
		t.Fatal("preview evicted rows")
	}
	for _, arg := range []string{"path", "fd", "token", "original", "confirmed", "action"} {
		b, _ := json.Marshal(map[string]any{"operationId": uid(), "fileId": file, arg: "not allowed"})
		d.post(peer, "session_import", string(b), 400, nil)
	}
	d.host(command{Op: "remoteRevoke", ID: peer.id})
	peer = d.pair("web")
	d.allowWrites(peer, []string{id}, "session_import")
	file = d.upload(peer, "shop.har", sampleHAR(t))
	d.post(peer, "session_import", importRequest{uid(), file}, 200, nil)
	before := d.review(peer)
	if before.Preview.Evictions != 6 {
		t.Fatal(before)
	}
	if err := d.e.annotate(id, d.e.order[0], "purple", ""); err != nil {
		t.Fatal(err)
	}
	if err := d.e.waitChanges(id); err != nil {
		t.Fatal(err)
	}
	if r := d.decide(peer, true); r.Error != "revision_conflict" {
		t.Fatal(r)
	}
	if len(d.e.order) != rowLimit {
		t.Fatal("stale commit evicted rows")
	}
}

func TestPhoneSchemaAndDeleteRecheckTargetsAndReplayOnlyReceipts(t *testing.T) {
	e := newEngine()
	root := t.TempDir()
	list := func() schemaList {
		t.Helper()
		catalog, err := e.schemas.command(command{Op: "schemaPreview", Path: root, Action: "list"})
		if err != nil {
			t.Fatal(err)
		}
		return catalog
	}
	review := func(action, id string, files ...schemaFile) command {
		t.Helper()
		cmd := command{Op: "schemaChangePreview", Path: root, Action: action, ID: id,
			Files: files, ExpectedRevision: list().Revision}
		r, err := e.execute(cmd, nil)
		if err != nil {
			t.Fatal(err)
		}
		cmd.Op, cmd.Token = "schemaChange", r.(localSchemaReview).Operation
		return cmd
	}
	commit := func(cmd command) mutationResult {
		t.Helper()
		result, err := e.execute(cmd, nil)
		if err != nil {
			t.Fatal(err)
		}
		r := result.(mutationResult)
		if r.State != "succeeded" || r.ID != cmd.Token {
			t.Fatal(r)
		}
		return r
	}
	add := review("import", "", netlabSchema(t))
	swap := add
	swap.Files = []schemaFile{{"other.proto", []byte(`syntax="proto3";message Other{}`)}}
	if _, err := e.execute(swap, nil); err != errReadRevision || list().Active != "" {
		t.Fatal("replaced document", err)
	}
	imported := commit(add)
	id := list().Active
	if id == "" || imported.Revision != list().Revision {
		t.Fatal("wrong revision")
	}
	remove := review("remove", id)
	off := review("select", "")
	commit(off)
	if _, err := e.execute(remove, nil); err != errReadRevision || list().Active != "" {
		t.Fatal("removed changed catalog", err)
	}
	if commit(add).Revision != imported.Revision || list().Active != "" {
		t.Fatal("duplicate import reactivated a group")
	}
	commit(review("remove", id))
	if len(list().Groups) != 0 || len(e.mutationLog) != 4 {
		t.Fatal(e.mutationLog)
	}

	session := importShop(t, e, root)
	preview := func() command {
		t.Helper()
		cmd := command{Op: "sessionDeletePreview", Path: root, Session: session}
		value, err := e.execute(cmd, nil)
		if err != nil {
			t.Fatal(err)
		}
		cmd.Op, cmd.Token = "sessionDelete", value.(deleteReview).Operation
		return cmd
	}
	del := preview()
	other := del
	other.Session = uid()
	if _, err := e.execute(other, nil); err != errReadRevision {
		t.Fatal("swapped target", err)
	}
	if err := e.annotate(session, e.order[0], "red", "new"); err != nil {
		t.Fatal(err)
	}
	if err := e.waitChanges(session); err != nil {
		t.Fatal(err)
	}
	if _, err := e.execute(del, nil); err != errReadRevision {
		t.Fatal("stale target", err)
	}
	del = preview()
	commit(del)
	// A target reappearing under the same name must never be removed
	// by a delayed second callback from the previous confirmation.
	dir := filepath.Join(root, session)
	if err := os.Mkdir(dir, 0700); err != nil {
		t.Fatal(err)
	}
	commit(del)
	if _, err := os.Stat(dir); err != nil || len(e.mutationLog) != 6 {
		t.Fatal(err, e.mutationLog)
	}
}

func TestDeleteReviewDetectsInPlaceBodyReplacement(t *testing.T) {
	e := newEngine()
	root := t.TempDir()
	session := importShop(t, e, root)
	body := filepath.Join(root, session, e.order[0]+".res")
	if err := os.WriteFile(body, []byte("before"), 0600); err != nil {
		t.Fatal(err)
	}
	first, err := e.deleteSession(root, session, "", false, nil)
	if err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(body)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(body, []byte("edited"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(body, info.ModTime(), info.ModTime()); err != nil {
		t.Fatal(err)
	}
	if _, err := e.deleteSession(root, session, first.Revision, true, nil); err != errReadRevision {
		t.Fatal("deleted a changed body", err)
	}
}

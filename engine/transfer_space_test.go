package main

import (
	"context"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

func (s *transferSpace) outstanding() int64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.promised
}

func TestPairedQuotaAndSharedStorage(t *testing.T) {
	d := startRemoteTest(t)
	a, b := d.pair("web"), d.pair("mcp")
	p := d.e.remote.current.peers[a.key]
	s := &d.e.remote.space
	var available atomic.Int64
	s.available = func(string) (int64, error) { return available.Load(), nil }
	for filename, size := range map[string]int{
		"new.AXCAP": 8 << 30, "old.json": 8 << 30, "shop.HAR": 512 << 20,
		"offline.https": 1 << 20, "types.proto": protoSourceLimit, "types.protoset": protoSetLimit,
	} {
		q := stageChunk{Upload: uid(), Name: filename, Size: size, Data: []byte("x")}
		available.Store(int64(size) + transferHeadroom - 1)
		var failure struct{ Error string }
		d.post(a, "files_stage", q, 422, &failure)
		if failure.Error != "storage_low" || s.outstanding() != 0 {
			t.Fatal("failed admission leaked a reservation", filename, failure, s.outstanding())
		}
		available.Add(1)
		var r fileChunk
		d.post(a, "files_stage", q, 200, &r)
		if r.Next != 1 || r.Size != size || s.outstanding() != int64(size)-1 {
			t.Fatal("wrong staged size", r, s.outstanding())
		}
		// A retry must not consume a second byte of disk budget.
		d.post(a, "files_stage", q, 200, nil)
		available.Add(-1)
		other := stageChunk{Upload: uid(), Name: "other.har", Size: 1, Data: []byte("a")}
		d.post(b, "files_stage", other, 422, nil)
		if size == transferLimit {
			d.post(a, "files_stage", other, 429, nil)
		}
		p.releaseFiles(r.File)
		if s.outstanding() != 0 {
			t.Fatal("release left a claim", s.outstanding())
		}
	}
	entries, err := os.ReadDir(d.root)
	if err != nil || len(entries) != 0 {
		t.Fatal("unpublished file left on disk", entries, err)
	}
}

func TestTransferRechecksFreeSpaceAndCleansUp(t *testing.T) {
	d := startRemoteTest(t)
	pc := d.pair("web")
	p := d.e.remote.current.peers[pc.key]
	s := &d.e.remote.space
	var free atomic.Int64
	free.Store(transferHeadroom + 10<<20)
	s.available = func(string) (int64, error) { return free.Load(), nil }
	q := stageChunk{Upload: uid(), Name: "data.json", Size: 10 << 20, Data: make([]byte, chunkLimit)}
	first, err := p.stage(q)
	if err != nil {
		t.Fatal(err)
	}
	free.Store(transferHeadroom)
	q.Offset = first.Next
	for q.Offset < 2*spaceCheckStep {
		next, err := p.stage(q)
		if err == errStorageLow {
			break
		}
		if err != nil {
			t.Fatal(err)
		}
		q.Offset = next.Next
	}
	if q.Offset >= 2*spaceCheckStep || s.outstanding() != 0 {
		t.Fatal("upload continued without disk space", q.Offset, s.outstanding())
	}
	if _, err := p.stage(q); err != errReadMissing {
		t.Fatal("upload survived low storage", err)
	}
	// Even a short transfer that never crosses the periodic check must
	// stop before the final chunk if another process fills the volume.
	free.Store(transferHeadroom + 2)
	q = stageChunk{Upload: uid(), Name: "small.json", Size: 2, Data: []byte("{")}
	if _, err := p.stage(q); err != nil {
		t.Fatal(err)
	}
	q.Offset, q.Data = 1, []byte("}")
	free.Store(transferHeadroom)
	if _, err := p.stage(q); err != errStorageLow || s.outstanding() != 0 {
		t.Fatal("accepted final block without disk space", err, s.outstanding())
	}

	// The phone has room for the upload, then loses its free space
	// between the import/export preview and the Android commit.
	free.Store(transferHeadroom + 10<<20)
	file := d.upload(pc, "one.har", sampleHAR(t))
	d.post(pc, "session_import", importRequest{uid(), file}, 200, nil)
	free.Store(transferHeadroom)
	if r := d.runTask(pc); r.Error != "storage_low" || len(d.e.order) != 0 {
		t.Fatal("import changed state after disk loss", r)
	}
	if entries, err := os.ReadDir(d.root); err != nil || len(entries) != 0 {
		t.Fatal("private recording leaked", entries, err)
	}
	free.Store(transferHeadroom + 10<<20)
	imported := d.finishTransfer(pc, "session_import", importRequest{uid(), file})
	var page recordsPage
	d.post(pc, "records_list", recordsQuery{Source: closedHistory, SessionID: imported.Session}, 200, &page)
	out := exportRequest{ID: uid(), Instance: d.e.reads.instance, Format: "json", All: true,
		Source: closedHistory, Version: page.Version, Session: imported.Session}
	d.post(pc, "session_export", out, 200, nil)
	free.Store(transferHeadroom)
	if r := d.runTask(pc); r.Error != "storage_low" || r.File != "" || s.outstanding() != 0 {
		t.Fatal("export survived disk loss", r)
	}
}

func TestTransferStorageFailure(t *testing.T) {
	for cause, want := range map[error]error{
		unix.ENOSPC: errStorageLow, unix.EDQUOT: errStorageLow, unix.EIO: errStorage,
	} {
		if got := storageFailure(&os.PathError{Op: "write", Path: "private", Err: cause}); got != want {
			t.Fatalf("%v: got %v, want %v", cause, got, want)
		}
	}
}

func TestTransferDiskLossWhilePublishing(t *testing.T) {
	d := startRemoteTest(t)
	pc := d.pair("web")
	s := &d.e.remote.space
	// Fail the first disk check after the commit has reserved its space.
	// A two-row JSON recording has already persisted row one by then.
	var loseSpace, sawRow atomic.Bool
	s.available = func(root string) (int64, error) {
		if loseSpace.Load() && s.promised > 0 {
			paths, _ := filepath.Glob(filepath.Join(root, ".import-*", "traffic"))
			if len(paths) == 1 {
				if info, err := os.Stat(paths[0]); err == nil && info.Size() > 0 {
					sawRow.Store(true)
				}
			}
			return transferHeadroom, nil
		}
		return transferHeadroom + 10<<20, nil
	}
	file := d.upload(pc, "two.json", []byte(`{"Version":1,"Rows":[
		{"ID":"a","Session":"one","Protocol":"TCP","At":1},
		{"ID":"b","Session":"one","Protocol":"TCP","At":2}]}`))
	d.post(pc, "session_import", importRequest{uid(), file}, 200, nil)
	loseSpace.Store(true)
	if r := d.runTask(pc); r.Error != "storage_low" || !sawRow.Load() || len(d.e.order) != 0 || s.outstanding() != 0 {
		t.Fatal("partial recording was not rolled back", r, sawRow.Load(), s.outstanding())
	}
	if entries, err := os.ReadDir(d.root); err != nil || len(entries) != 0 {
		t.Fatal("staging directory leaked", entries, err)
	}
	loseSpace.Store(false)
	imported := d.finishTransfer(pc, "session_import", importRequest{uid(), file})
	var page recordsPage
	d.post(pc, "records_list", recordsQuery{Source: closedHistory, SessionID: imported.Session}, 200, &page)
	out := exportRequest{ID: uid(), Instance: d.e.reads.instance, Format: "json", All: true,
		Source: closedHistory, Version: page.Version, Session: imported.Session}
	d.post(pc, "session_export", out, 200, nil)
	loseSpace.Store(true)
	if r := d.runTask(pc); r.Error != "storage_low" || r.File != "" || s.outstanding() != 0 {
		t.Fatal("incomplete download published", r)
	}
	if entries, err := os.ReadDir(d.root); err != nil || len(entries) != 1 || entries[0].Name() != imported.Session {
		t.Fatal("failed export affected the original recording", entries, err)
	}
}

func TestTransferIdleExpiryAndActiveReaders(t *testing.T) {
	d := startRemoteTest(t)
	pc := d.pair("web")
	p := d.e.remote.current.peers[pc.key]
	b := &p.files
	data := sampleHAR(t)
	q := stageChunk{Upload: uid(), Name: "demo.har", Size: len(data), Data: data[:1]}
	var r fileChunk
	d.post(pc, "files_stage", q, 200, &r)
	expireSoon := func(id string) {
		b.mu.Lock()
		defer b.mu.Unlock()
		f := b.files[id]
		f.expires = time.Now().Add(time.Second).UnixMilli()
		f.timer.Reset(time.Second)
	}
	expireSoon(r.File)
	q.Offset, q.Data = 1, data[1:]
	d.post(pc, "files_stage", q, 200, &r)
	if r.Expires < time.Now().Add(29*time.Minute).UnixMilli() {
		t.Fatal("chunk did not extend upload", r.Expires)
	}
	view, err := p.uploadReader(r.File, false)
	if err != nil {
		t.Fatal(err)
	}
	b.mu.Lock()
	view.file.expires = time.Now().Add(-time.Second).UnixMilli()
	_ = b.admitLocked(true, 1)
	b.mu.Unlock()
	if _, err := view.Read(make([]byte, 1)); err != nil || view.finish() <= time.Now().UnixMilli() {
		t.Fatal("reader lost its upload", err)
	}
	imported := d.finishTransfer(pc, "session_import", importRequest{uid(), r.File})
	var page recordsPage
	d.post(pc, "records_list", recordsQuery{Source: closedHistory, SessionID: imported.Session}, 200, &page)
	download := d.finishTransfer(pc, "session_export", exportRequest{ID: uid(), Instance: d.e.reads.instance,
		Session: imported.Session, Version: page.Version, Source: closedHistory, Format: "har", All: true})
	expireSoon(download.File)
	d.post(pc, "files_read", readChunk{File: download.File}, 200, &r)
	if r.Expires < time.Now().Add(29*time.Minute).UnixMilli() {
		t.Fatal("chunk did not extend download", r.Expires)
	}
	// An expired, incomplete file releases all unwritten bytes, even
	// without another request from this computer.
	q.Upload, q.Offset, q.Data = uid(), 0, data[:1]
	d.post(pc, "files_stage", q, 200, &r)
	b.mu.Lock()
	f := b.files[r.File]
	f.expires = time.Now().Add(-time.Second).UnixMilli()
	f.timer.Reset(time.Millisecond)
	b.mu.Unlock()
	deadline := time.Now().Add(3 * time.Second)
	for d.e.remote.space.outstanding() != 0 && time.Now().Before(deadline) {
		time.Sleep(time.Millisecond)
	}
	if d.e.remote.space.outstanding() != 0 {
		t.Fatal("expiry did not release the upload")
	}
}

func TestPairedLongPreviewResumesWithoutHTTPConnection(t *testing.T) {
	e := newEngine()
	ctx, revoke := context.WithCancel(t.Context())
	defer revoke()
	p := &remotePeer{ctx: ctx, reader: readClient{e: e}, mutations: make(map[string]*mutationJob)}
	wake, ready := make(chan struct{}, 1), make(chan struct{})
	e.remote.changed = func() { wake <- struct{}{} }
	id := uid()
	request, closeRequest := context.WithCancel(t.Context())
	defer closeRequest()
	call := func() (mutationResult, error) {
		return p.propose(request, mutationResult{Action: "session_import", ID: id}, id, func() (mutationPlan, error) {
			<-ready
			return mutationPlan{count: 150000}, nil
		})
	}
	r, err := call()
	if err != nil || r.State != "preparing" {
		t.Fatal(r.State, err)
	}
	if retry, err := call(); err != nil || retry.State != "preparing" || retry.ID != r.ID {
		t.Fatal("preparation was not idempotent", retry, err)
	}
	closeRequest()
	close(ready)
	select {
	case <-wake:
	case <-time.After(3 * time.Second):
		t.Fatal("Android was not notified")
	}
	got, err := p.operation(id)
	if err != nil || got.(mutationResult).State != "pending" || got.(mutationResult).Count != maxFrames {
		t.Fatal(got, err)
	}
}

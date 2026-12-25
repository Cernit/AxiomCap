package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
)

func (d *remoteTest) allowWrites(peer testPeer, ids []string, actions ...string) {
	d.t.Helper()
	d.host(command{Op: "remoteApprove", ID: peer.id, IDs: ids, Mutations: actions})
}

func (d *remoteTest) targets(peer testPeer, session string) annotationRequest {
	d.t.Helper()
	var page recordsPage
	d.post(peer, "records_list", recordsQuery{SessionID: session, Source: workingSet}, 200, &page)
	q := annotationRequest{ID: uid(), Instance: d.e.reads.instance, Session: session, Source: workingSet}
	for _, row := range page.Items {
		q.Targets = append(q.Targets, recordTarget{row.Ref.RecordID, row.Revision})
	}
	return q
}

func TestAnnotationGrantsVersionsAtomicityAndRecovery(t *testing.T) {
	d := startRemoteTest(t)
	id, other := importShop(t, d.e, d.root), importShop(t, d.e, d.root)
	web, ai := d.pair("web"), d.pair("mcp")
	d.allowWrites(web, []string{id}, "records_annotate")
	d.allowWrites(ai, []string{id})
	var caps remoteCapabilities
	d.post(web, "capabilities", "{}", 200, &caps)
	if !slices.Contains(caps.Operations, "records_annotate") || !slices.Contains(caps.Operations, "operations_get") || slices.Contains(caps.Operations, "capture_status") {
		t.Fatal(caps)
	}
	all := d.targets(web, id)
	if len(all.Targets) != 6 || all.Targets[0].Revision == "" || d.targets(ai, id).Targets[0].Revision != "" {
		t.Fatal("missing or leaked edit version")
	}
	one := all
	one.ID, one.Targets, one.Comment = uid(), one.Targets[1:2], new("  仅限本次 🧪  ")
	all.Highlight = new("green")
	d.post(ai, "records_annotate", one, 403, nil)
	d.post(ai, "operations_get", map[string]string{"operationId": one.ID}, 403, nil)
	var result mutationResult
	d.post(web, "records_annotate", one, 200, &result)
	if result.State != "succeeded" || *result.Changed != 1 {
		t.Fatal(result)
	}
	before := d.e.rev
	d.post(web, "records_annotate", one, 200, &result)
	d.post(web, "operations_get", map[string]string{"operationId": one.ID}, 200, &result)
	if result.ID != one.ID || result.State != "succeeded" || d.e.rev != before {
		t.Fatal(result)
	}
	one.Highlight = new("red")
	d.post(web, "records_annotate", one, 409, nil)
	d.post(web, "records_annotate", all, 409, nil)
	if d.e.rev != before {
		t.Fatal("partial commit")
	}
	all = d.targets(web, id)
	all.Highlight = new("green")
	d.post(web, "records_annotate", all, 200, &result)
	if *result.Changed != 6 {
		t.Fatal(result)
	}
	ref := recordRef{d.e.reads.instance, id, one.Targets[0].ID}
	q := recordLookup{Ref: ref, Source: workingSet}
	var detail recordDetail
	d.post(web, "records_get", q, 200, &detail)
	if detail.Annotation == nil || detail.Annotation.Highlight != "green" || detail.Annotation.Comment != "仅限本次 🧪" {
		t.Fatal(detail)
	}
	raw := d.post(ai, "records_get", q, 200, nil)
	if strings.Contains(raw, "annotation") || strings.Contains(raw, "仅限") || strings.Contains(raw, "revision") {
		t.Fatal(raw)
	}
	if err := d.e.waitChanges(id); err != nil {
		t.Fatal(err)
	}
	e := newEngine()
	if _, err := e.recordCommand(command{Op: "recordOpen", Session: id, Path: d.root}); err != nil {
		t.Fatal(err)
	}
	if row, ok := e.lookup(ref.RecordID); !ok || row.Comment != "仅限本次 🧪" || row.Highlight != "green" {
		t.Fatal("annotation not saved")
	}
	status := d.host(command{Op: "remoteStatus"})
	b, _ := json.Marshal(status)
	if len(status.Audit) != 2 || strings.Contains(string(b), "仅限") {
		t.Fatal("duplicate or sensitive audit")
	}
	fresh := d.targets(web, id)
	fresh.Highlight = new("blue")
	for _, change := range []func(*annotationRequest){
		func(q *annotationRequest) { q.Session = other },
		func(q *annotationRequest) { q.Instance = uid() },
		func(q *annotationRequest) { q.Targets = []recordTarget{q.Targets[0], {uid(), "missing"}} },
	} {
		bad := fresh
		change(&bad)
		d.post(web, "records_annotate", bad, 404, nil)
	}
	fresh.Targets = append(fresh.Targets, fresh.Targets[0])
	d.post(web, "records_annotate", fresh, 400, nil)
	fresh.Targets = fresh.Targets[:2]
	fresh.Comment = new("")
	d.post(web, "records_annotate", fresh, 400, nil)
	fresh.Targets = fresh.Targets[:1]
	fresh.Comment = new(strings.Repeat("🧪", 501))
	d.post(web, "records_annotate", fresh, 400, nil)
	fresh.Comment = new("")
	fresh.Source = closedHistory
	d.post(web, "records_annotate", fresh, 400, nil)
	fresh.Source = workingSet
	d.post(web, "records_annotate", fresh, 200, nil)
	d.host(command{Op: "remoteRevoke", ID: web.id})
	d.post(web, "operations_get", map[string]string{"operationId": one.ID}, 401, nil)
	d.host(command{Op: "remoteStop"})
	offline := d.host(command{Op: "remoteStatus"})
	if offline.Port != 0 || len(offline.Peers) != 0 || len(offline.Audit) == 0 || offline.Audit[len(offline.Audit)-1].ID != fresh.ID {
		t.Fatal("phone could not inspect the outcome with the listener off")
	}
}

func TestConcurrentAnnotationAndGrantIsolation(t *testing.T) {
	d := startRemoteTest(t)
	session := importShop(t, d.e, d.root)
	web, ai := d.pair("web"), d.pair("mcp")
	d.allowWrites(web, []string{session}, "records_annotate")
	d.allowWrites(ai, []string{session}, "records_annotate")
	q := d.targets(web, session)
	q.Highlight = new("purple")
	d.post(ai, "records_annotate", q, 409, nil)
	// A different arrival must not invalidate the selected rows.
	d.e.mu.Lock()
	p := d.e.remote.current.peers["web"]
	d.e.putLocked(d.e.record(flow{}, session))
	d.e.mu.Unlock()
	var wg sync.WaitGroup
	for range 16 {
		wg.Go(func() {
			r, err := p.reader.annotateRecords(p, q)
			if err != nil || r.ID != q.ID || *r.Changed != 6 {
				t.Error(r, err)
			}
		})
	}
	wg.Wait()
	if len(d.e.mutationLog) != 1 {
		t.Fatal("operation executed twice")
	}
	d.post(ai, "operations_get", map[string]string{"operationId": q.ID}, 404, nil)
	q2 := d.targets(ai, session)
	q2.Highlight, q2.ID = new("orange"), q.ID
	q2.Targets = q2.Targets[1:]
	d.post(ai, "records_annotate", q2, 200, nil)
}

func TestAnnotationWriteFailureReportedOnce(t *testing.T) {
	d := startRemoteTest(t)
	session := importShop(t, d.e, d.root)
	p := d.pair("web")
	d.allowWrites(p, []string{session}, "records_annotate")
	q := d.targets(p, session)
	q.Highlight = new("purple")
	if err := os.Remove(filepath.Join(d.root, session, "traffic")); err != nil {
		t.Fatal(err)
	}
	var r mutationResult
	for range 2 {
		d.post(p, "records_annotate", q, 200, &r)
		if r.State != "outcome_unknown" || r.Error != "outcome_unknown" || *r.Changed != 6 {
			t.Fatal(r)
		}
	}
	if len(d.e.mutationLog) != 1 {
		t.Fatal("commit repeated")
	}
}

func TestMutationInputsAndFullWorkingSet(t *testing.T) {
	d := startRemoteTest(t)
	session := uid()
	for range rowLimit {
		d.e.put(d.e.record(flow{}, session))
	}
	web := d.pair("web")
	for _, grant := range []command{
		{Mutations: []string{"session_export"}, DetailFields: []string{"url"}},
		{Mutations: []string{"records_replay"}, DetailFields: []string{"headers", "url"}},
		{Mutations: []string{"schema_import"}},
		{Mutations: []string{"session_delete", "session_delete"}},
	} {
		grant.ID, grant.IDs, grant.Op = web.id, []string{session}, "remoteApprove"
		if _, err := d.e.remoteCommand(grant); err != errReadInvalid {
			t.Fatalf("accepted incomplete grant: %v", grant.Mutations)
		}
	}
	d.allowWrites(web, []string{session}, "records_annotate")
	request := annotationRequest{ID: uid(), Instance: d.e.reads.instance, Session: session, Source: workingSet, Highlight: new("green")}
	for query := (recordsQuery{SessionID: session, Source: workingSet}); ; {
		var page recordsPage
		d.post(web, "records_list", query, 200, &page)
		for _, row := range page.Items {
			request.Targets = append(request.Targets, recordTarget{row.Ref.RecordID, row.Revision})
		}
		if page.Next == "" {
			break
		}
		query.Cursor = page.Next
	}
	if len(request.Targets) != rowLimit {
		t.Fatal("unexpected fixture size")
	}
	raw, _ := json.Marshal(request)
	if len(raw) <= maxReadInput || len(raw) > maxMutationInput {
		t.Fatal(len(raw))
	}
	before := d.e.rev
	for _, body := range []string{
		strings.Replace(string(raw), `"highlight":`, `"highlight":"","highlight":`, 1),
		strings.Replace(string(raw), `"highlight":`, `"Highlight":"red","highlight":`, 1),
		strings.Replace(string(raw), `"revision":`, `"revi\u0073ion":"first","revision":`, 1),
		strings.Replace(string(raw), `"revision":`, `"revision":null,"revision":`, 1),
		string(raw[:len(raw)-1]) + `,"comment":null}`,
		strings.Repeat(" ", maxMutationInput+1-len(raw)) + string(raw),
	} {
		d.post(web, "records_annotate", body, 400, nil)
	}
	one := request
	one.Targets = one.Targets[:1]
	one.Comment = new(strings.Repeat(" ", 501))
	d.post(web, "records_annotate", one, 400, nil)
	one.Comment = nil
	single, _ := json.Marshal(one)
	d.post(web, "records_annotate", string(single[:len(single)-1])+",\"comment\":\"\xff\"}", 400, nil)
	if d.e.rev != before {
		t.Fatal("invalid input applied")
	}
	var result mutationResult
	d.post(web, "records_annotate", request, 200, &result)
	if *result.Changed != rowLimit || d.e.rev != before+1 {
		t.Fatal("not one atomic update")
	}
}

func TestAnnotationLocalReceiptSurvivesOtherEdits(t *testing.T) {
	e := newEngine()
	x := e.record(flow{}, uid())
	e.put(x)
	c := e.localReader(t.TempDir())
	page, err := c.listRecords(t.Context(), recordsQuery{Source: workingSet, SessionID: x.Session})
	if err != nil {
		t.Fatal(err)
	}
	q := annotationRequest{ID: uid(), Source: workingSet, Session: x.Session, Targets: []recordTarget{{x.ID, page.Items[0].Revision}}, Comment: new("local")}
	var wg sync.WaitGroup
	for range 12 {
		wg.Go(func() {
			r, err := c.annotateRecords(nil, q)
			if err != nil || r.State != "succeeded" || r.Changed == nil || *r.Changed != 1 {
				t.Errorf("late duplicate: %v %v", r, err)
			}
		})
	}
	wg.Wait()
	if err := e.annotate(x.Session, x.ID, "green", "later"); err != nil {
		t.Fatal(err)
	}
	if r, err := c.annotateRecords(nil, q); err != nil || *r.Changed != 1 {
		t.Fatal(r, err)
	}
	q.Comment = new("local ")
	if _, err := c.annotateRecords(nil, q); err != errReadRevision {
		t.Fatal(err)
	}
	if row, _ := e.lookup(x.ID); row.Comment != "later" {
		t.Fatal("retry overwrote a later edit")
	}
}

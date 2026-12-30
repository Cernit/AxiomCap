package main

import (
	"context"
	"encoding/json"
	"os"
	"slices"
	"testing"
)

func practiceFiles(t *testing.T) []byte {
	t.Helper()
	var files []map[string]any
	for _, asset := range []string{"shop-actions.axcap", "shop.har", "netlab.axcap"} {
		data, err := os.ReadFile("../tools/fixtures/sessions/" + asset)
		if err != nil {
			t.Fatal(err)
		}
		format := "json"
		if asset == "shop.har" {
			format = "har"
		}
		files = append(files, map[string]any{"Format": format, "Data": data})
	}
	b, err := json.Marshal(map[string]any{"Files": files})
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestPracticeDoesNotDisplaceOrPublishRecords(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	real := uid()
	for range rowLimit {
		e.put(e.record(flow{Host: "original.test"}, real))
	}
	order, rev := slices.Clone(e.order), e.rev
	result, err := e.execute(command{Op: "practiceOpen", Read: practiceFiles(t)}, nil)
	if err != nil {
		t.Fatal(err)
	}
	token := result.(map[string]any)["Practice"].(string)
	p := e.practice.Load()
	if p == nil || len(p.rows) != 45 || len(p.moments) != 2 || len(p.history.stores) != 0 {
		t.Fatal("incomplete or persisted practice data")
	}
	shop := p.rows[p.order[0]].Session
	if len(p.moments[shop]) != 12 || len(p.workingArchive(shop).Rows) != 32 {
		t.Fatal("incorrect practice session")
	}
	query := exploreQuery{Session: shop, Rows: map[string]int64{}}
	for id, row := range p.rows {
		if !row.ReadOnly || row.CanReplay || row.Ticket != "" {
			t.Fatal("practice row can affect traffic")
		}
		if row.Session == shop {
			query.Rows[id] = row.changedAt
		}
	}
	read, _ := json.Marshal(query)
	raw, err := e.execute(command{Op: "snapshot_explore", Practice: token, Read: read}, nil)
	if err != nil {
		t.Fatal(err)
	}
	report := raw.(exploreReport)
	if report.Total != 32 || report.Missing != 0 || report.Limited {
		t.Fatal("could not explore all shop records")
	}
	id := p.order[0]
	if _, err = e.execute(command{Op: "detail", ID: id, Practice: token}, nil); err != nil {
		t.Fatal(err)
	}
	if _, err = e.execute(command{Op: "detail", ID: id}, nil); err == nil {
		t.Fatal("practice detail visible outside practice")
	}
	if _, err = e.execute(command{Op: "detail", ID: order[0], Practice: token}, nil); err == nil {
		t.Fatal("personal detail visible to practice")
	}
	if _, err = e.execute(command{Op: "sessionImport", Practice: token}, nil); err != errReadScope {
		t.Fatal("practice accepted a persistent operation", err)
	}
	projection, err := e.localReader(root).listSessions(context.Background(), pageRequest{})
	if err != nil || len(projection.Items) != 1 || projection.Items[0].SessionID != real {
		t.Fatal("practice was published in sessions_list", err)
	}
	if !slices.Equal(order, e.order) || e.rev != rev || e.dropped != 0 || len(e.moments) != 0 || e.history.revision != 0 {
		t.Fatal("opening practice changed the working set")
	}
}

func TestPracticeIsAtomicAndOnlyLivesForOneVisit(t *testing.T) {
	e := newEngine()
	input := practiceFiles(t)
	open := func() *Engine {
		t.Helper()
		if _, err := e.execute(command{Op: "practiceOpen", Read: input}, nil); err != nil {
			t.Fatal(err)
		}
		return e.practice.Load()
	}
	p := open()
	first := p.rows[p.order[0]]
	note := "practice only"
	q := p.localReader("").testLabels(first.Session, []string{first.ID}, "purple", &note)
	raw, _ := json.Marshal(q)
	if _, err := e.execute(command{Op: "records_annotate", Practice: p.reads.instance, Read: raw}, nil); err != nil || p.rows[first.ID].Comment != note {
		t.Fatal("temporary annotation failed", err)
	}
	bad := []byte(`{"Files":[{"Format":"har","Data":"e30="}]}`)
	if _, err := e.openPractice(bad); err == nil || e.practice.Load() != p {
		t.Fatal("an invalid asset replaced the active session")
	}
	closeVisit := command{Op: "practiceClose", Practice: p.reads.instance}
	if _, err := e.execute(closeVisit, nil); err != nil || e.practice.Load() != nil {
		t.Fatal("visit was not released", err)
	}
	next := open()
	if _, err := e.execute(closeVisit, nil); err != errReadMissing || e.practice.Load() != next {
		t.Fatal("a stale close affected a new visit", err)
	}
	if next.rows[next.order[0]].Comment != first.Comment || next.rows[next.order[0]].Session == first.Session {
		t.Fatal("a new visit retained old annotations or IDs")
	}
}

func TestPracticeRespectsPluginChangesAndIsolatesTheirResults(t *testing.T) {
	e := newEngine()
	if _, err := e.openPractice(practiceFiles(t)); err != nil {
		t.Fatal(err)
	}
	p := e.practice.Load()
	enable := installTestPlugin(t, e, bundled(t, "business"))
	pluginCall(t, e, enable)
	live, _ := e.plugins.find(enable.ID)
	var cart Exchange
	for _, row := range p.rows {
		if row.Path == "/v2/cart/preview" && len(p.workingArchive(row.Session).Rows) == 6 {
			cart = row
			break
		}
	}
	if cart.ID == "" {
		t.Fatal("missing shopping cart")
	}
	tags, _ := json.Marshal(snapshotTagQuery{Rows: map[string]int64{cart.ID: cart.changedAt}, Version: e.plugins.currentTags()})
	read := command{Op: "snapshot_tags", Practice: p.reads.instance, Token: uid(), Read: tags}
	result, err := e.execute(read, nil)
	if err != nil || len(result.(snapshotTagResult).Rows[cart.ID].Labels) == 0 {
		t.Fatal("no practice tags", err)
	}
	run := command{Op: "plugin", Practice: p.reads.instance, Action: "run", ID: enable.ID,
		Session: cart.Session, Token: cart.ID, Plugin: pluginOptions{
			Digest: live.saved.Digest, Activation: live.activation, Kind: "inspectors", Key: "detail",
		}}
	if _, err = e.execute(run, nil); err != nil {
		t.Fatal(err)
	}
	if len(e.plugins.tags) != 0 || len(live.mem.events) != 0 || p.plugins.dir != "" {
		t.Fatal("practice shared plugin data with the live host")
	}
	disable := command{Op: "plugin", Practice: p.reads.instance, ID: enable.ID, Action: "disable", Plugin: enable.Plugin}
	if _, err = e.execute(disable, nil); err != errReadScope {
		t.Fatal("practice accepted a configuration change", err)
	}
	disable.Practice = ""
	pluginCall(t, e, disable)
	if _, err = e.execute(read, nil); err != errReadRevision {
		t.Fatal("stale plugin labels were retained", err)
	}
	if _, err = e.execute(run, nil); err != errPluginChanged {
		t.Fatal("disabled plugin still active", err)
	}
}

func TestLegacySamplesKeepPersonalEditsAndUserCopies(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	id := commitImport(t, e, root, "har", sampleHAR(t)).Session
	copyID := commitImport(t, e, root, "har", sampleHAR(t)).Session
	store, _ := openStore(root, id)
	meta, err := store.metadata()
	if err != nil {
		t.Fatal(err)
	}
	meta.Sample = "shop.har"
	if err = store.writeMeta(meta); err != nil {
		t.Fatal(err)
	}
	cold := newEngine()
	list := command{Op: "recordList", Path: root}
	items := diskCall(t, cold, list)["Items"].([]recordingStatus)
	if len(items) != 1 || items[0].ID != copyID {
		t.Fatal(items)
	}
	page, err := cold.localReader(root).listSessions(context.Background(), pageRequest{})
	if err != nil || len(page.Items) != 1 || page.Items[0].SessionID != copyID {
		t.Fatal(page, err)
	}
	if _, err = store.metadata(); err != nil {
		t.Fatal("the upgrade deleted an old archive")
	}
	row := e.workingArchive(id).Rows[0].ID
	if err = e.annotate(id, row, "blue", "my note"); err != nil {
		t.Fatal(err)
	}
	if err = e.waitChanges(id); err != nil {
		t.Fatal(err)
	}
	if len(diskCall(t, cold, list)["Items"].([]recordingStatus)) != 2 {
		t.Fatal("edited legacy session was hidden")
	}
	diskCall(t, cold, command{Op: "recordOpen", Session: id, Path: root})
	if cold.rows[row].Comment != "my note" || cold.rows[row].Highlight != "blue" {
		t.Fatal("lost user edit")
	}
}

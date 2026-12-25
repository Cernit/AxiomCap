package main

import (
	"encoding/json"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/workspace"
)

func capturePreview(expected string, p workspace.Patch) configPreview {
	return configPreview{Expected: expected, Patch: configFields{Patch: p}}
}

func setupWorkspace(t *testing.T) *remoteTest {
	t.Helper()
	d := startRemoteTest(t)
	if _, err := d.e.execute(command{Op: "workspaceLoad", Read: json.RawMessage(`{"Target":"dev.original","GuardTarget":"guard.secret","BodyKiB":64,"BudgetMiB":128}`)}, nil); err != nil {
		t.Fatal(err)
	}
	return d
}

func TestConfigBoundaries(t *testing.T) {
	d := setupWorkspace(t)
	web, ai := d.pair("web"), d.pair("mcp")
	d.host(command{Op: "remoteApprove", ID: web.id, IDs: []string{uid()}, Action: "capture_status", QueryFields: queryFields, DetailFields: detailFields})
	if _, err := d.e.remoteCommand(command{Op: "remoteApprove", ID: ai.id, ConfigAccess: "admin"}); err != errReadInvalid {
		t.Fatal(err)
	}
	d.host(command{Op: "remoteApprove", ID: ai.id, ConfigAccess: "read"})
	var caps remoteCapabilities
	d.post(web, "capabilities", "{}", 200, &caps)
	if slices.Contains(caps.Operations, "config_get") {
		t.Fatal(caps)
	}
	for _, op := range []string{"config_get", "config_preview", "config_apply"} {
		d.post(web, op, "{}", 403, nil)
	}
	d.post(ai, "capabilities", "{}", 200, &caps)
	if !slices.Contains(caps.Operations, "config_get") || slices.Contains(caps.Operations, "config_preview") {
		t.Fatal(caps)
	}
	d.post(ai, "config_apply", "{}", 403, nil)
	d.post(ai, "config_preview", "{}", 403, nil)
	d.post(ai, "capture_status", "{}", 403, nil)
	for _, op := range []string{"workspacePrepare", "workspaceLoad", "workspaceFinish", "workspaceDecide"} {
		d.post(ai, op, "{}", 404, nil)
	}
	raw := d.post(ai, "config_get", "{}", 200, nil)
	if !strings.Contains(raw, "dev.original") || strings.Contains(raw, "guard.secret") || strings.Contains(raw, "effectiveRevision") {
		t.Fatal(raw)
	}
	d.post(ai, "config_get", `{"domain":"guard"}`, 400, nil)
}

func TestConfigApprovalAndEffectiveVersion(t *testing.T) {
	d := setupWorkspace(t)
	web, ai := d.pair("web"), d.pair("mcp")
	for _, p := range []testPeer{web, ai} {
		d.host(command{Op: "remoteApprove", ID: p.id, ConfigAccess: "edit", Action: "capture_status"})
	}
	e := d.e
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Target: "dev.original", Recording: &recordingOptions{Dir: d.root, BudgetMiB: 128, BodyKiB: 64}})
	defer stopDisk(t, e)
	base := e.workspace.revision
	var got configView
	d.post(web, "config_get", "{}", 200, &got)
	if got.Effective != base || got.Saved != base {
		t.Fatal(got)
	}
	for _, patch := range []string{`{}`, `{"guardTarget":""}`, `{"backend":"vpn"}`, `{"target":{"mode":"all"}}`,
		`{"target":{"mode":"exclude","packages":[]}}`, `{"groups":null}`, `{"recording":{"bodyKiB":0,"budgetMiB":32}}`,
		`{"target":{"mode":"include","packages":["dev.axiomcap"]}}`} {
		d.post(web, "config_preview", `{"expectedRevision":"`+base+`","patch":`+patch+`}`, 400, nil)
	}
	q := capturePreview(base, workspace.Patch{Target: &workspace.Selection{Mode: "exclude", Packages: []string{"dev.z", "dev.a"}},
		Groups:    &[]workspace.Group{{Name: "先", Packages: []string{"dev.z"}}, {Name: "后", Packages: []string{"dev.a"}}},
		Recording: &workspace.Limits{BudgetMiB: 256, BodyKiB: 1024}})
	d.post(web, "config_preview", q, 200, &got)
	first := got.Change.configApply
	d.post(web, "config_preview", q, 200, &got)
	if got.Change.Patch.Target.Packages[0] != "dev.a" || got.Change.State != "preview" {
		t.Fatal(got.Change)
	}
	key := got.Change.configApply
	d.post(web, "config_apply", first, 409, nil)
	d.post(ai, "config_apply", key, 409, nil)
	d.post(ai, "config_preview", q, 200, &got)
	other := got.Change.configApply
	d.post(ai, "config_apply", other, 200, nil)
	d.post(web, "config_apply", key, 200, &got)
	d.post(web, "config_apply", key, 200, nil)
	d.post(web, "config_preview", q, 429, nil)
	if got.Change.State != "pending" || got.Config.Target.Mode != "include" {
		t.Fatal(got)
	}
	if _, err := e.workspaceCommand(command{Op: "workspaceDecide", ID: web.id, Token: first.ID, Confirmed: true}); err != errConfirmation {
		t.Fatal(err)
	}
	decide := command{Op: "workspaceDecide", ID: web.id, Token: key.ID, Confirmed: true}
	raw, err := e.workspaceCommand(decide)
	if err != nil {
		t.Fatal(err)
	}
	plan := raw.(*workspaceWrite)
	if _, err = e.workspaceCommand(command{Op: "workspaceDecide", ID: ai.id, Token: other.ID, Confirmed: true}); err != errReadBusy {
		t.Fatal(err)
	}
	if _, err = e.workspaceCommand(command{Op: "workspaceFinish", ID: uid(), Confirmed: true}); err != errReadMissing {
		t.Fatal(err)
	}
	d.post(web, "config_get", "{}", 200, &got)
	if got.Saved != base || got.Change.State != "saving" {
		t.Fatal(got)
	}
	if _, err = e.workspaceCommand(command{Op: "workspaceFinish", ID: plan.Revision, Confirmed: true}); err != nil {
		t.Fatal(err)
	}
	d.post(web, "config_apply", key, 200, &got)
	if got.Change.State != "saved" || got.Change.Saved != got.Saved || got.Saved == base || got.Effective != base ||
		!reflect.DeepEqual(*got.Config.Groups, *q.Patch.Groups) || e.cfg.Target != "dev.original" {
		t.Fatal(got)
	}
	d.post(ai, "config_apply", other, 409, nil)
	d.post(ai, "config_preview", q, 409, nil)
	if _, err = e.workspaceCommand(command{Op: "workspaceDecide", ID: ai.id, Token: other.ID, Confirmed: true}); err != errReadRevision {
		t.Fatal(err)
	}
}

func TestConfigRejectionFailureConflictAndRevocation(t *testing.T) {
	d := setupWorkspace(t)
	p := d.pair("web")
	d.host(command{Op: "remoteApprove", ID: p.id, ConfigAccess: "edit"})
	e := d.e
	base := e.workspace.revision
	q := capturePreview(base, workspace.Patch{Recording: &workspace.Limits{BudgetMiB: 32, BodyKiB: 256}})
	var got configView
	request := func() command {
		d.post(p, "config_preview", q, 200, &got)
		d.post(p, "config_apply", got.Change.configApply, 200, &got)
		return command{Op: "workspaceDecide", ID: p.id, Token: got.Change.ID, Confirmed: true}
	}
	reject := request()
	reject.Confirmed = false
	if _, err := e.workspaceCommand(reject); err != nil {
		t.Fatal(err)
	}
	d.post(p, "config_get", "{}", 200, &got)
	if got.Change.State != "rejected" {
		t.Fatal(got)
	}
	save := request()
	plan, err := e.workspaceCommand(save)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = e.workspaceCommand(command{Op: "workspaceFinish", ID: plan.(*workspaceWrite).Revision}); err != nil {
		t.Fatal(err)
	}
	d.post(p, "config_get", "{}", 200, &got)
	if got.Change.State != "failed" || got.Saved != base || got.Config.Recording.BodyKiB != 64 {
		t.Fatal(got)
	}
	expired := request()
	e.remote.mu.Lock()
	e.mu.Lock()
	e.remote.current.peers["web"].change.Expires = time.Now().Add(-time.Minute).UnixMilli()
	e.mu.Unlock()
	e.remote.mu.Unlock()
	if _, err = e.workspaceCommand(expired); err != errConfirmation {
		t.Fatal(err)
	}
	stale := request()
	raw, _ := json.Marshal(q)
	plan, err = e.workspaceCommand(command{Op: "workspacePrepare", Read: raw})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = e.workspaceCommand(command{Op: "workspaceFinish", ID: plan.(*workspaceWrite).Revision, Confirmed: true}); err != nil {
		t.Fatal(err)
	}
	if _, err = e.workspaceCommand(stale); err != errReadRevision {
		t.Fatal(err)
	}
	q.Expected = plan.(*workspaceWrite).Revision
	q.Patch.Recording.BudgetMiB = 512
	revoked := request()
	d.host(command{Op: "remoteRevoke", ID: p.id})
	if _, err = e.workspaceCommand(revoked); err != errUnauthorized {
		t.Fatal(err)
	}
	d.post(p, "config_get", "{}", 401, nil)
}

func TestConfigStartAndSaveCannotOverlap(t *testing.T) {
	e := setupWorkspace(t).e
	start := command{Op: "controlSubmit", Action: "capture_start"}
	q := capturePreview(e.workspace.revision, workspace.Patch{Recording: &workspace.Limits{BudgetMiB: 32, BodyKiB: 64}})
	raw, _ := json.Marshal(q)
	save := command{Op: "workspacePrepare", Read: raw}
	job, err := e.controlCommand(start)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := e.workspaceCommand(save); err != errReadBusy {
		t.Fatal(err)
	}
	if _, err := e.controlCommand(command{Op: "controlFinish", ID: job.(controlPlan).ID, Action: "needs_device_action"}); err != nil {
		t.Fatal(err)
	}
	plan, err := e.workspaceCommand(save)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := e.controlCommand(start); err != errReadBusy {
		t.Fatal(err)
	}
	if _, err := e.workspaceCommand(command{Op: "workspaceFinish", ID: plan.(*workspaceWrite).Revision, Confirmed: true}); err != nil {
		t.Fatal(err)
	}
}

func TestConfigLargeStoreStaysEditableLocally(t *testing.T) {
	d := setupWorkspace(t)
	p := d.pair("web")
	d.host(command{Op: "remoteApprove", ID: p.id, ConfigAccess: "edit"})
	save := func(groups []workspace.Group) {
		t.Helper()
		raw, _ := json.Marshal(capturePreview(d.e.workspace.revision, workspace.Patch{Groups: &groups}))
		plan, err := d.e.workspaceCommand(command{Op: "workspacePrepare", Read: raw})
		if err != nil {
			t.Fatal(err)
		}
		if _, err := d.e.workspaceCommand(command{Op: "workspaceFinish", ID: plan.(*workspaceWrite).Revision, Confirmed: true}); err != nil {
			t.Fatal(err)
		}
	}
	groups := make([]workspace.Group, 1000)
	for i := range groups {
		groups[i] = workspace.Group{Name: strconv.Itoa(i), Packages: []string{"dev." + strings.Repeat("a", 100)}}
	}
	save(groups)
	if raw := d.post(p, "config_get", "{}", 400, nil); !strings.Contains(raw, "unsupported_scope") {
		t.Fatal(raw)
	}
	save(groups[:1])
	var got configView
	d.post(p, "config_get", "{}", 200, &got)
	if !reflect.DeepEqual(*got.Config.Groups, groups[:1]) {
		t.Fatal(got)
	}
}

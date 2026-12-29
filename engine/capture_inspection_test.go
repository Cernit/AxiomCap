package main

import (
	"context"
	"encoding/json"
	"net/http"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func TestRemoteCaptureInspectionUsesSavedTarget(t *testing.T) {
	d := setupWorkspace(t)
	e := d.e
	defer e.switchMode(Config{Mode: "off"})
	pc := d.pair("mcp")
	d.host(command{Op: "remoteStandby", ID: d.host(command{Op: "remoteStatus"}).Window, Device: captureDevice{BackgroundStart: true}})
	var caps remoteCapabilities
	d.post(pc, "capabilities", "{}", 200, &caps)
	if caps.StartRequiresWorkspace || caps.Standby || !slices.Contains(caps.Operations, "capture_preflight") || !slices.Contains(caps.Operations, "capture_apps") {
		t.Fatal(caps)
	}
	var wakes atomic.Int32
	ready := captureDevice{AppsReady: true, RemoteReady: true, Backend: "vpn", VPNReady: true}
	e.control.wake = func() {
		wakes.Add(1)
		// This callback can synchronously enter Go again, just like JNI.
		got, err := e.controlCommand(command{Op: "controlTake"})
		if err != nil {
			t.Error(err)
			return
		}
		switch plan := got.(type) {
		case inspectionPlan:
			report := command{Op: "controlReport", ID: plan.ID, Device: ready}
			if plan.Action == "capture_apps" {
				if plan.Query != "Lab" {
					t.Error(plan)
				}
				report.Read = json.RawMessage(`{"items":[{"packageName":"dev.netlab","label":"NetLab"}],"truncated":false,"matchedBy":"packageName"}`)
				if plan.ByLabel {
					report.Read = json.RawMessage(`{"items":[{"packageName":"dev.netlab","label":"NetLab"}],"truncated":false,"matchedBy":"label"}`)
				}
			}
			if _, err := e.controlCommand(report); err != nil {
				t.Error(err)
			}
			if _, err := e.controlCommand(report); err != errReadMissing {
				t.Error("accepted stale result", err)
			}
		case controlPlan:
			if !plan.Remote || plan.Mode != "debug" {
				t.Error(plan)
			}
			for _, step := range []string{"controlCheck", "controlBegin"} {
				if r, err := e.controlCommand(command{Op: step, ID: plan.ID, Device: ready}); err != nil || r.(controlResult).State != "pending" {
					t.Error(step, r, err)
					return
				}
			}
			e.switchMode(Config{Mode: "debug", Backend: "vpn", Target: e.workspace.saved.Target.Packages[0]})
			if _, err := e.controlCommand(command{Op: "controlFinish", ID: plan.ID}); err != nil {
				t.Error(err)
			}
		default:
			t.Error("empty wakeup")
		}
	}

	for _, op := range []string{"capture_apps", "capture_preflight", "capture_start"} {
		d.post(d.guest, op, "{}", 401, nil)
		d.post(pc, op, `{"Confirmed":true}`, 400, nil)
	}
	for _, query := range []string{"", " ", " x", "bad\nname", strings.Repeat("a", 81)} {
		d.post(pc, "capture_apps", map[string]string{"query": query}, 400, nil)
	}
	d.post(pc, "capture_apps", `{"query":"Lab","byLabel":null}`, 400, nil)
	// A stale desktop must fail closed, including with a valid package.
	for _, field := range []string{"packageName", "basicVpn", "backend", "target", "apps", "rootGranted", "https"} {
		for _, value := range []any{nil, "dev.netlab", "vpn", true, false} {
			body := map[string]any{field: value}
			d.post(pc, "capture_preflight", body, 400, nil)
			body["operationId"] = uid()
			d.post(pc, "capture_start", body, 400, nil)
		}
	}
	d.post(pc, "capture_preflight", controlRequest{ID: uid()}, 400, nil)
	d.post(pc, "capture_start", `{"packageName":"dev.netlab"}`, 400, nil)
	d.post(pc, "capture_mark", map[string]string{"operationId": uid(), "sessionId": uid(), "packageName": ""}, 400, nil)
	d.post(pc, "capture_status", "{}", 200, nil)
	if wakes.Load() != 0 {
		t.Fatal("an invalid input or status read reached the host")
	}

	var apps captureMatches
	d.post(pc, "capture_apps", `{"query":"Lab"}`, 200, &apps)
	if len(apps.Items) != 1 || apps.Items[0].PackageName != "dev.netlab" || apps.Truncated || apps.MatchedBy != "packageName" {
		t.Fatal(apps)
	}
	d.post(pc, "capture_apps", `{"query":"Lab","byLabel":true}`, 200, &apps)
	if apps.MatchedBy != "label" {
		t.Fatal(apps)
	}
	var profile capturePreflight
	d.post(pc, "capture_preflight", "{}", 200, &profile)
	if !profile.Ready || profile.Backend != "vpn" || profile.PackageName != "dev.original" || profile.Status.WorkspaceVisible {
		t.Fatal(profile)
	}
	start := controlRequest{ID: uid()}
	// Plain v1 clients retain the original asynchronous response.
	var first, result controlResult
	d.post(pc, "capture_start", start, 200, &first)
	d.post(pc, "capture_start", start, 200, &result)
	if first.State != "pending" || result.State != "succeeded" || result.Status.captureScope != profile.captureScope ||
		result.Status.Backend != profile.Backend || result.Status.SessionID == "" {
		t.Fatal(first, result)
	}
	var saved configView
	d.post(pc, "config_get", "{}", 200, &saved)
	if saved.Config.Target.Packages[0] != "dev.original" {
		t.Fatal("overwrote saved scope", saved)
	}
	d.post(pc, "capture_preflight", "{}", 200, &profile)
	if profile.Ready || profile.Blocker != "capture_running" || profile.Status.SessionID != result.Status.SessionID || wakes.Load() != 4 {
		t.Fatal(profile, wakes.Load())
	}
}

func TestSavedRootCaptureUsesBackendResult(t *testing.T) {
	for _, remote := range []bool{false, true} {
		for _, result := range []string{"", "root_required", "root_unavailable", "switch_failed"} {
			d := setupWorkspace(t)
			e := d.e
			e.control.backgroundStart = true
			saveDomain(t, e, "backend", `{"backend":"tproxy"}`, true)
			revision, scope := e.workspace.slot("backend").revision, e.workspace.revision
			device := captureDevice{AppsReady: true, Backend: "tproxy", RemoteReady: true}
			pre := e.preflightLocked(device)
			if !pre.Ready || !pre.RootCheckOnStart || pre.Backend != "tproxy" || pre.PackageName != "dev.original" {
				t.Fatal(pre)
			}
			var plan controlPlan
			if remote {
				pc := d.pair("mcp")
				d.post(pc, "capture_start", controlRequest{ID: uid()}, 200, nil)
				plan = takeControl(t, e)
			} else {
				plan = controlCall[controlPlan](t, e, command{Op: "controlSubmit", Action: "capture_start"})
			}
			if r := controlCall[controlResult](t, e, command{Op: "controlCheck", ID: plan.ID, Device: device}); r.State != "pending" {
				t.Fatal(r)
			}
			if _, err := e.controlCommand(command{Op: "controlFinish", ID: plan.ID, Action: "root_required"}); err != errReadInvalid {
				t.Fatal("accepted denial without starting the backend", err)
			}
			if r := beginControl(t, e, plan, device); r.State != "pending" {
				t.Fatal(r)
			}
			if result == "" {
				e.switchMode(Config{Mode: "debug", Backend: "tproxy", Target: "dev.original"})
			}
			r := finishControl(t, e, plan, result)
			if r.Status.Switching || r.Status.Running != (result == "") || revision != e.workspace.slot("backend").revision || scope != e.workspace.revision {
				t.Fatal(remote, result, r)
			}
			switch result {
			case "":
				if r.State != "succeeded" || r.Status.Backend != "tproxy" || r.Status.captureScope != pre.captureScope {
					t.Fatal(r)
				}
			case "switch_failed":
				if r.State != "failed" || r.Error != result || r.Blocker != "" {
					t.Fatal(r)
				}
			default:
				if r.State != "failed" || r.Error != "needs_device_action" || r.Blocker != result {
					t.Fatal(r)
				}
			}
			e.switchMode(Config{Mode: "off"})
		}
	}
}

func TestStartCannotSwapBackendOrReportRootErrorsForVPN(t *testing.T) {
	d := setupWorkspace(t)
	e := d.e
	e.control.backgroundStart = true
	pc := d.pair("mcp")
	vpn := captureDevice{Backend: "vpn", AppsReady: true, VPNReady: true, RemoteReady: true}
	root := captureDevice{Backend: "tproxy", AppsReady: true, RemoteReady: true}
	if r := e.preflightLocked(root); r.Ready || r.Backend != "vpn" || r.Blocker != "device_busy" || r.RootCheckOnStart {
		t.Fatal("accepted device facts for a different saved backend", r)
	}
	checked := func() controlPlan {
		t.Helper()
		d.post(pc, "capture_start", controlRequest{ID: uid()}, 200, nil)
		plan := takeControl(t, e)
		if r := controlCall[controlResult](t, e, command{Op: "controlCheck", ID: plan.ID, Device: vpn}); r.State != "pending" {
			t.Fatal(r)
		}
		return plan
	}
	if r := beginControl(t, e, checked(), root); r.Blocker != "device_busy" || r.Status.Switching || r.Status.Running {
		t.Fatal("backend changed during startup", r)
	}
	plan := checked()
	if r := beginControl(t, e, plan, vpn); r.State != "pending" {
		t.Fatal(r)
	}
	for _, reason := range []string{"root_required", "root_unavailable"} {
		if _, err := e.controlCommand(command{Op: "controlFinish", ID: plan.ID, Action: reason}); err != errReadInvalid {
			t.Fatal("VPN reported a Root failure", reason, err)
		}
	}
	finishControl(t, e, plan, "switch_failed")
	plan = checked()
	d.host(command{Op: "remoteRevoke", ID: pc.id})
	if _, err := e.controlCommand(command{Op: "controlBegin", ID: plan.ID, Device: vpn}); err != errStaleSession || e.control.active != nil {
		t.Fatal("committed a revoked start", err)
	}
}

func TestPreflightAndCommitShareBlockers(t *testing.T) {
	e := newEngine()
	e.control.backgroundStart = true
	ready := captureDevice{Backend: "vpn", VPNReady: true, RemoteReady: true, AppsReady: true}
	for reason, change := range map[string]func(*captureDevice){
		"target_unavailable":      func(d *captureDevice) { d.AppsReady = false },
		"vpn_permission_required": func(d *captureDevice) { d.VPNReady = false },
		"vpn_in_use":              func(d *captureDevice) { d.OtherVPN = true },
		"managed_observer":        func(d *captureDevice) { d.Backend = "ecapture"; d.Managed = true; d.Extended = true },
		"observer_unconfigured":   func(d *captureDevice) { d.Backend = "ecapture"; d.InvalidPort = true },
		"storage_low":             func(d *captureDevice) { d.StorageLow = true },
		"plugins_busy":            func(d *captureDevice) { d.PluginsBusy = true },
		"device_busy":             func(d *captureDevice) { d.RemoteReady = false },
	} {
		facts := ready
		change(&facts)
		if r := e.preflightLocked(facts); r.Ready || r.Blocker != reason {
			t.Fatal(reason, r)
		}
		peer := &remotePeer{ctx: t.Context()}
		job, err := e.reserveLocked(peer, "capture_start", controlRequest{ID: uid()}, false)
		if err != nil {
			t.Fatal(err)
		}
		plan := takeControl(t, e)
		if r := controlCall[controlResult](t, e, command{Op: "controlCheck", ID: plan.ID, Device: ready}); r.State != "pending" || job.executing {
			t.Fatal(r)
		}
		if r := beginControl(t, e, plan, facts); r.Blocker != reason || r.Error != "needs_device_action" || r.Status.Running || r.Status.Switching {
			t.Fatal(reason, r)
		}
	}
}

func TestInspectionCancellationAndRevocation(t *testing.T) {
	d := startRemoteTest(t)
	e := d.e
	pc := d.pair("mcp")
	p := e.remote.current.peers[pc.key]
	waiting := make(chan inspectionPlan, 1)
	e.control.wake = func() {
		v, _ := e.controlCommand(command{Op: "controlTake"})
		waiting <- v.(inspectionPlan)
	}
	for _, revoke := range []bool{false, true} {
		ctx, cancel := context.WithCancel(t.Context())
		done := make(chan error, 1)
		go func() {
			_, err := p.inspectCapture(ctx, inspectionPlan{Action: "capture_apps", Query: "NetLab"})
			done <- err
		}()
		q := <-waiting
		if _, err := p.inspectCapture(ctx, inspectionPlan{Action: "capture_preflight"}); err != errReadBusy {
			t.Fatal(err)
		}
		if e.control.active != nil || len(p.jobs) != 0 {
			t.Fatal("read reserved the service or allocated a receipt")
		}
		want := context.Canceled
		if revoke {
			d.host(command{Op: "remoteRevoke", ID: pc.id})
			want = errUnauthorized
		}
		cancel()
		if err := <-done; err != want {
			t.Fatal(err)
		}
		if _, err := e.controlCommand(command{Op: "controlReport", ID: q.ID}); err != errReadMissing {
			t.Fatal("accepted retired callback", err)
		}
	}
}

func TestCaptureInspectionDoesNotDelayControl(t *testing.T) {
	d := startRemoteTest(t)
	e := d.e
	pc := d.pair("mcp")
	p := e.remote.current.peers[pc.key]
	e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	defer e.switchMode(Config{Mode: "off"})
	woke := make(chan struct{}, 2)
	e.control.wake = func() { woke <- struct{}{} }
	done := make(chan error, 1)
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancel()
	go func() {
		_, err := p.inspectCapture(ctx, inspectionPlan{Action: "capture_apps", Query: "missing"})
		done <- err
	}()
	select {
	case <-woke:
	case <-ctx.Done():
		t.Fatal("no inspection wakeup")
	}
	// Both are queued before Android consumes the callbacks. The control
	// takes priority and can complete without waiting for PackageManager.
	if _, err := p.submitControl("capture_pause", controlRequest{ID: uid(), Session: e.session}); err != nil {
		t.Fatal(err)
	}
	plan := takeControl(t, e)
	read := controlCall[inspectionPlan](t, e, command{Op: "controlTake"})
	if r := beginControl(t, e, plan, captureDevice{}); !r.Status.Paused || r.State != "succeeded" {
		t.Fatal(r)
	}
	report := command{Op: "controlReport", ID: read.ID, Read: json.RawMessage(`{"items":[],"matchedBy":"label","truncated":false}`)}
	if _, err := e.controlCommand(report); err != nil {
		t.Fatal(err)
	}
	if err := <-done; err != nil {
		t.Fatal(err)
	}
}

func TestPreflightRejectsStaleDeviceChecks(t *testing.T) {
	d := setupWorkspace(t)
	e := d.e
	pc := d.pair("mcp")
	p := e.remote.current.peers[pc.key]
	e.control.backgroundStart = true
	for _, domain := range []string{"", "backend"} {
		e.control.wake = func() {
			read := controlCall[inspectionPlan](t, e, command{Op: "controlTake"})
			e.mu.Lock()
			e.workspace.slot(domain).revision = uid()
			e.mu.Unlock()
			ready := captureDevice{Backend: "vpn", AppsReady: true, VPNReady: true, RemoteReady: true}
			if _, err := e.controlCommand(command{Op: "controlReport", ID: read.ID, Device: ready}); err != nil {
				t.Fatal(err)
			}
		}
		if _, err := p.inspectCapture(t.Context(), inspectionPlan{Action: "capture_preflight"}); err != errReadRevision {
			t.Fatal("used stale host facts", domain, err)
		}
	}
}

func TestCaptureWaitDoesNotRepeatOrHoldLock(t *testing.T) {
	d := startRemoteTest(t)
	e := d.e
	pc := d.pair("mcp")
	p := e.remote.current.peers[pc.key]
	e.switchMode(Config{Mode: "debug", Backend: "ecapture"})
	defer e.switchMode(Config{Mode: "off"})
	mark := controlRequest{ID: uid(), Session: e.session, Label: "event"}
	first, err := p.submitControl("capture_mark", mark)
	if err != nil {
		t.Fatal(err)
	}
	if r := p.waitControl(t.Context(), first, time.Millisecond); r.State != "pending" {
		t.Fatal(r)
	}
	plan := takeControl(t, e)
	body, _ := json.Marshal(mark)
	req, err := http.NewRequest("POST", d.base+"/v1/capture_mark", strings.NewReader(string(body)))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Prefer", "wait=3")
	complete := time.AfterFunc(30*time.Millisecond, func() { _, _ = e.controlCommand(command{Op: "controlBegin", ID: plan.ID}) })
	defer complete.Stop()
	resp, err := pc.http.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var result controlResult
	if err := json.NewDecoder(resp.Body).Decode(&result); err != nil || result.State != "succeeded" || result.Moment == nil || result.ID != mark.ID {
		t.Fatal(result, err)
	}
	if again := p.waitControl(t.Context(), first, time.Second); again.Moment == nil || *again.Moment != *result.Moment {
		t.Fatal(again)
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if len(e.moments[mark.Session]) != 1 {
		t.Fatal("duplicate mark")
	}
}

func TestCaptureAppsUsesSavedSelectionAndPreservesUnknownInstall(t *testing.T) {
	d := setupWorkspace(t)
	e := d.e
	pc := d.pair("mcp")
	e.mu.Lock()
	e.workspace.saved.Target.Mode = "exclude"
	e.mu.Unlock()
	e.control.wake = func() {
		read := controlCall[inspectionPlan](t, e, command{Op: "controlTake"})
		if len(read.Configured) != 1 || read.Configured[0] != "dev.original" {
			t.Error(read)
		}
		data := json.RawMessage(`{"items":[{"packageName":"dev.original","label":"dev.original"},{"packageName":"dev.other","label":"Other","launchable":true,"installed":true}],"truncated":false,"matchedBy":"packageName"}`)
		if _, err := e.controlCommand(command{Op: "controlReport", ID: read.ID, Read: data}); err != nil {
			t.Error(err)
		}
	}
	var matches captureMatches
	d.post(pc, "capture_apps", `{"query":"dev"}`, 200, &matches)
	if len(matches.Items) != 2 || matches.TargetMode != "exclude" || !matches.Items[0].Configured || matches.Items[0].Installed != nil ||
		matches.Items[1].Configured || matches.Items[1].Installed == nil || !*matches.Items[1].Installed || !matches.Items[1].Launchable {
		t.Fatal(matches)
	}
	e.control.wake = func() {
		read := controlCall[inspectionPlan](t, e, command{Op: "controlTake"})
		e.mu.Lock()
		e.workspace.revision = uid()
		e.mu.Unlock()
		if _, err := e.controlCommand(command{Op: "controlReport", ID: read.ID}); err != nil {
			t.Error(err)
		}
	}
	d.post(pc, "capture_apps", `{"query":"dev"}`, 409, nil)
}

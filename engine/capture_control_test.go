package main

import (
	"slices"
	"strings"
	"testing"
)

// A fake service drives the same private JNI stages as Android, without
// establishing a tunnel, opening system prompts or using a second engine.
func controlCall[T any](t *testing.T, e *Engine, cmd command) T {
	t.Helper()
	v, err := e.execute(cmd, nil)
	if err != nil {
		t.Fatal(cmd.Op, err)
	}
	return v.(T)
}

func takeControl(t *testing.T, e *Engine) controlPlan {
	t.Helper()
	return controlCall[controlPlan](t, e, command{Op: "controlTake"})
}

func beginControl(t *testing.T, e *Engine, plan controlPlan, d captureDevice) controlResult {
	t.Helper()
	return controlCall[controlResult](t, e, command{Op: "controlBegin", ID: plan.ID, Device: d})
}

func finishControl(t *testing.T, e *Engine, plan controlPlan, failure string) controlResult {
	t.Helper()
	return controlCall[controlResult](t, e, command{Op: "controlFinish", ID: plan.ID, Action: failure})
}

func TestControlScopeIdempotencyAndRevocation(t *testing.T) {
	d := startRemoteTest(t)
	e := d.e
	e.switchMode(Config{Mode: "debug", Backend: "ecapture"})
	defer e.switchMode(Config{Mode: "off"})
	session := e.session
	web, ai := d.pair("web"), d.pair("mcp")
	approve := command{Op: "remoteApprove", ID: web.id, IDs: []string{session}, Action: "capture_status"}
	for _, controls := range [][]string{{"capture_start"}, {"capture_mark", "capture_mark"}, {"rules"}, {"guard_stop"}} {
		approve.Controls = controls
		if _, err := e.remoteCommand(approve); err != errReadInvalid {
			t.Fatal("unsafe grant", controls, err)
		}
	}
	approve.Controls = []string{"capture_mark", "capture_pause", "capture_resume", "capture_stop"}
	d.host(approve)
	approve.ID = ai.id
	approve.Controls = []string{"capture_pause"}
	d.host(approve)
	var caps remoteCapabilities
	d.post(web, "capabilities", "{}", 200, &caps)
	if caps.Standby || !caps.StartRequiresWorkspace || !slices.Contains(caps.Operations, "operations_get") || slices.Contains(caps.Operations, "capture_start") {
		t.Fatal(caps)
	}
	mark := controlRequest{ID: uid(), Session: session, Label: "step"}
	lookup := map[string]string{"operationId": mark.ID}
	d.post(ai, "capture_mark", mark, 403, nil)
	d.post(web, "capture_start", lookup, 403, nil)
	d.post(web, "capture_stop", controlRequest{ID: uid(), Session: uid()}, 404, nil)
	for _, body := range []any{
		controlRequest{ID: "tiny", Session: session}, controlRequest{ID: uid(), Session: session, Label: strings.Repeat("a", 61)},
		map[string]any{"operationId": uid(), "sessionId": session, "Confirmed": true},
		map[string]any{"operationId": uid(), "sessionId": session, "Config": map[string]string{"Target": "any"}},
	} {
		d.post(web, "capture_mark", body, 400, nil)
	}
	var queued controlResult
	d.post(web, "capture_mark", mark, 200, &queued)
	if queued.State != "pending" || !queued.Status.Switching || queued.Status.ControlsTraffic {
		t.Fatal(queued)
	}
	d.post(ai, "operations_get", lookup, 404, nil)
	d.post(web, "capture_mark", mark, 200, nil)
	conflict := mark
	conflict.Label = "changed"
	d.post(web, "capture_mark", conflict, 409, nil)
	pause := controlRequest{ID: uid(), Session: session}
	d.post(ai, "capture_pause", pause, 429, nil)
	if _, err := e.execute(command{Op: "controlSubmit", Action: "capture_stop", Session: session}, nil); err != errReadBusy {
		t.Fatal(err)
	}
	plan := takeControl(t, e)
	if v, _ := e.controlCommand(command{Op: "controlTake"}); v != nil {
		t.Fatal("claimed twice")
	}
	result := beginControl(t, e, plan, captureDevice{})
	if result.State != "succeeded" || result.Moment == nil {
		t.Fatal(result)
	}
	// Client lost the first response. The same ID is safe across sockets,
	// and never aliases a different request or another peer.
	for _, name := range []string{"operations_get", "capture_mark"} {
		var again controlResult
		body := any(mark)
		if name == "operations_get" {
			body = lookup
		}
		d.post(web, name, body, 200, &again)
		if *again.Moment != *result.Moment || len(e.moments[session]) != 1 {
			t.Fatal(again)
		}
	}
	d.post(ai, "capture_pause", pause, 200, nil)
	plan = takeControl(t, e)
	d.host(command{Op: "remoteRevoke", ID: ai.id})
	if _, err := e.controlCommand(command{Op: "controlBegin", ID: plan.ID}); err != errStaleSession || e.cfg.capturePaused {
		t.Fatal("executed revoked plan")
	}
	d.post(ai, "operations_get", lookup, 401, nil)
	d.post(web, "capture_pause", pause, 200, nil)
	if r := beginControl(t, e, takeControl(t, e), captureDevice{}); !r.Status.Paused {
		t.Fatal(r)
	}
	d.post(web, "capture_resume", controlRequest{ID: uid(), Session: session}, 200, nil)
	d.host(command{Op: "remoteStop"})
	if e.control.active != nil || !e.cfg.capturePaused || e.current.Err() != nil {
		t.Fatal("remote shutdown changed capture")
	}
}

func TestControlChecksPendingTwice(t *testing.T) {
	d := startRemoteTest(t)
	e := d.e
	e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	defer e.switchMode(Config{Mode: "off"})
	p := d.pair("mcp")
	d.host(command{Op: "remoteApprove", ID: p.id, IDs: []string{e.session}, Action: "capture_status", Controls: []string{"capture_stop"}})
	stop := controlRequest{ID: uid(), Session: e.session}
	d.post(p, "capture_stop", stop, 200, nil)
	plan := takeControl(t, e)
	e.pending["breakpoint"] = waiting{}
	result := beginControl(t, e, plan, captureDevice{})
	if result.Error != "needs_device_action" || len(e.pending) != 1 || !result.Status.Running {
		t.Fatal(result)
	}
	stop.ID = uid()
	d.post(p, "capture_stop", stop, 403, nil)
	if got := controlCall[map[string]string](t, e, command{Op: "controlPreview", Action: "capture_stop", Session: e.session}); got["Prompt"] != "pending" {
		t.Fatal(got)
	}
	delete(e.pending, "breakpoint")
	e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	if !strings.Contains(d.post(p, "capture_stop", stop, 409, nil), "stale_session") {
		t.Fatal("wrong stale result")
	}
}

func TestControlRequiresApprovedProfileAndCommit(t *testing.T) {
	d := startRemoteTest(t)
	e := d.e
	defer e.switchMode(Config{Mode: "off"})
	p := d.pair("web")
	d.host(command{Op: "remoteApprove", ID: p.id, Action: "capture_status", Controls: captureActions, Profile: "saved"})
	d.post(p, "capture_start", controlRequest{ID: uid()}, 403, nil)
	e.controlCommand(command{Op: "controlHost", Device: captureDevice{Visible: true}})
	for _, device := range []captureDevice{
		{AppsReady: true, Backend: "vpn", Profile: "saved"},
		{AppsReady: true, Backend: "vpn", Profile: "saved", VPNReady: true, OtherVPN: true},
		{AppsReady: true, Backend: "ecapture", Profile: "changed"},
		{AppsReady: true, Backend: "tproxy", Profile: "saved"},
		{AppsReady: true, Backend: "ecapture", Profile: "saved", Managed: true},
	} {
		d.post(p, "capture_start", controlRequest{ID: uid()}, 200, nil)
		r := beginControl(t, e, takeControl(t, e), device)
		if r.Error != "needs_device_action" || r.Status.Mode != "off" || r.Status.Switching {
			t.Fatal(r)
		}
	}
	d.post(p, "capture_start", controlRequest{ID: uid()}, 200, nil)
	plan := takeControl(t, e)
	device := captureDevice{AppsReady: true, Backend: "ecapture", Profile: "saved"}
	if r := beginControl(t, e, plan, device); r.State != "pending" {
		t.Fatal(r)
	}
	e.switchMode(Config{Mode: "debug", Backend: "ecapture"})
	var status captureStatus
	d.post(p, "capture_status", "{}", 200, &status)
	if !status.Switching || status.Mode != "off" || status.SessionID != "" {
		t.Fatal("early publication", status)
	}
	r := finishControl(t, e, plan, "")
	if r.Status.SessionID != e.session || r.Status.Switching || !r.Status.Running {
		t.Fatal(r)
	}
	var listed sessionPage
	d.post(p, "sessions_list", "{}", 200, &listed)
	if listed.Total != 0 {
		t.Fatal("start granted data")
	}
	d.post(p, "capture_stop", controlRequest{ID: uid(), Session: e.session}, 200, nil)
	plan = takeControl(t, e)
	beginControl(t, e, plan, captureDevice{})
	e.switchMode(Config{Mode: "off"})
	r = finishControl(t, e, plan, "")
	if r.State != "succeeded" || r.Status.Running {
		t.Fatal(r)
	}
}

func TestControlGuardPlansAndFailureResults(t *testing.T) {
	e := newEngine()
	defer e.switchMode(Config{Mode: "off"})
	guard := Config{Mode: "guard", Backend: "vpn"}
	device := captureDevice{AppsReady: true, Backend: "vpn", VPNReady: true}
	e.switchMode(guard)
	start := command{Op: "controlSubmit", Action: "capture_start"}
	if _, err := e.execute(start, nil); err != errNeedsDevice {
		t.Fatal("guard replaced without confirmation")
	}
	start.Confirmed = true
	for _, scenario := range []string{"fallback", "restored", "lost"} {
		plan := controlCall[controlPlan](t, e, start)
		if !plan.Fallback || plan.Mode != "debug" {
			t.Fatal(plan)
		}
		beginControl(t, e, plan, device)
		if scenario == "fallback" {
			r := finishControl(t, e, plan, "switch_failed")
			if r.Status.Mode != "guard" || r.Status.RestoreFailed || r.State != "failed" {
				t.Fatal(r)
			}
			continue
		}
		e.switchMode(Config{Mode: "debug", Backend: "vpn"})
		if r := finishControl(t, e, plan, ""); !r.Status.ResumeGuard {
			t.Fatal(r)
		}
		stop := controlCall[controlPlan](t, e, command{Op: "controlSubmit", Action: "capture_stop", Session: e.session})
		if !stop.Restore || stop.Mode != "guard" {
			t.Fatal(stop)
		}
		beginControl(t, e, stop, device)
		if scenario == "restored" {
			e.switchMode(guard)
			if r := finishControl(t, e, stop, ""); r.Status.Mode != "guard" || r.Status.ResumeGuard || r.Status.RestoreFailed {
				t.Fatal(r)
			}
		} else {
			e.switchMode(Config{Mode: "off"})
			if r := finishControl(t, e, stop, "switch_failed"); r.Status.Mode != "off" || !r.Status.RestoreFailed || r.Status.Running {
				t.Fatal(r)
			}
		}
	}
}

func TestControlConcurrentSubmissionsHaveOneOwner(t *testing.T) {
	d := startRemoteTest(t)
	e := d.e
	e.switchMode(Config{Mode: "debug", Backend: "ecapture"})
	defer e.switchMode(Config{Mode: "off"})
	peers := make([]*remotePeer, 0, 2)
	for _, role := range []string{"web", "mcp"} {
		p := d.pair(role)
		d.host(command{Op: "remoteApprove", ID: p.id, IDs: []string{e.session}, Action: "capture_status", Controls: []string{"capture_mark"}})
		d.post(p, "capture_pause", map[string]string{"operationId": uid(), "sessionId": e.session, "label": ""}, 400, nil)
		peers = append(peers, e.remote.current.peers[role])
	}
	// The wakeup may call right back into Go. It must run outside e.mu.
	woke := make(chan bool, 1)
	e.control.wake = func() {
		s, _ := e.localReader("").captureStatus()
		woke <- s.Switching
	}
	start := make(chan struct{})
	results := make(chan error, 3)
	for _, p := range peers {
		go func() {
			<-start
			_, err := p.submitControl("capture_mark", controlRequest{ID: uid(), Session: e.session})
			results <- err
		}()
	}
	go func() {
		<-start
		_, err := e.controlCommand(command{Op: "controlSubmit", Action: "capture_mark", Session: e.session})
		results <- err
	}()
	close(start)
	busy := 0
	for range 3 {
		if err := <-results; err == errReadBusy {
			busy++
		} else if err != nil {
			t.Fatal(err)
		}
	}
	if busy != 2 {
		t.Fatal("more than one operation admitted", busy)
	}
	plan := e.control.active.plan
	if plan.Remote {
		if !<-woke {
			t.Fatal("unreserved wakeup")
		}
		plan = takeControl(t, e)
	}
	if r := beginControl(t, e, plan, captureDevice{}); r.State != "succeeded" || len(e.moments[e.session]) != 1 {
		t.Fatal(r)
	}
}

func TestStandbyBoundToListenerAndRecheckedAtCommit(t *testing.T) {
	d := startRemoteTest(t)
	e := d.e
	p := d.pair("web")
	d.host(command{Op: "remoteApprove", ID: p.id, Action: "capture_status", Controls: captureActions, Profile: "saved"})
	window := d.host(command{Op: "remoteStatus"}).Window
	if window == "" {
		t.Fatal("missing local window")
	}
	set := func(standby, background bool) {
		d.host(command{Op: "remoteStandby", ID: window, Device: captureDevice{Standby: standby, BackgroundStart: background}})
		var caps remoteCapabilities
		var s captureStatus
		d.post(p, "capabilities", "{}", 200, &caps)
		d.post(p, "capture_status", "{}", 200, &s)
		if caps.Standby != standby || caps.StartRequiresWorkspace != !(standby && background) ||
			s.Standby != caps.Standby || s.StartRequiresWorkspace != caps.StartRequiresWorkspace || s.WorkspaceVisible {
			t.Fatal(caps, s)
		}
	}
	start := func(code int) { d.post(p, "capture_start", controlRequest{ID: uid()}, code, nil) }
	set(false, true)
	start(403)
	set(true, false)
	start(403)
	set(true, true)
	d.post(p, "capture_start", map[string]string{"operationId": uid(), "Standby": "true"}, 400, nil)
	start(200)
	plan := takeControl(t, e)
	set(false, false)
	device := captureDevice{AppsReady: true, Backend: "ecapture", Profile: "saved"}
	if r := beginControl(t, e, plan, device); r.Error != "needs_device_action" {
		t.Fatal("standby lost before commit", r)
	}
	set(true, true)
	start(200)
	if r := beginControl(t, e, takeControl(t, e), captureDevice{AppsReady: true, Backend: "vpn", Profile: "saved"}); r.Error != "needs_device_action" {
		t.Fatal("missing VPN grant", r)
	}
	for range 2 {
		start(200)
		plan = takeControl(t, e)
		if r := beginControl(t, e, plan, device); r.State != "pending" {
			t.Fatal(r)
		}
		e.switchMode(Config{Mode: "debug", Backend: "ecapture"})
		r := finishControl(t, e, plan, "")
		if r.State != "succeeded" || r.Status.WorkspaceVisible || !r.Status.Standby {
			t.Fatal(r)
		}
		d.post(p, "capture_stop", controlRequest{ID: uid(), Session: r.Status.SessionID}, 200, nil)
		plan = takeControl(t, e)
		beginControl(t, e, plan, captureDevice{})
		e.switchMode(Config{Mode: "off"})
		if r := finishControl(t, e, plan, ""); r.Status.Running || !r.Status.Standby {
			t.Fatal(r)
		}
	}
	d.host(command{Op: "remoteStop", ID: window})
	next := d.host(command{Op: "remoteStart", Path: d.root})
	if next.Window == window || e.control.standby || !e.control.requiresWorkspace() {
		t.Fatal("standby leaked")
	}
	if _, err := e.remoteCommand(command{Op: "remoteStandby", ID: window, Device: captureDevice{Standby: true, BackgroundStart: true}}); err != errReadMissing {
		t.Fatal(err)
	}
	if got := d.host(command{Op: "remoteStop", ID: window}); got.Window != next.Window {
		t.Fatal("stale notification closed new window")
	}
}

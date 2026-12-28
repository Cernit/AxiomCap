package main

import (
	"maps"
	"strings"
	"testing"

	"dev.axiomcap/engine/internal/packets"
)

func TestRemotePacketStart(t *testing.T) {
	d := setupWorkspace(t)
	e := d.e
	pc := d.pair("mcp")
	d.host(command{Op: "remoteStandby", ID: d.host(command{Op: "remoteStatus"}).Window, Device: captureDevice{BackgroundStart: true}})
	var caps remoteCapabilities
	d.post(pc, "capabilities", "{}", 200, &caps)
	if !caps.PacketRecording || caps.StartRequiresWorkspace {
		t.Fatal(caps)
	}
	for _, fields := range []string{
		`"packets":null`, `"packets":"true"`, `"packets":true,"packets":false`, `"packets":false,"Packets":true`,
		`"serverFirstPort":1200`, `"packets":false,"serverFirstPort":1200`, `"packets":true,"serverFirstPort":null`,
		`"packets":true,"serverFirstPort":53`, `"packets":true,"serverFirstPort":0`, `"packets":true,"serverFirstPort":65536`,
		`"packets":true,"serverFirstPort":1.5`, `"packets":true,"packetTarget":"dev.other"`,
	} {
		d.post(pc, "capture_preflight", "{"+fields+"}", 400, nil)
		d.post(pc, "capture_start", `{"operationId":"`+uid()+`",`+fields+"}", 400, nil)
	}

	// A background launch uses the phone's pending choice unless explicitly overridden.
	ready := captureDevice{Backend: "vpn", AppsReady: true, VPNReady: true, RemoteReady: true,
		PacketTarget: "dev.original", Packets: true, ServerFirstPort: 9000}
	e.control.wake = func() {
		v, err := e.controlCommand(command{Op: "controlTake"})
		plan, ok := v.(inspectionPlan)
		if err != nil || !ok {
			t.Error(v, err)
			return
		}
		if _, err := e.controlCommand(command{Op: "controlReport", ID: plan.ID, Device: ready}); err != nil {
			t.Error(err)
		}
	}
	cases := []struct {
		input map[string]any
		on    bool
		port  int
	}{
		{map[string]any{}, true, 9000},
		{map[string]any{"packets": false}, false, 0},
		{map[string]any{"packets": true}, true, 0},
		{map[string]any{"packets": true, "serverFirstPort": 65535}, true, 65535},
		{map[string]any{}, true, 9000},
	}
	for _, tc := range cases {
		var r capturePreflight
		d.post(pc, "capture_preflight", tc.input, 200, &r)
		if !r.Ready || r.Packets != tc.on || r.ServerFirstPort != tc.port || r.Status.Packets || r.Status.WorkspaceVisible {
			t.Fatal(tc, r)
		}
	}
	e.mu.Lock()
	e.control.wake = nil
	e.mu.Unlock()
	for _, tc := range cases {
		id := uid()
		body := maps.Clone(tc.input)
		body["operationId"] = id
		d.post(pc, "capture_start", body, 200, nil)
		plan := takeControl(t, e)
		check := controlCall[controlResult](t, e, command{Op: "controlCheck", ID: plan.ID, Device: ready})
		if check.State != "pending" || check.LaunchPackets != nil {
			t.Fatal(tc, check)
		}
		start := beginControl(t, e, plan, ready)
		want := packetLaunch{Backend: ready.Backend, Target: ready.PacketTarget, ServerFirstPort: tc.port}
		if start.State != "pending" || (start.LaunchPackets != nil) != tc.on || tc.on && *start.LaunchPackets != want {
			t.Fatal(tc, start)
		}
		lookup := controlRequest{ID: id}
		if strings.Contains(d.post(pc, "operations_get", lookup, 200, nil), "launchPackets") {
			t.Fatal("private launch options leaked into receipt")
		}
		d.post(pc, "capture_start", body, 200, nil)
		if len(tc.input) == 0 {
			d.post(pc, "capture_start", `{"operationId":"`+id+`","packets":false}`, 409, nil)
		} else {
			d.post(pc, "capture_start", lookup, 409, nil)
		}
		d.post(pc, "capture_start", map[string]any{"operationId": id, "packets": true, "serverFirstPort": 1}, 409, nil)
		opts := diskTestOptions(t)
		opts.Packets, opts.ServerFirstPort = tc.on, tc.port
		e.switchMode(Config{Mode: "debug", Backend: "vpn", Target: ready.PacketTarget, Recording: opts})
		finishControl(t, e, plan, "")
		var r controlResult
		d.post(pc, "capture_start", body, 200, &r)
		if r.State != "succeeded" || r.LaunchPackets != nil || r.Status.Packets != tc.on || r.Status.ServerFirstPort != tc.port {
			t.Fatal(tc, r)
		}
		stopDisk(t, e)
		var off captureStatus
		d.post(pc, "capture_status", "{}", 200, &off)
		if off.Packets || off.ServerFirstPort != 0 {
			t.Fatal(off)
		}
	}
}

func TestPacketStatusUsesRecordingCheckpoint(t *testing.T) {
	e := newEngine()
	e.cfg = Config{Mode: "debug", Backend: "vpn", Target: "dev.original"}
	e.session = uid()
	r := &recorder{tap: new(packets.Tap)}
	e.recordings = map[string]*recorder{e.session: r}
	r.status.Store(&recordingStatus{Missed: 99, Packets: &packets.Status{
		Count: 123, Flows: 4, QueueDrops: 1, StorageDrops: 2, FlowDrops: 3, Invalid: 4, Issue: "limit",
	}})
	s := e.captureLocked()
	if !s.Packets || s.PacketCount != 123 || s.PacketFlows != 4 || s.PacketMissed != 10 || s.PacketIssue != "limit" {
		t.Fatal(s)
	}
	r.status.Store(&recordingStatus{Issue: "storage unavailable"})
	if s := e.captureLocked(); s.PacketIssue != "storage unavailable" || s.PacketCount != 0 {
		t.Fatal(s)
	}
}

func TestPacketStartBlockersAndRecheck(t *testing.T) {
	d := setupWorkspace(t)
	e := d.e
	pc := d.pair("mcp")
	e.control.backgroundStart = true
	ready := captureDevice{Backend: "vpn", AppsReady: true, VPNReady: true, RemoteReady: true, PacketTarget: "dev.original"}
	for _, tc := range []struct {
		change func(*captureDevice)
		want   string
	}{
		{func(d *captureDevice) { d.Backend = "tproxy"; d.PacketUIDUnavailable = true }, "packets_require_exclusive_uid"},
		{func(d *captureDevice) { d.Backend = "ecapture" }, "packets_require_single_app"},
		{func(d *captureDevice) { d.PacketTarget = "" }, "packets_require_single_app"},
		{func(d *captureDevice) { d.PacketTarget = "dev.changed" }, "device_busy"},
		{func(d *captureDevice) { d.PacketUIDUnavailable = true }, "packets_require_exclusive_uid"},
		{func(d *captureDevice) { d.VPNReady = false }, "vpn_permission_required"},
		{func(d *captureDevice) { d.OtherVPN = true }, "vpn_in_use"},
	} {
		device := ready
		tc.change(&device)
		if device.Backend != *e.workspace.slot("backend").saved.Backend {
			saveDomain(t, e, "backend", `{"backend":"`+device.Backend+`"}`, true)
		}
		device.Packets = true
		if p := e.preflightLocked(device); p.Ready || p.Blocker != tc.want {
			t.Fatal(tc.want, p)
		}
		device.Packets = false
		d.post(pc, "capture_start", map[string]any{"operationId": uid(), "packets": true}, 200, nil)
		r := beginControl(t, e, takeControl(t, e), device)
		if r.State != "failed" || r.Blocker != tc.want || r.LaunchPackets != nil || r.Status.Running {
			t.Fatal(tc.want, r)
		}
	}
	ready.Packets, ready.ServerFirstPort = true, 1234
	d.post(pc, "capture_start", controlRequest{ID: uid()}, 200, nil)
	plan := takeControl(t, e)
	if r := controlCall[controlResult](t, e, command{Op: "controlCheck", ID: plan.ID, Device: ready}); r.State != "pending" {
		t.Fatal(r)
	}
	ready.ServerFirstPort++
	if r := beginControl(t, e, plan, ready); r.State != "failed" || r.Blocker != "device_busy" || r.LaunchPackets != nil {
		t.Fatal("accepted changed packet options", r)
	}
}

func TestRootPacketLaunchBoundToBackend(t *testing.T) {
	d := setupWorkspace(t)
	e := d.e
	pc := d.pair("mcp")
	e.control.backgroundStart = true
	saveDomain(t, e, "backend", `{"backend":"tproxy"}`, true)
	device := captureDevice{Backend: "tproxy", AppsReady: true, RemoteReady: true, OtherVPN: true, PacketTarget: "dev.original", Packets: true}
	if p := e.preflightLocked(device); !p.Ready || !p.RootCheckOnStart || !p.Packets {
		t.Fatal(p)
	}
	for _, fail := range []bool{true, false} {
		d.post(pc, "capture_start", map[string]any{"operationId": uid(), "packets": true, "serverFirstPort": 9000}, 200, nil)
		plan := takeControl(t, e)
		check := controlCall[controlResult](t, e, command{Op: "controlCheck", ID: plan.ID, Device: device})
		if check.State != "pending" {
			t.Fatal(check)
		}
		begin := beginControl(t, e, plan, device)
		if begin.LaunchPackets == nil || *begin.LaunchPackets != (packetLaunch{Backend: "tproxy", Target: device.PacketTarget, ServerFirstPort: 9000}) {
			t.Fatal(begin)
		}
		if fail {
			r := controlCall[controlResult](t, e, command{Op: "controlFinish", ID: plan.ID, Action: "packets_require_root_tun"})
			if r.State != "failed" || r.Blocker != "packets_require_root_tun" || r.Status.Running {
				t.Fatal(r)
			}
			continue
		}
		opts := diskTestOptions(t)
		opts.Packets, opts.ServerFirstPort = true, 9000
		e.switchMode(Config{Mode: "debug", Backend: "tproxy", Target: device.PacketTarget, Recording: opts})
		finishControl(t, e, plan, "")
		if s := e.captureLocked(); !s.Packets || s.Backend != "tproxy" || s.ServerFirstPort != 9000 {
			t.Fatal(s)
		}
		stopDisk(t, e)
	}
}

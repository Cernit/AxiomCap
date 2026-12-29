package main

import (
	"context"
	"encoding/json"
	"slices"

	"dev.axiomcap/engine/internal/workspace"
	"dev.axiomcap/remote"
)

// Keep status and retained receipts constant-size even for large app lists.
// config_get remains the source of the complete saved selection.
type captureScope struct {
	TargetMode   string `json:"targetMode,omitempty"`
	PackageName  string `json:"packageName,omitempty"`
	PackageCount int    `json:"packageCount,omitempty"`
}

func scopeSummary(target string, apps *captureApps) captureScope {
	if apps != nil {
		s := captureScope{TargetMode: apps.Mode, PackageCount: len(apps.Packages)}
		if apps.Mode == "include" && len(apps.Packages) == 1 {
			s.PackageName = apps.Packages[0]
		}
		return s
	}
	if target != "" {
		return captureScope{TargetMode: "include", PackageName: target, PackageCount: 1}
	}
	return captureScope{TargetMode: "all"}
}

type capturePreflight struct {
	captureScope
	Packets          bool          `json:"packets"`
	ServerFirstPort  int           `json:"serverFirstPort,omitempty"`
	Backend          string        `json:"backend,omitempty"`
	RootCheckOnStart bool          `json:"rootCheckOnStart,omitempty"`
	Ready            bool          `json:"ready"`
	Blocker          string        `json:"blocker,omitempty"`
	Status           captureStatus `json:"status"`
}

type captureMatches struct {
	Items []struct {
		PackageName string `json:"packageName"`
		Label       string `json:"label"`
		Installed   *bool  `json:"installed"`
		Launchable  bool   `json:"launchable"`
		Configured  bool   `json:"configured"`
	} `json:"items"`
	Truncated  bool   `json:"truncated"`
	MatchedBy  string `json:"matchedBy"`
	TargetMode string `json:"targetMode"`
}

// One short-lived read slot, independent of the service reservation and
// operation history. It only exists while an authenticated caller is waiting.
type inspectionPlan struct {
	ID, Action string
	Query      string   `json:",omitempty"`
	ByLabel    bool     `json:",omitempty"`
	Configured []string `json:",omitempty"`
	packets    packetChoice
}

// Value semantics matter here. Replaying an operation ID must compare the
// actual request, including the distinction between off and unspecified.
type packetChoice struct {
	explicit, enabled bool
	port              int
}

func packetChoiceFor(opts remote.PacketOptions) packetChoice {
	var p packetChoice
	if opts.Packets != nil {
		p.explicit, p.enabled = true, *opts.Packets
	}
	if opts.ServerFirstPort != nil {
		p.port = *opts.ServerFirstPort
	}
	return p
}

func (p packetChoice) apply(d captureDevice) captureDevice {
	if p.explicit {
		d.Packets, d.ServerFirstPort = p.enabled, p.port
	}
	return d
}

// The target is supplied by Android and checked against the saved selection.
// It binds the validated choice across asynchronous service preparation.
type packetLaunch struct {
	Backend, Target string
	ServerFirstPort int
}

type captureInspection struct {
	plan   inspectionPlan
	peer   *remotePeer
	taken  bool
	done   chan struct{}
	device captureDevice
	read   json.RawMessage
}

func (e *Engine) takeInspectionLocked() any {
	q := e.control.inspection
	if q == nil || q.taken || q.peer.revoked() {
		return nil
	}
	q.taken = true
	return q.plan
}

func (e *Engine) reportInspectionLocked(cmd command) error {
	q := e.control.inspection
	if q == nil || !q.taken || q.plan.ID != cmd.ID || q.peer.revoked() {
		return errReadMissing
	}
	e.control.inspection = nil
	q.device, q.read = cmd.Device, cmd.Read
	close(q.done)
	return nil
}

func (e *Engine) startBlockerLocked(d captureDevice, remote bool) string {
	backend := e.workspace.slot("backend")
	switch {
	case remote && !e.control.visible && e.control.requiresWorkspace():
		return "background_restricted"
	case !validBackend(d.Backend) || backend != nil && backend.saved.Backend != nil && *backend.saved.Backend != d.Backend:
		return "device_busy"
	case !d.AppsReady:
		return "target_unavailable"
	case d.Packets && (!packetBackend(d.Backend) || !workspace.ValidPackage(d.PacketTarget)):
		return "packets_require_single_app"
	case d.Packets && remote && !e.packetTargetMatchesLocked(d.PacketTarget):
		return "device_busy"
	case d.Packets && d.PacketUIDUnavailable:
		return "packets_require_exclusive_uid"
	case remote && d.Managed && d.Extended:
		// A managed observer may collect beyond the requested scope.
		// This is the same confirmation the workspace presents.
		return "managed_observer"
	case d.InvalidPort:
		return "observer_unconfigured"
	case remote && d.Backend == "vpn" && d.OtherVPN:
		return "vpn_in_use"
	case d.Backend == "vpn" && !d.VPNReady:
		return "vpn_permission_required"
	case d.StorageLow:
		return "storage_low"
	case d.PluginsBusy:
		return "plugins_busy"
	case remote && !d.RemoteReady:
		return "device_busy"
	}
	return ""
}

func (e *Engine) packetTargetMatchesLocked(target string) bool {
	t := e.workspace.saved.Target
	return t != nil && t.Mode == "include" && len(t.Packages) == 1 && t.Packages[0] == target
}

func (e *Engine) preflightLocked(d captureDevice) capturePreflight {
	r := capturePreflight{Status: e.publishedLocked(), Packets: d.Packets, ServerFirstPort: d.ServerFirstPort}
	if t := e.workspace.saved.Target; t != nil {
		r.captureScope = scopeSummary("", &captureApps{t.Mode, t.Packages})
	}
	if slot := e.workspace.slot("backend"); slot != nil && slot.saved.Backend != nil {
		r.Backend = *slot.saved.Backend
	} else if validBackend(d.Backend) {
		r.Backend = d.Backend
	}
	r.RootCheckOnStart = r.Backend == "tproxy"
	switch {
	case r.Status.Switching || e.workspace.writing != nil:
		r.Blocker = "device_busy"
	case r.Status.Mode == "debug":
		r.Blocker = "capture_running"
	default:
		r.Blocker = e.startBlockerLocked(d, true)
	}
	r.Ready = r.Blocker == ""
	return r
}

func (p *remotePeer) inspectCapture(ctx context.Context, plan inspectionPlan) (any, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	e := p.reader.e
	e.mu.Lock()
	if p.revoked() {
		e.mu.Unlock()
		return nil, errUnauthorized
	}
	if plan.Action == "capture_preflight" && (e.control.active != nil || e.cfg.Mode != "off" || e.workspace.writing != nil) {
		r := e.preflightLocked(plan.packets.apply(captureDevice{}))
		e.mu.Unlock()
		return r, nil
	}
	wake := e.control.wake
	if wake == nil || e.control.inspection != nil {
		e.mu.Unlock()
		return nil, errReadBusy
	}
	// The private Android lookup and the response use the same saved selection.
	mode := "all"
	if t := e.workspace.saved.Target; plan.Action == "capture_apps" && t != nil {
		mode, plan.Configured = t.Mode, slices.Clone(t.Packages)
	}
	plan.ID = uid()
	q := &captureInspection{plan: plan, peer: p, done: make(chan struct{})}
	e.control.inspection = q
	saved, backend := e.workspace.revision, e.workspace.slot("backend")
	var revision string
	if backend != nil {
		revision = backend.revision
	}
	e.mu.Unlock()
	wake()
	select {
	case <-q.done:
	case <-p.ctx.Done():
	case <-ctx.Done():
	}
	e.mu.Lock()
	if e.control.inspection == q {
		e.control.inspection = nil
	}
	if p.revoked() {
		e.mu.Unlock()
		return nil, errUnauthorized
	}
	if err := ctx.Err(); err != nil {
		e.mu.Unlock()
		return nil, err
	}
	if saved != e.workspace.revision || plan.Action == "capture_preflight" && backend != nil && revision != backend.revision {
		e.mu.Unlock()
		return nil, errReadRevision
	}
	if plan.Action == "capture_preflight" {
		defer e.mu.Unlock()
		return e.preflightLocked(plan.packets.apply(q.device)), nil
	}
	e.mu.Unlock()
	var matches captureMatches
	if !decodeRequest(q.read, &matches, 32<<10) || matches.Items == nil || len(matches.Items) > 20 ||
		matches.MatchedBy != "label" && (matches.MatchedBy != "packageName" || plan.ByLabel) {
		return nil, errNeedsDevice
	}
	matches.TargetMode = mode
	for i, item := range matches.Items {
		matches.Items[i].Configured = slices.Contains(plan.Configured, item.PackageName)
		if len(item.PackageName) > 255 || !workspace.ValidPackage(item.PackageName) {
			return nil, errReadInvalid
		}
		if item.Label == "" || !safeLabel(item.Label, 128) {
			matches.Items[i].Label = item.PackageName
		}
	}
	return matches, nil
}

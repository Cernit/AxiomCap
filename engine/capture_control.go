package main

import (
	"errors"
	"regexp"
	"slices"
	"time"
)

var (
	errStaleSession = errors.New("stale_session")
	operationID     = regexp.MustCompile("^[A-Za-z0-9_-]{16,64}$")
	captureActions  = []string{"capture_start", "capture_pause", "capture_resume", "capture_mark", "capture_stop"}
)

// Only Android supplies these facts. No platform permissions, configuration,
// paths or confirmation flags are accepted from HTTP.
type captureDevice struct {
	Backend, Profile                                                     string
	Visible, VPNReady, OtherVPN, Managed, Extended, RootReady, AppsReady bool
	Standby, BackgroundStart                                             bool
}

type controlRequest struct {
	ID      string `json:"operationId"`
	Session string `json:"sessionId,omitempty"`
	Label   string `json:"label,omitempty"`
}

type controlResult struct {
	ID     string        `json:"operationId"`
	Action string        `json:"action"`
	State  string        `json:"state"`
	Error  string        `json:"error,omitempty"`
	Status captureStatus `json:"status"`
	Moment *moment       `json:"moment,omitempty"`
}

// Internal plan IDs are never supplied by the network. Only one plan can
// own the service, including during asynchronous resource acquisition.
type controlPlan struct {
	ID, Action, Session, Mode string
	Remote, Restore, Fallback bool
}

type captureJob struct {
	plan                        controlPlan
	request                     controlRequest
	peer                        *remotePeer
	before                      captureStatus
	result                      controlResult
	confirmed, taken, executing bool
	timer                       *time.Timer
}

// Protected by Engine.mu, including each peer's operation history.
// The callback only posts a wakeup and is always invoked outside that lock.
type captureControl struct {
	active                              *captureJob
	wake                                func()
	visible, resumeGuard, restoreFailed bool
	standby, backgroundStart            bool
}

func (c *captureControl) requiresWorkspace() bool {
	return !c.standby || !c.backgroundStart
}

func (e *Engine) captureLocked() captureStatus {
	s := captureStatus{Mode: e.cfg.Mode, Paused: e.cfg.capturePaused,
		Running:     e.current != nil && e.current.Err() == nil,
		ResumeGuard: e.control.resumeGuard, RestoreFailed: e.control.restoreFailed,
		ControlsTraffic: e.cfg.Mode != "off" && (e.cfg.Backend == "vpn" || e.cfg.Backend == "tproxy")}
	if s.Mode == "debug" {
		s.SessionID = e.session
	}
	return s
}

func (e *Engine) publishedLocked() captureStatus {
	s := e.captureLocked()
	if job := e.control.active; job != nil {
		s = job.before
		s.Switching = true
	}
	s.WorkspaceVisible = e.control.visible
	s.Standby = e.control.standby
	s.StartRequiresWorkspace = e.control.requiresWorkspace()
	return s
}

func (p *remotePeer) projectLocked(s captureStatus) captureStatus {
	if p != nil && !p.reader.visible(s.SessionID) && !p.started[s.SessionID] {
		s.SessionID = ""
	}
	return s
}

// Only a debug session may be stopped remotely. A suspended guard is
// restored by the same stop plan, never by a second client request.
func (e *Engine) planLocked(action string, session string, confirmed, remote bool) (controlPlan, error) {
	if e.control.active != nil || (action == "capture_start" || action == "guard_start") && e.workspace.writing != nil {
		return controlPlan{}, errReadBusy
	}
	plan := controlPlan{Action: action, Session: session, Remote: remote}
	switch action {
	case "capture_start":
		if e.cfg.Mode == "debug" {
			return plan, errReadBusy
		}
		if e.cfg.Mode == "guard" && (remote || !confirmed) {
			return plan, errNeedsDevice
		}
		if remote && !e.control.visible && e.control.requiresWorkspace() {
			return plan, errNeedsDevice
		}
		plan.Mode, plan.Fallback = "debug", e.cfg.Mode == "guard"
	case "guard_start":
		if remote || e.cfg.Mode != "off" {
			return plan, errReadBusy
		}
		plan.Mode = "guard"
	case "guard_stop":
		if remote || e.cfg.Mode != "guard" {
			return plan, errStaleSession
		}
		plan.Mode = "off"
	case "capture_stop", "capture_pause", "capture_resume", "capture_mark":
		if e.cfg.Mode != "debug" || session == "" || session != e.session {
			return plan, errStaleSession
		}
		if action == "capture_stop" {
			if len(e.pending) > 0 && !confirmed {
				return plan, errNeedsDevice
			}
			plan.Mode = "off"
			if e.control.resumeGuard {
				plan.Mode, plan.Restore = "guard", true
			}
		} else if e.current == nil || e.current.Err() != nil {
			return plan, errStaleSession
		}
	default:
		return plan, errReadInvalid
	}
	return plan, nil
}

// A preview can be discarded. Submission and execution both recheck the
// engine, so a system dialog never reserves a lock or an old session.
func (e *Engine) controlPreview(cmd command) string {
	d := cmd.Device
	if cmd.Action == "capture_start" && !d.AppsReady {
		return "target"
	}
	if cmd.Action == "guard_start" && d.Backend == "ecapture" {
		return "unsupported"
	}
	if cmd.Action == "guard_stop" && !cmd.Confirmed {
		return "disable"
	}
	_, err := e.planLocked(cmd.Action, cmd.Session, cmd.Confirmed, false)
	if err == errNeedsDevice {
		if cmd.Action == "capture_stop" {
			return "pending"
		}
		return "switch"
	}
	if err != nil {
		return err.Error()
	}
	if cmd.Action == "capture_start" || cmd.Action == "guard_start" {
		if d.Backend == "vpn" && d.OtherVPN && e.cfg.Mode == "off" {
			return "vpn"
		}
		if cmd.Action == "guard_start" && d.Backend == "tproxy" && !d.RootReady {
			return "rootGuard"
		}
		if d.Managed && d.Extended && cmd.Action == "capture_start" {
			return "observer"
		}
	}
	return ""
}

func (e *Engine) reserveLocked(p *remotePeer, action string, q controlRequest, confirmed bool) (*captureJob, error) {
	if !validMomentLabel(q.Label) {
		return nil, errReadInvalid
	}
	plan, err := e.planLocked(action, q.Session, confirmed, p != nil)
	if err != nil {
		return nil, err
	}
	plan.ID = uid()
	if p == nil {
		q.ID = plan.ID
	}
	job := &captureJob{plan: plan, request: q, peer: p, before: e.captureLocked(), confirmed: confirmed, taken: p == nil}
	e.control.active = job
	job.result = controlResult{ID: q.ID, Action: action, State: "pending", Status: p.projectLocked(e.publishedLocked())}
	return job, nil
}

func (p *remotePeer) submitControl(action string, q controlRequest) (controlResult, error) {
	if !slices.Contains(p.info.Controls, action) {
		return controlResult{}, errReadForbidden
	}
	if !operationID.MatchString(q.ID) || (action == "capture_start" && q.Session != "") ||
		(action != "capture_start" && !recordID.MatchString(q.Session)) ||
		(action != "capture_mark" && q.Label != "") {
		return controlResult{}, errReadInvalid
	}
	e := p.reader.e
	var wake func()
	e.mu.Lock()
	defer func() {
		e.mu.Unlock()
		if wake != nil {
			wake()
		}
	}()
	if p.revoked() {
		return controlResult{}, errUnauthorized
	}
	if p.mutations[q.ID] != nil {
		return controlResult{}, errReadRevision
	}
	if prev := p.jobs[q.ID]; prev != nil {
		if prev.request != q || prev.plan.Action != action {
			return controlResult{}, errReadRevision
		}
		return prev.result, nil
	}
	if q.Session != "" && !p.reader.visible(q.Session) && !p.started[q.Session] {
		return controlResult{}, errReadMissing
	}
	// Never evict a deduplication key during a grant. Reserve a final stop.
	if len(p.jobs) >= 256 || len(p.jobs) >= 255 && action != "capture_stop" {
		return controlResult{}, errReadBusy
	}
	job, err := e.reserveLocked(p, action, q, false)
	if err != nil {
		return controlResult{}, err
	}
	p.jobs[q.ID] = job
	job.timer = time.AfterFunc(10*time.Second, func() {
		e.mu.Lock()
		defer e.mu.Unlock()
		if e.control.active == job && !job.executing {
			e.finishControlLocked(job, "needs_device_action")
		}
	})
	wake = e.control.wake
	return job.result, nil
}

func (p *remotePeer) operation(id string) (any, error) {
	if len(p.info.Controls) == 0 && len(p.info.Mutations) == 0 {
		return controlResult{}, errReadForbidden
	}
	if !operationID.MatchString(id) {
		return controlResult{}, errReadInvalid
	}
	e := p.reader.e
	e.mu.Lock()
	defer e.mu.Unlock()
	if p.revoked() {
		return nil, errUnauthorized
	}
	p.expireMutationLocked()
	if job := p.mutations[id]; job != nil {
		return job.result, nil
	}
	if job := p.jobs[id]; job != nil {
		return job.result, nil
	}
	return controlResult{}, errReadMissing
}

func (p *remotePeer) revoked() bool {
	return p.ctx.Err() != nil || time.Now().UnixMilli() >= p.info.ExpiresMs
}

func (p *remotePeer) revokeControl() {
	p.cancel()
	e := p.reader.e
	if e == nil {
		return
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	p.expireMutationLocked()
	if job := p.proposal; job != nil && job.result.State != "executing" {
		p.finishMutationLocked(job, "failed", errUnauthorized)
	}
	if job := e.control.active; job != nil && job.peer == p && !job.executing {
		e.finishControlLocked(job, "unauthorized")
	}
}

func (e *Engine) finishControlLocked(job *captureJob, failure string) controlResult {
	if job.timer != nil {
		job.timer.Stop()
	}
	e.control.active = nil
	plan := job.plan
	if job.executing && plan.Mode != "" {
		if failure == "" && (e.cfg.Mode != plan.Mode || plan.Mode != "off" && !e.captureLocked().Running) {
			failure = "switch_failed"
		}
		if e.cfg.Mode == "debug" && plan.Mode == "debug" && failure == "" {
			e.control.resumeGuard = plan.Fallback
			if job.peer != nil {
				job.peer.started[e.session] = true
			}
		}
		if e.cfg.Mode != "debug" {
			e.control.resumeGuard = false
		}
		switch {
		case e.cfg.Mode == "guard":
			e.control.restoreFailed = !e.captureLocked().Running
		case plan.Restore, plan.Fallback && failure != "":
			e.control.restoreFailed = true
		}
	}
	job.result.State = "succeeded"
	if failure != "" {
		job.result.State, job.result.Error = "failed", failure
	}
	job.result.Status = job.peer.projectLocked(e.publishedLocked())
	return job.result
}

// Commit point. Before it, revocation or a new pending breakpoint cancels
// the job. After it, finish resource cleanup even if the client disappears.
func (e *Engine) beginControlLocked(job *captureJob, d captureDevice) controlResult {
	p, plan := job.peer, job.plan
	if p != nil && p.revoked() {
		return e.finishControlLocked(job, "unauthorized")
	}
	if e.cfg.Mode != job.before.Mode || plan.Session != "" && e.session != plan.Session ||
		plan.Mode == "" && (e.current == nil || e.current.Err() != nil) {
		return e.finishControlLocked(job, "stale_session")
	}
	if plan.Action == "capture_stop" && !job.confirmed && len(e.pending) > 0 {
		return e.finishControlLocked(job, "needs_device_action")
	}
	if plan.Mode == "debug" || plan.Mode == "guard" && !plan.Restore {
		if !d.AppsReady || d.Backend == "ecapture" && plan.Mode == "guard" ||
			d.Backend == "vpn" && !d.VPNReady || !slices.Contains([]string{"vpn", "tproxy", "ecapture"}, d.Backend) {
			return e.finishControlLocked(job, "needs_device_action")
		}
		if p != nil && plan.Mode == "debug" && (!e.control.visible && e.control.requiresWorkspace() || d.Profile != p.profile ||
			d.Managed || d.Backend == "tproxy" || d.Backend == "vpn" && d.OtherVPN) {
			return e.finishControlLocked(job, "needs_device_action")
		}
	}
	job.executing = true
	if job.timer != nil {
		job.timer.Stop()
	}
	switch plan.Action {
	case "capture_pause", "capture_resume":
		e.cfg.capturePaused = plan.Action == "capture_pause"
	case "capture_mark":
		m, err := e.markMomentLocked(plan.Session, job.request.Label)
		if err != nil {
			return e.finishControlLocked(job, "mark_limit")
		}
		job.result.Moment = &m
	default:
		return job.result
	}
	return e.finishControlLocked(job, "")
}

func (e *Engine) controlCommand(cmd command) (any, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	job := e.control.active
	switch cmd.Op {
	case "controlHost":
		e.control.visible = cmd.Device.Visible
		return nil, nil
	case "controlPreview":
		return map[string]string{"Prompt": e.controlPreview(cmd)}, nil
	case "controlSubmit":
		job, err := e.reserveLocked(nil, cmd.Action, controlRequest{Session: cmd.Session, Label: cmd.Comment}, cmd.Confirmed)
		if err != nil {
			return nil, err
		}
		return job.plan, nil
	case "controlTake":
		if job == nil || job.taken {
			return nil, nil
		}
		job.taken = true
		return job.plan, nil
	case "controlReset":
		if e.control.resumeGuard {
			e.control.restoreFailed = true
		}
		e.control.resumeGuard = false
		if job != nil {
			return e.finishControlLocked(job, "service_stopped"), nil
		}
		return nil, nil
	}
	if job == nil || job.plan.ID != cmd.ID || !job.taken {
		return nil, errStaleSession
	}
	switch cmd.Op {
	case "controlBegin":
		if job.executing {
			return nil, errReadBusy
		}
		return e.beginControlLocked(job, cmd.Device), nil
	case "controlFinish":
		switch cmd.Action {
		case "", "switch_failed", "needs_device_action", "service_stopped":
			if !job.executing && cmd.Action == "" {
				return nil, errReadInvalid
			}
			return e.finishControlLocked(job, cmd.Action), nil
		}
	}
	return nil, errReadInvalid
}

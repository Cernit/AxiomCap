package main

import (
	"encoding/json"
	"errors"
	"reflect"
	"slices"
	"time"

	"dev.axiomcap/engine/internal/workspace"
)

var errConfirmation = errors.New("confirmation_expired")

// Guard, device settings, paths and the runtime Config never cross HTTP.
// Engine.mu protects these immutable snapshots and a single outstanding
// write reservation. No lock is held across a host call or disk write.
type workspaceStore struct {
	saved               workspace.Settings
	revision, effective string
	writing             *workspaceWrite
	tooLarge            bool
}

type workspaceWrite struct {
	Revision string             `json:"revision"`
	Config   workspace.Settings `json:"config"`
	Patch    workspace.Patch    `json:"patch"`
	change   *configChange
	tooLarge bool
}

type configPreview struct {
	Expected string          `json:"expectedRevision"`
	Patch    workspace.Patch `json:"patch"`
}

type configApply struct {
	Expected string `json:"expectedRevision"`
	ID       string `json:"confirmationId"`
}

type configChange struct {
	configApply
	Expires int64           `json:"expiresMs"`
	State   string          `json:"state"`
	Patch   workspace.Patch `json:"patch"`
	Saved   string          `json:"savedRevision,omitempty"`
}

type configView struct {
	Saved     string             `json:"savedRevision"`
	Effective string             `json:"effectiveRevision,omitempty"`
	Config    workspace.Settings `json:"config"`
	Change    *configChange      `json:"change,omitempty"`
}

// Compute the effective version from what was actually handed to the
// engine, not the newest form or a failed/unfinished switch.
func (w *workspaceStore) switched(c Config) {
	w.effective = ""
	if c.Mode != "debug" || c.Recording == nil || w.revision == "" {
		return
	}
	t, limits := w.saved.Target, w.saved.Recording
	matches := c.Apps == nil && (t.Mode == "all" && c.Target == "" ||
		t.Mode == "include" && len(t.Packages) == 1 && c.Target == t.Packages[0])
	if c.Apps != nil {
		matches = c.Apps.Mode == t.Mode && slices.Equal(c.Apps.Packages, t.Packages)
	}
	if matches && limits.BudgetMiB == c.Recording.BudgetMiB && limits.BodyKiB == c.Recording.BodyKiB {
		w.effective = w.revision
	}
}

func (e *Engine) configPlanLocked(q configPreview) (*workspaceWrite, error) {
	w := &e.workspace
	if w.revision == "" {
		return nil, errNeedsDevice
	}
	if q.Expected != w.revision {
		return nil, errReadRevision
	}
	if w.writing != nil || e.control.active != nil && e.control.active.plan.Action == "capture_start" {
		return nil, errReadBusy
	}
	next, ok := w.saved.Apply(q.Patch)
	if !ok {
		return nil, errReadInvalid
	}
	if q.Patch.Target != nil {
		q.Patch.Target = &next.Target
	}
	return &workspaceWrite{Revision: uid(), Config: next, Patch: q.Patch, tooLarge: !shareable(next)}, nil
}

// Return a copy for encoding after releasing Engine.mu. Only the owner
// can inspect its draft. A stale UI cannot confirm a replacement draft.
func (p *remotePeer) changeLocked() *configChange {
	c := p.change
	if c == nil {
		return nil
	}
	if c.State == "preview" || c.State == "pending" {
		if time.Now().UnixMilli() >= c.Expires {
			c.State = "expired"
		} else if c.Expected != p.reader.e.workspace.revision {
			c.State = "conflict"
		}
	}
	copy := *c
	return &copy
}

func (p *remotePeer) configOperation(path string, raw []byte) (configView, error) {
	if p.info.ConfigAccess == "" || path != "/v1/config_get" && p.info.ConfigAccess != "edit" {
		return configView{}, errReadForbidden
	}
	var preview configPreview
	var apply configApply
	switch path {
	case "/v1/config_get":
		if !decodeRead(raw, &struct{}{}) {
			return configView{}, errReadInvalid
		}
	case "/v1/config_preview":
		if !decodeRead(raw, &preview) || !recordID.MatchString(preview.Expected) {
			return configView{}, errReadInvalid
		}
	case "/v1/config_apply":
		if !decodeRead(raw, &apply) || !recordID.MatchString(apply.Expected) || !recordID.MatchString(apply.ID) {
			return configView{}, errReadInvalid
		}
	default:
		return configView{}, errReadMissing
	}
	e := p.reader.e
	e.mu.Lock()
	defer e.mu.Unlock()
	w := &e.workspace
	if p.revoked() {
		return configView{}, errUnauthorized
	}
	if w.revision == "" {
		return configView{}, errNeedsDevice
	}
	if w.tooLarge {
		return configView{}, errReadScope
	}
	c := p.changeLocked()
	switch path {
	case "/v1/config_preview":
		if c != nil && (c.State == "pending" || c.State == "saving") {
			return configView{}, errReadBusy
		}
		plan, err := e.configPlanLocked(preview)
		if err != nil {
			return configView{}, err
		}
		if reflect.DeepEqual(plan.Config, w.saved) {
			return configView{}, errReadInvalid
		}
		if plan.tooLarge {
			return configView{}, errReadScope
		}
		p.change = &configChange{configApply: configApply{preview.Expected, uid()}, State: "preview", Patch: plan.Patch,
			Expires: min(p.info.ExpiresMs, time.Now().Add(2*time.Minute).UnixMilli())}
	case "/v1/config_apply":
		if c == nil || c.configApply != apply || c.State == "expired" {
			return configView{}, errConfirmation
		}
		if c.State == "conflict" {
			return configView{}, errReadRevision
		}
		// A duplicate only returns the existing outcome, even after a disconnect.
		if c.State == "preview" {
			p.change.State = "pending"
		}
	}
	out := configView{Saved: w.revision, Config: w.saved, Change: p.changeLocked()}
	if p.info.AllowStatus && e.control.active == nil && e.captureLocked().Running {
		out.Effective = w.effective
	}
	return out, nil
}

func shareable(s workspace.Settings) bool {
	// Keep older, larger stores usable locally without returning a partial
	// editable list. Leave room for the preview in the bounded MCP reply.
	b, err := json.Marshal(s)
	return err == nil && len(b) <= 96<<10
}

func (e *Engine) workspaceCommand(cmd command) (any, error) {
	w := &e.workspace
	switch cmd.Op {
	case "workspaceLoad", "workspaceDecode":
		var legacy workspace.Legacy
		if json.Unmarshal(cmd.Read, &legacy) != nil {
			return nil, errReadInvalid
		}
		settings, guard := legacy.Import()
		if !recordID.MatchString(legacy.Revision) {
			legacy.Revision = uid()
		}
		if cmd.Op == "workspaceLoad" {
			tooLarge := !shareable(settings)
			e.mu.Lock()
			defer e.mu.Unlock()
			if w.revision != "" {
				return nil, errReadBusy
			}
			w.saved, w.revision, w.tooLarge = settings, legacy.Revision, tooLarge
		}
		return struct {
			Config                workspace.Settings
			GuardTarget, Revision string
		}{settings, guard, legacy.Revision}, nil
	case "workspacePrepare":
		var q configPreview
		if !decodeBounded(cmd.Read, &q, maxLocalQuery) {
			return nil, errReadInvalid
		}
		e.mu.Lock()
		defer e.mu.Unlock()
		plan, err := e.configPlanLocked(q)
		if err != nil {
			return nil, err
		}
		w.writing = plan
		return plan, nil
	case "workspaceDecide":
		// Same lock order as revocation. Reserve only on an explicit phone
		// decision. The host checks package UIDs before writing the plan.
		e.remote.mu.Lock()
		defer e.remote.mu.Unlock()
		s := e.remote.current
		if s == nil || s.expired() {
			return nil, errUnauthorized
		}
		p := s.findLocked(cmd.ID)
		if p == nil || p.info.ConfigAccess != "edit" {
			return nil, errUnauthorized
		}
		e.mu.Lock()
		defer e.mu.Unlock()
		c := p.changeLocked()
		if c == nil || c.ID != cmd.Token || c.State != "pending" {
			if c != nil && c.ID == cmd.Token && c.State == "conflict" {
				return nil, errReadRevision
			}
			return nil, errConfirmation
		}
		if !cmd.Confirmed {
			p.change.State = "rejected"
			return nil, nil
		}
		plan, err := e.configPlanLocked(configPreview{c.Expected, c.Patch})
		if err != nil {
			return nil, err
		}
		p.change.State = "saving"
		plan.change = p.change
		w.writing = plan
		return plan, nil
	case "workspaceFinish":
		e.mu.Lock()
		defer e.mu.Unlock()
		plan := w.writing
		if plan == nil || plan.Revision != cmd.ID {
			return nil, errReadMissing
		}
		w.writing = nil
		if cmd.Confirmed {
			w.saved, w.revision, w.tooLarge = plan.Config, plan.Revision, plan.tooLarge
			if plan.change != nil {
				plan.change.State, plan.change.Saved = "saved", plan.Revision
			}
		} else if plan.change != nil {
			plan.change.State = "failed"
		}
		return nil, nil
	}
	return nil, errReadInvalid
}

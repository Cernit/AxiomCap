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

// Each document lives in exactly one preferences file. The empty domain is
// the original next-capture contract. New domains require separate grants.
var configDomains = []string{"backend", "https", "rules", "analysis", "extensions", "sources"}

const maxConfigInput = 256 << 10

type configSlot struct {
	saved               configFields
	revision, effective string
	tooLarge            bool
}

type workspaceStore struct {
	configSlot
	domains map[string]*configSlot
	writing *workspaceWrite
}

func (w *workspaceStore) slot(domain string) *configSlot {
	if domain == "" {
		return &w.configSlot
	}
	return w.domains[domain]
}

type workspaceWrite struct {
	Domain   string       `json:"domain,omitempty"`
	Revision string       `json:"revision"`
	Config   configFields `json:"config"`
	Patch    configFields `json:"patch"`
	change   *configChange
	tooLarge bool
	plugins  *rewriteOrder
}

type configPreview struct {
	Domain   string       `json:"domain,omitempty"`
	Expected string       `json:"expectedRevision"`
	Patch    configFields `json:"patch"`
}

type configApply struct {
	Expected string `json:"expectedRevision"`
	ID       string `json:"confirmationId"`
}

type configChange struct {
	configApply
	Domain  string       `json:"domain,omitempty"`
	Expires int64        `json:"expiresMs"`
	State   string       `json:"state"`
	Patch   configFields `json:"patch"`
	Saved   string       `json:"savedRevision,omitempty"`
	plan    *workspaceWrite
}

type configView struct {
	Domain    string        `json:"domain,omitempty"`
	Saved     string        `json:"savedRevision"`
	Effective string        `json:"effectiveRevision,omitempty"`
	Config    configFields  `json:"config"`
	Change    *configChange `json:"change,omitempty"`
}

func (w *workspaceStore) switched(c Config) {
	w.effective = ""
	for domain, s := range w.domains {
		s.effective = ""
		if s.applied(domain, c) {
			s.effective = s.revision
		}
	}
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

func (e *Engine) writableLocked(domain, expected string) error {
	s := e.workspace.slot(domain)
	switch {
	case s == nil || s.revision == "":
		return errNeedsDevice
	case expected != s.revision:
		return errReadRevision
	case e.workspace.writing != nil || e.control.active != nil:
		return errReadBusy
	}
	return nil
}

// Compile scripts and validate immutable copies outside both the engine
// and listener locks. Recheck the revision before publishing or reserving.
func (e *Engine) prepareConfig(q configPreview, remote bool) (*workspaceWrite, error) {
	e.mu.Lock()
	if err := e.writableLocked(q.Domain, q.Expected); err != nil {
		e.mu.Unlock()
		return nil, err
	}
	old := e.workspace.slot(q.Domain).saved
	e.mu.Unlock()
	plan := &workspaceWrite{Domain: q.Domain, Revision: uid(), Config: old, Patch: q.Patch}
	if q.Domain == "extensions" {
		plan.plugins = e.plugins.rewriteKeys()
	}
	if err := plan.build(remote); err != nil {
		return nil, err
	}
	if remote && reflect.DeepEqual(old, plan.Config) && !plan.Patch.refreshing() {
		return nil, errReadInvalid
	}
	plan.tooLarge = !shareable(q.Domain, plan.Config)
	if remote && (plan.tooLarge || !shareable(q.Domain, plan.Patch)) {
		return nil, errReadScope
	}
	return plan, nil
}

func (e *Engine) reserveConfigLocked(plan *workspaceWrite, expected string) error {
	if err := e.writableLocked(plan.Domain, expected); err != nil {
		return err
	}
	if plan.Domain == "extensions" && !reflect.DeepEqual(plan.plugins, e.plugins.rewriteKeys()) {
		return errReadRevision
	}
	e.workspace.writing = plan
	return nil
}

// Only the owner can inspect its draft. A stale UI cannot confirm a replacement.
func (p *remotePeer) changeLocked() *configChange {
	c := p.change
	if c == nil {
		return nil
	}
	if c.State == "preview" || c.State == "pending" {
		if time.Now().UnixMilli() >= c.Expires {
			c.State = "expired"
		} else if c.Expected != p.reader.e.workspace.slot(c.Domain).revision {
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
	var get struct {
		Domain string `json:"domain"`
	}
	var preview configPreview
	var apply configApply
	switch path {
	case "/v1/config_get":
		if !decodeRead(raw, &get) {
			return configView{}, errReadInvalid
		}
	case "/v1/config_preview":
		if checkJSON(raw, 4096) != nil || !decodeRequest(raw, &preview, maxConfigInput) || !recordID.MatchString(preview.Expected) || preview.Domain == "" && len(raw) > maxReadInput {
			return configView{}, errReadInvalid
		}
		get.Domain = preview.Domain
	case "/v1/config_apply":
		if !decodeRead(raw, &apply) || !recordID.MatchString(apply.Expected) || !recordID.MatchString(apply.ID) {
			return configView{}, errReadInvalid
		}
	default:
		return configView{}, errReadMissing
	}
	domain := get.Domain
	if domain != "" {
		if !slices.Contains(configDomains, domain) {
			return configView{}, errReadInvalid
		}
		if !slices.Contains(p.info.ConfigDomains, domain) {
			return configView{}, errReadForbidden
		}
	}
	e := p.reader.e
	e.mu.Lock()
	defer e.mu.Unlock()
	if p.revoked() {
		return configView{}, errUnauthorized
	}
	c := p.changeLocked()
	if path == "/v1/config_apply" {
		if c == nil || c.configApply != apply || c.State == "expired" {
			return configView{}, errConfirmation
		}
		if c.State == "conflict" {
			return configView{}, errReadRevision
		}
		domain = c.Domain
	}
	s := e.workspace.slot(domain)
	if s == nil || s.revision == "" {
		return configView{}, errNeedsDevice
	}
	if s.tooLarge {
		return configView{}, errReadScope
	}
	switch path {
	case "/v1/config_preview":
		if c != nil && (c.State == "pending" || c.State == "saving") {
			return configView{}, errReadBusy
		}
		previous := p.change
		e.mu.Unlock()
		plan, err := e.prepareConfig(preview, true)
		e.mu.Lock()
		if err != nil {
			return configView{}, err
		}
		if p.revoked() {
			return configView{}, errUnauthorized
		}
		if p.change != previous || previous != nil && (previous.State == "pending" || previous.State == "saving") {
			return configView{}, errReadBusy
		}
		if err = e.writableLocked(domain, preview.Expected); err != nil {
			return configView{}, err
		}
		p.change = &configChange{configApply: configApply{preview.Expected, uid()}, Domain: domain, State: "preview", Patch: plan.Patch, plan: plan,
			Expires: min(p.info.ExpiresMs, time.Now().Add(2*time.Minute).UnixMilli())}
	case "/v1/config_apply":
		if c.State == "preview" {
			p.change.State = "pending"
		}
	}
	out := configView{Domain: domain, Saved: s.revision, Config: s.saved}
	if p.change != nil && p.change.Domain == domain {
		out.Change = p.changeLocked()
	}
	if domain == "analysis" || domain == "sources" || p.info.AllowStatus && e.control.active == nil && e.captureLocked().Running {
		out.Effective = s.effective
	}
	return out, nil
}

func shareable(domain string, s configFields) bool {
	limit := maxConfigInput
	if domain == "" {
		limit = 96 << 10
	}
	b, err := json.Marshal(s)
	return err == nil && len(b) <= limit
}

func (e *Engine) workspaceCommand(cmd command) (any, error) {
	w := &e.workspace
	switch cmd.Op {
	case "workspaceLoad", "workspaceDecode":
		var legacy struct {
			workspace.Legacy
			Values    map[string]string
			Revisions map[string]string
		}
		if json.Unmarshal(cmd.Read, &legacy) != nil {
			return nil, errReadInvalid
		}
		settings, guard := legacy.Import()
		if !recordID.MatchString(legacy.Revision) {
			legacy.Revision = uid()
		}
		state, cache := importDomains(legacy.Values, legacy.Revisions)
		state.configSlot = newConfigSlot("", captureFields(settings), legacy.Revision)
		views := map[string]configView{}
		for name, s := range state.domains {
			views[name] = configView{Domain: name, Saved: s.revision, Config: s.saved}
		}
		if cmd.Op == "workspaceLoad" {
			e.mu.Lock()
			defer e.mu.Unlock()
			if w.revision != "" {
				return nil, errReadBusy
			}
			*w = state
		}
		return map[string]any{"Config": settings, "GuardTarget": guard, "Revision": legacy.Revision, "Domains": views, "Catalogs": cache}, nil
	case "workspaceRuntime":
		return e.workspaceRuntime(cmd)
	case "workspaceRulePreview":
		return previewRules(cmd.Read)
	case "workspacePrepare":
		var q configPreview
		if !decodeRequest(cmd.Read, &q, maxLocalQuery) {
			return nil, errReadInvalid
		}
		plan, err := e.prepareConfig(q, false)
		if err != nil {
			return nil, err
		}
		e.mu.Lock()
		defer e.mu.Unlock()
		if err = e.reserveConfigLocked(plan, q.Expected); err != nil {
			return nil, err
		}
		return plan, nil
	case "workspaceDecide":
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
		plan := c.plan
		if err := e.reserveConfigLocked(plan, c.Expected); err != nil {
			if err == errReadRevision {
				p.change.State = "conflict"
			}
			return nil, err
		}
		p.change.State = "saving"
		p.change.plan = nil
		plan.change = p.change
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
			s := w.slot(plan.Domain)
			s.saved, s.revision, s.tooLarge = plan.Config, plan.Revision, plan.tooLarge
			e.activateLocked(plan.Domain, s)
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

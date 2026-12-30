package main

import (
	"encoding/json"
	"reflect"
	"slices"
	"strings"
)

type savedScript struct {
	ID, Name, Action, Source string
	Enabled                  bool
	App, Host, Method, Path  string
	IP, Header               string      `json:",omitempty"`
	Changes                  []rewrite   `json:",omitempty"`
	PacketPlugin             *packetForm `json:",omitempty"`
}
type packetForm struct{ Request, Response packetEdits }
type packetEdits struct {
	Body    *string `json:",omitempty"`
	Headers []rewrite
	Source  string
}
type rewriteOrder struct {
	Request  []string `json:"request"`
	Response []string `json:"response"`
}

func emptyOrder() rewriteOrder { return rewriteOrder{[]string{}, []string{}} }
func (o rewriteOrder) stages() map[string][]string {
	return map[string][]string{"request": o.Request, "response": o.Response}
}

func (h *pluginHost) rewriteKeys() *rewriteOrder {
	h.mu.RLock()
	defer h.mu.RUnlock()
	if !h.loaded {
		return nil
	}
	o := emptyOrder()
	for _, item := range h.list {
		m := item.pkg.Manifest
		if len(m.Contributes["request"]) > 0 {
			o.Request = append(o.Request, "plugin:"+m.ID)
		}
		if len(m.Contributes["response"]) > 0 {
			o.Response = append(o.Response, "plugin:"+m.ID)
		}
	}
	return &o
}

func (s savedScript) rule() Rule {
	return Rule{ID: s.ID, Name: s.Name, Action: s.Action, Enabled: s.Enabled, App: s.App, Host: s.Host,
		Method: s.Method, Path: s.Path, IP: s.IP, Header: s.Header}
}

// A request decision is a single form action. It runs before forwarding, even
// for connections without an HTTP body, and never enters the JS stage order.
func (s savedScript) decision() (Rule, bool) {
	if len(s.Changes) != 1 || (s.Changes[0].Kind != "block" && s.Changes[0].Kind != "allow") {
		return Rule{}, false
	}
	r := s.rule()
	r.Action = s.Changes[0].Kind
	return r, true
}

func (s savedScript) stages() []Script {
	if _, ok := s.decision(); ok {
		return nil
	}
	rule := s.rule()
	if s.PacketPlugin == nil {
		return []Script{{Rule: rule, Source: s.Source}}
	}
	var result []Script
	for _, action := range []string{"request", "response"} {
		edits := s.PacketPlugin.Request
		if action == "response" {
			edits = s.PacketPlugin.Response
		}
		if edits.Body != nil || len(edits.Headers) > 0 {
			rule.Action = action
			result = append(result, Script{Rule: rule, Source: edits.Source})
		}
	}
	return result
}

func (p *packetEdits) compile(action string) bool {
	if p.Headers == nil {
		return false
	}
	changes := slices.Clone(p.Headers)
	seen := map[string]map[int]bool{}
	for _, h := range changes {
		if h.Kind != "headerLine" {
			return false
		}
		name := strings.ToLower(strings.TrimSpace(h.Key))
		if seen[name] == nil {
			seen[name] = map[int]bool{}
		}
		if seen[name][h.Index] {
			return false
		}
		seen[name][h.Index] = true
	}
	if p.Body != nil {
		changes = append(changes, rewrite{Kind: "body", Value: *p.Body})
	}
	p.Source = ""
	if len(changes) == 0 {
		return true
	}
	var err error
	p.Source, err = generateScript(action, changes)
	return err == nil
}

// The editable form is authoritative. Never accept a different executable
// hidden behind an innocuous set of packet or quick rewrite fields.
func (s *savedScript) normalize() bool {
	if s.ID == "" || !safeLabel(s.ID, 128) || s.Name == "" || !safeLabel(s.Name, 256) ||
		(s.Action != "request" && s.Action != "response") || (pluginScope{App: s.App, Host: s.Host, Method: s.Method, Path: s.Path}).validate() != nil {
		return false
	}
	if r, ok := s.decision(); ok {
		return s.Action == "request" && s.PacketPlugin == nil && s.Source == "" &&
			s.Changes[0] == (rewrite{Kind: r.Action}) && validRule(savedRule{Rule: r})
	}
	if s.IP != "" || s.Header != "" {
		return false
	}
	switch {
	case s.PacketPlugin != nil:
		p := s.PacketPlugin
		if len(s.Changes) > 0 || !p.Request.compile("request") || !p.Response.compile("response") || p.Request.Source == "" && p.Response.Source == "" {
			return false
		}
		s.Source = ""
		s.Action = "request"
		if p.Response.Source != "" {
			s.Action = "response"
		}
	case len(s.Changes) > 0:
		for _, c := range s.Changes {
			if c.Kind == "headerLine" || c.Index != 0 {
				return false
			}
		}
		source, err := generateScript(s.Action, s.Changes)
		if err != nil {
			return false
		}
		s.Source = source
	default:
		if len(s.Source) > scriptSourceLimit || strings.TrimSpace(s.Source) == "" || strings.ContainsRune(s.Source, 0) {
			return false
		}
	}
	return true
}

func (f configFields) activeScripts() []Script {
	result := []Script{}
	for _, s := range *f.Scripts {
		if s.Enabled {
			if r, ok := s.decision(); ok {
				result = append(result, Script{Rule: r})
			} else {
				result = append(result, s.stages()...)
			}
		}
	}
	return result
}

func orderFor(scripts []savedScript, saved rewriteOrder, plugins *rewriteOrder, strict bool) (rewriteOrder, bool) {
	keys := emptyOrder()
	for _, s := range scripts {
		for _, stage := range s.stages() {
			if stage.Action == "request" {
				keys.Request = append(keys.Request, "script:"+s.ID)
			} else {
				keys.Response = append(keys.Response, "script:"+s.ID)
			}
		}
	}
	if plugins != nil {
		keys.Request = append(keys.Request, plugins.Request...)
		keys.Response = append(keys.Response, plugins.Response...)
	}
	merge := func(order, available []string) ([]string, bool) {
		out := []string{}
		for _, key := range order {
			pending := plugins == nil && strings.HasPrefix(key, "plugin:") && pluginID.MatchString(strings.TrimPrefix(key, "plugin:"))
			if !slices.Contains(out, key) && (slices.Contains(available, key) || pending) {
				out = append(out, key)
			} else if strict {
				return nil, false
			}
		}
		for _, key := range available {
			if !slices.Contains(out, key) {
				out = append(out, key)
			}
		}
		return out, true
	}
	req, ok := merge(saved.Request, keys.Request)
	res, ok2 := merge(saved.Response, keys.Response)
	return rewriteOrder{req, res}, ok && ok2
}

func importExtensions(v map[string]string) configFields {
	scripts := []savedScript{}
	seen := map[string]bool{}
	for _, raw := range legacyList(v["scripts"]) {
		var s savedScript
		if len(scripts) == 16 {
			break
		}
		if !decodeRequest(raw, &s, maxLocalQuery) || seen[s.ID] || !s.normalize() {
			continue
		}
		// A syntactically damaged script stays editable, but cannot run.
		if s.Enabled {
			for _, stage := range s.stages() {
				if checkScript(stage) != nil {
					s.Enabled = false
					break
				}
			}
		}
		scripts = append(scripts, s)
		seen[s.ID] = true
	}
	var order rewriteOrder
	if json.Unmarshal([]byte(v["rewriteOrder"]), &order) != nil {
		order = emptyOrder()
	}
	order, _ = orderFor(scripts, order, nil, false)
	return configFields{Scripts: &scripts, Order: &order}
}

func (plan *workspaceWrite) buildExtensions(remote bool) error {
	p, s := &plan.Patch, &plan.Config
	if p.Scripts != nil {
		if len(*p.Scripts) > 16 {
			return errReadInvalid
		}
		old := map[string]savedScript{}
		for _, script := range *s.Scripts {
			old[script.ID] = script
		}
		seen := map[string]bool{}
		for i := range *p.Scripts {
			script := &(*p.Scripts)[i]
			if !script.normalize() || seen[script.ID] {
				return errReadInvalid
			}
			seen[script.ID] = true
			previous := old[script.ID]
			if reflect.DeepEqual(previous, *script) {
				continue
			}
			previous.Enabled = script.Enabled
			// Editing code or scope and enabling it are separate decisions.
			if remote && script.Enabled && !reflect.DeepEqual(previous, *script) {
				return errReadInvalid
			}
			for _, stage := range script.stages() {
				if err := checkScript(stage); err != nil {
					if err == errScriptBusy {
						return errReadBusy
					}
					return errReadInvalid
				}
			}
		}
		s.Scripts = p.Scripts
	}
	order := *s.Order
	if p.Order != nil {
		if plan.plugins == nil {
			return errReadBusy
		}
		if p.Order.Request == nil || p.Order.Response == nil {
			return errReadInvalid
		}
		order = *p.Order
	}
	next, ok := orderFor(*s.Scripts, order, plan.plugins, p.Order != nil && remote)
	if !ok {
		return errReadInvalid
	}
	s.Order = &next
	p.Order = s.Order
	return nil
}

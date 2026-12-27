package main

import (
	"encoding/json"
	"net/http"
	"net/url"
	"reflect"
	"slices"
	"strings"
)

func projectRules(rules []savedRule, mode string) []Rule {
	result := []Rule{}
	for _, r := range rules {
		if mode == "debug" && (r.Action == "request" || r.Action == "response") ||
			mode == "guard" && (r.Action == "allow" || r.Action == "block") && !r.deep() {
			result = append(result, r.Rule)
		}
	}
	return result
}

// The local host supplies transient rules separately. Never serialize these
// along with saved settings, or carry them across a mode change.
func (e *Engine) workspaceRuntime(cmd command) (any, error) {
	var q struct {
		Temporary []Rule
	}
	if json.Unmarshal(cmd.Read, &q) != nil {
		return nil, errReadInvalid
	}
	e.mu.Lock()
	if e.workspace.domains == nil {
		e.mu.Unlock()
		return nil, errNeedsDevice
	}
	persistent := e.workspace.slot("rules").saved.Rules
	f := e.workspace.slot("extensions").saved
	policy := e.workspace.slot("https").saved.HTTPS
	e.mu.Unlock()
	rules := projectRules(*persistent, cmd.Action)
	if cmd.Action != "debug" {
		return map[string]any{"Rules": rules}, nil
	}
	return map[string]any{"Rules": append(rules, q.Temporary...), "Scripts": f.activeScripts(), "RewriteOrder": f.Order, "TLS": policy}, nil
}

func (s *configSlot) applied(domain string, c Config) bool {
	if immediateDomain(domain) {
		return true
	}
	if c.Mode != "debug" && c.Mode != "guard" {
		return false
	}
	if domain == "guard" {
		return c.Mode == "guard" && c.Target == *s.saved.GuardTarget
	}
	if domain == "observer" {
		return c.Mode == "debug" && c.Backend == "ecapture" && c.AutoObserver == *s.saved.AutoObserver &&
			(c.AutoObserver || c.ObserverPort == *s.saved.ObserverPort)
	}
	if domain == "backend" {
		return c.Backend == *s.saved.Backend
	}
	if c.Backend == "ecapture" {
		return false
	}
	if domain == "rules" {
		return slices.Equal(c.Rules, projectRules(*s.saved.Rules, c.Mode))
	}
	if c.Mode != "debug" {
		return false
	}
	switch domain {
	case "https":
		return reflect.DeepEqual(c.TLS, s.saved.HTTPS.policy())
	case "extensions":
		return reflect.DeepEqual(c.Scripts, s.saved.activeScripts()) && reflect.DeepEqual(c.RewriteOrder, s.saved.Order.stages())
	}
	return false
}

// No fallible engine operation follows the disk commit. Apply only the
// currently relevant projection under Engine.mu, leaving session resources,
// in-flight requests, temporary rules and network simulation untouched.
func (e *Engine) activateLocked(domain string, s *configSlot) {
	if immediateDomain(domain) {
		s.effective = s.revision
		return
	}
	c := &e.cfg
	if c.Backend == "ecapture" || c.Mode != "debug" && c.Mode != "guard" {
		return
	}
	switch domain {
	case "rules":
		rules := projectRules(*s.saved.Rules, c.Mode)
		if c.Mode == "debug" {
			for _, r := range c.Rules {
				if r.Action == "block" || r.Action == "allow" {
					rules = append(rules, r)
				}
			}
		}
		c.Rules = rules
	case "https":
		if c.Mode != "debug" {
			return
		}
		c.TLS = s.saved.HTTPS.policy()
	case "extensions":
		if c.Mode != "debug" {
			return
		}
		c.Scripts = s.saved.activeScripts()
		c.RewriteOrder = s.saved.Order.stages()
	default:
		return
	}
	s.effective = s.revision
	e.rev++
}

type ruleSample struct {
	App, Host, IP, Method, Path string
	Code                        int
}

// Android's batch of summaries lacks request headers. An explicitly chosen
// record can provide them. A missing field is not evidence of a mismatch.
func (x ruleSample) preview(r Rule, request *Message) string {
	if r.Header != "" && (request == nil || request.Headers == nil) || r.App != "" && x.App == "" ||
		r.Host != "" && x.Host == "" || r.IP != "" && x.IP == "" || r.Method != "" && x.Method == "" ||
		r.Code != 0 && x.Code == 0 || r.Path != "" && x.Path == "" {
		return "unknown"
	}
	path, _, _ := strings.Cut(x.Path, "?")
	u, err := url.ParseRequestURI(path)
	if err != nil {
		return "unknown"
	}
	req := &http.Request{Method: x.Method, URL: u}
	if r.Header != "" {
		req.Header = canonicalHeaders(request.Headers)
		if target, err := url.Parse(request.URL); err == nil {
			req.Host = target.Host
		}
	}
	r.Enabled = true
	if r.matches(flow{App: x.App, Host: x.Host, IP: x.IP}, req, x.Code, true) {
		return "match"
	}
	return "miss"
}

func previewRules(raw []byte) (any, error) {
	var q struct {
		Rule    Rule
		Samples []ruleSample
	}
	if !decodeBounded(raw, &q, maxLocalQuery) || len(q.Samples) > 500 {
		return nil, errReadInvalid
	}
	results := make([]string, len(q.Samples))
	for i, x := range q.Samples {
		results[i] = x.preview(q.Rule, nil)
	}
	return map[string]any{"results": results}, nil
}

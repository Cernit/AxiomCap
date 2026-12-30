package main

import (
	"net/http"
	"net/url"
	"reflect"
	"strings"
)

func breakpoints(rules []savedRule) []Rule {
	result := make([]Rule, len(rules))
	for i, r := range rules {
		result[i] = r.Rule
	}
	return result
}

// Start every capture with the same saved breakpoints and rewrites used for live updates.
func (e *Engine) workspaceRuntime(cmd command) (any, error) {
	if cmd.Action != "debug" || len(cmd.Read) != 0 {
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
	return map[string]any{"Rules": breakpoints(*persistent), "Scripts": f.activeScripts(), "RewriteOrder": f.Order, "TLS": policy}, nil
}

// A capture can start with an outdated host snapshot. Use the same saved
// rules at the point of activation as for an edit made during capture.
func (s *configSlot) applyRules(domain string, c *Config) bool {
	switch domain {
	case "rules":
		c.Rules = breakpoints(*s.saved.Rules)
	case "extensions":
		c.Scripts = s.saved.activeScripts()
		c.RewriteOrder = s.saved.Order.stages()
	default:
		return false
	}
	return true
}

func (s *configSlot) applyOnSwitch(domain string, c *Config) bool {
	if immediateDomain(domain) {
		return true
	}
	if c.Mode != "debug" {
		return false
	}
	if domain == "observer" {
		return c.Backend == "ecapture" && c.AutoObserver == *s.saved.AutoObserver &&
			(c.AutoObserver || c.ObserverPort == *s.saved.ObserverPort)
	}
	if domain == "backend" {
		return c.Backend == *s.saved.Backend
	}
	if c.Backend == "ecapture" {
		return false
	}
	if domain == "https" {
		return reflect.DeepEqual(c.TLS.normalized(), s.saved.HTTPS.policy().normalized())
	}
	return s.applyRules(domain, c)
}

// No fallible engine operation follows the disk commit. Apply only the
// currently relevant projection under Engine.mu, leaving session resources,
// in-flight requests and network simulation untouched.
func (e *Engine) activateLocked(domain string, s *configSlot) {
	if immediateDomain(domain) {
		s.effective = s.revision
		return
	}
	c := &e.cfg
	if c.Backend == "ecapture" || c.Mode != "debug" {
		return
	}
	if domain == "https" {
		c.TLS = s.saved.HTTPS.policy()
		e.autoBypass.clear()
	} else if !s.applyRules(domain, c) {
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
	if r.matches(flow{App: x.App, Host: x.Host, IP: x.IP}, req, x.Code) {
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

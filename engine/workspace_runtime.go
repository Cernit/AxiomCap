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
	if domain == "analysis" || domain == "sources" {
		return true
	}
	if c.Mode != "debug" && c.Mode != "guard" {
		return false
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
	if domain == "analysis" || domain == "sources" {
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

// Android summary rows have no request headers. Missing evidence is
// indeterminate, never a positive or negative match inferred from a blank.
func previewRules(raw []byte) (any, error) {
	var q struct {
		Rule    Rule
		Samples []struct {
			App, Host, IP, Method, Path string
			Code                        int
		}
	}
	if !decodeBounded(raw, &q, maxLocalQuery) || len(q.Samples) > 500 {
		return nil, errReadInvalid
	}
	r := q.Rule
	r.Enabled = true
	results := make([]string, len(q.Samples))
	for i, x := range q.Samples {
		results[i] = "unknown"
		if r.Header != "" || r.App != "" && x.App == "" || r.Host != "" && x.Host == "" || r.IP != "" && x.IP == "" ||
			r.Method != "" && x.Method == "" || r.Code != 0 && x.Code == 0 || r.Path != "" && x.Path == "" {
			continue
		}
		path, _, _ := strings.Cut(x.Path, "?")
		u, err := url.ParseRequestURI(path)
		if err != nil {
			continue
		}
		results[i] = "miss"
		if r.matches(flow{App: x.App, Host: x.Host, IP: x.IP}, &http.Request{Method: x.Method, URL: u}, x.Code, true) {
			results[i] = "match"
		}
	}
	return map[string]any{"results": results}, nil
}

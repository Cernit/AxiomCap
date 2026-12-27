package main

import (
	"encoding/base64"
	"encoding/json"
	"net"
	"net/url"
	"path"
	"slices"
	"strconv"
	"strings"
	"time"

	"dev.axiomcap/engine/internal/query"
	"dev.axiomcap/engine/internal/workspace"
	"dev.axiomcap/remote"
	"golang.org/x/net/http/httpguts"
)

// Explicit field allowlist. A nil pointer is an omitted patch, an empty
// array is an intentional clear. No session state or host resources.
type configFields struct {
	workspace.Patch
	remote.DisplayOptions
	remote.ObserverOptions
	remote.GuardOptions
	remote.StandbyOptions
	Backend *string         `json:"backend,omitempty"`
	HTTPS   *savedHTTPS     `json:"httpsPolicy,omitempty"`
	Rules   *[]savedRule    `json:"rules,omitempty"`
	Scope   *[]savedScope   `json:"scope,omitempty"`
	Presets *[]query.Preset `json:"presets,omitempty"`
	Scripts *[]savedScript  `json:"scripts,omitempty"`
	Order   *rewriteOrder   `json:"rewriteOrder,omitempty"`
	Sources *[]subscription `json:"sources,omitempty"`
}

type savedRule struct {
	Rule
	ChangedAt int64 `json:",omitempty"`
}

type savedHTTPS struct {
	Bypass        *bool
	Only, Exclude []string
}

func (p savedHTTPS) policy() httpsPolicy { return httpsPolicy{*p.Bypass, p.Only, p.Exclude} }
func (p savedHTTPS) valid() bool {
	return p.Bypass != nil && p.Only != nil && p.Exclude != nil && p.policy().validate() == nil
}

type savedScope struct {
	Address                  string
	Exclude, Children, Exact bool
	Enabled                  *bool
}
type subscription struct {
	URL     string `json:"url"`
	Key     string `json:"key"`
	Refresh bool   `json:"refresh,omitempty"`
}
type cachedCatalog struct {
	subscription
	Digest  string        `json:"digest"`
	Catalog pluginCatalog `json:"catalog"`
}

func captureFields(s workspace.Settings) configFields {
	return configFields{Patch: workspace.Patch{Target: &s.Target, Groups: &s.Groups, Recording: &s.Recording}}
}

func newConfigSlot(domain string, fields configFields, rev string) configSlot {
	if !recordID.MatchString(rev) {
		rev = uid()
	}
	s := configSlot{saved: fields, revision: rev, tooLarge: !shareable(fields)}
	if immediateDomain(domain) {
		s.effective = rev
	}
	return s
}

func immediateDomain(domain string) bool {
	switch domain {
	case "analysis", "sources", "display", "standby":
		return true
	}
	return false
}

func validAppearance(value string) bool {
	return value == "SYSTEM" || value == "LIGHT" || value == "DARK"
}

func validBackend(id string) bool { return id == "vpn" || id == "tproxy" || id == "ecapture" }

func validRule(r savedRule) bool {
	if r.ID == "" || !safeLabel(r.ID, 128) || !safeLabel(r.Name, 256) || r.ChangedAt < 0 ||
		r.IP != "" && net.ParseIP(r.IP) == nil || r.Host != "" && !validServerName(domain(r.Host)) ||
		r.Code != 0 && (r.Action != "response" || r.Code < 100 || r.Code > 599) {
		return false
	}
	switch r.Action {
	case "block", "allow":
		if r.App == "" && r.Host == "" && r.IP == "" && !r.deep() {
			return false
		}
	case "request", "response":
	default:
		return false
	}
	if r.Header != "" {
		key, value, _ := strings.Cut(r.Header, ":")
		if !httpguts.ValidHeaderFieldName(strings.TrimSpace(key)) || !httpguts.ValidHeaderFieldValue(value) {
			return false
		}
	}
	return (pluginScope{App: r.App, Host: r.Host, Method: r.Method, Path: r.Path}).validate() == nil
}

func validScope(items []savedScope) bool {
	rules := make([]query.Rule, len(items))
	for i, r := range items {
		if r.Enabled == nil {
			items[i].Enabled = new(true)
		}
		rules[i] = query.Rule{Address: r.Address, Excluded: r.Exclude, Subdomains: r.Children, Exact: r.Exact, Enabled: r.Enabled}
	}
	_, err := query.Compile(query.Filter{Scope: &rules}, query.Results{})
	return err == nil
}

func validPresets(items []query.Preset) bool {
	if len(items) > 20 {
		return false
	}
	seen := map[string]bool{}
	for i, p := range items {
		if seen[p.Name] {
			return false
		}
		seen[p.Name] = true
		normalized, err := p.Normalize()
		if err != nil {
			return false
		}
		if t := normalized.Text; t != nil {
			if _, err := (searchOptions{Term: t.Term, Scope: t.Field, CaseSensitive: t.Case, Regex: t.Regex}).compile(); err != nil {
				return false
			}
		}
		items[i] = normalized
	}
	b, err := json.Marshal(items)
	return err == nil && len(b) <= 128<<10
}

func (s subscription) valid() bool {
	u, err := url.Parse(s.URL)
	if err != nil || len(s.URL) > 1024 || !strings.HasPrefix(s.URL, "https://") || u.Hostname() == "" || u.User != nil ||
		u.RawQuery != "" || u.ForceQuery || strings.Contains(s.URL, "#") || u.Path == "" || u.Path == "/" || path.Clean(u.Path) != u.Path {
		return false
	}
	if u.Port() != "" {
		if _, err := strconv.ParseUint(u.Port(), 10, 16); err != nil {
			return false
		}
	}
	key, err := base64.StdEncoding.Strict().DecodeString(s.Key)
	return err == nil && len(key) == 32 && base64.StdEncoding.EncodeToString(key) == s.Key
}
func (f configFields) refreshing() bool {
	return f.Sources != nil && slices.ContainsFunc(*f.Sources, func(v subscription) bool { return v.Refresh })
}

// Read each old preference independently. Never rewrite malformed preferences
// as a side effect of merely opening the app or saving a different domain.
func importDomains(v, revisions map[string]string) (workspaceStore, []cachedCatalog) {
	w := workspaceStore{domains: map[string]*configSlot{}}
	add := func(domain string, f configFields) {
		s := newConfigSlot(domain, f, revisions[domain])
		w.domains[domain] = &s
	}
	boolValue := func(key string, defaultValue bool) *bool {
		switch v[key] {
		case "true":
			return new(true)
		case "false":
			return new(false)
		}
		return &defaultValue
	}
	appearance := v["appearance"]
	if !validAppearance(appearance) {
		appearance = "SYSTEM"
	}
	add("display", configFields{DisplayOptions: remote.DisplayOptions{
		Appearance: &appearance, CompactRows: boolValue("compactRows", false), ShowRate: boolValue("showRate", true),
		PendingAlerts: boolValue("pendingAlerts", true), FloatingControls: boolValue("floatingControls", false),
	}})
	add("standby", configFields{StandbyOptions: remote.StandbyOptions{Standby: boolValue("standby", true)}})
	rawPort, hasPort := v["observerPort"]
	port, err := strconv.Atoi(rawPort)
	if err != nil {
		port = 28257
	}
	add("observer", configFields{ObserverOptions: remote.ObserverOptions{AutoObserver: boolValue("autoObserver", !hasPort), ObserverPort: &port}})
	guard := v["guardTarget"]
	if guard != "" && !workspace.ValidPackage(guard) {
		guard = "!"
	}
	add("guard", configFields{GuardOptions: remote.GuardOptions{GuardTarget: &guard}})
	backend := v["backend"]
	if !validBackend(backend) {
		backend = "vpn"
	}
	add("backend", configFields{Backend: &backend})
	raw, present := v["httpsPolicy"]
	var policy savedHTTPS
	if !decodeRequest([]byte(raw), &policy, maxLocalQuery) || !policy.valid() {
		policy = savedHTTPS{new(present), []string{}, []string{}}
	}
	add("https", configFields{HTTPS: &policy})
	rules := []savedRule{}
	seen := map[string]bool{}
	for _, raw := range legacyList(v["rules"]) {
		var r savedRule
		if decodeRequest(raw, &r, maxLocalQuery) && validRule(r) && !seen[r.ID] {
			rules = append(rules, r)
			seen[r.ID] = true
		}
	}
	add("rules", configFields{Rules: &rules})
	var scope []savedScope
	if strictJSON([]byte(v["scope"]), &scope) != nil || scope == nil || !validScope(scope) {
		scope = []savedScope{}
	}
	presets := []query.Preset{}
	for _, raw := range legacyList(v["presets"]) {
		var p query.Preset
		// Older versions may have written extra metadata. Only copy criteria.
		if json.Unmarshal(raw, &p) == nil && len(presets) < 20 && validPresets(append(presets, p)) {
			presets = append(presets, p)
		}
	}
	_ = validPresets(presets)
	add("analysis", configFields{Scope: &scope, Presets: &presets})
	add("extensions", importExtensions(v))
	var sources = []subscription{}
	cache := []cachedCatalog{}
	seen = map[string]bool{}
	for _, raw := range legacyList(v["sources"]) {
		var c cachedCatalog
		if len(cache) < 8 && decodeRequest(raw, &c, maxLocalQuery) && !seen[c.URL] && c.valid() && !c.Refresh && pluginDigest.MatchString(c.Digest) && c.Catalog.valid() {
			sources = append(sources, c.subscription)
			cache = append(cache, c)
			seen[c.URL] = true
		}
	}
	add("sources", configFields{Sources: &sources})
	return w, cache
}

func legacyList(raw string) []json.RawMessage {
	var list []json.RawMessage
	if json.Unmarshal([]byte(raw), &list) != nil {
		return nil
	}
	return list
}

// Every accepted patch belongs to exactly one domain. Build a normalized
// patch as well as the full next document for host review and persistence.
func (plan *workspaceWrite) build(remote bool) error {
	p, s := plan.Patch, &plan.Config
	if p == (configFields{}) {
		return errReadInvalid
	}
	var accepted configFields
	switch plan.Domain {
	case "":
		accepted.Patch = p.Patch
		next, ok := (workspace.Settings{Target: *s.Target, Groups: *s.Groups, Recording: *s.Recording}).Apply(p.Patch)
		if !ok {
			return errReadInvalid
		}
		*s = captureFields(next)
		if p.Target != nil {
			plan.Patch.Target = s.Target
		}
	case "display":
		if p.Appearance != nil {
			if !validAppearance(*p.Appearance) {
				return errReadInvalid
			}
			s.Appearance = p.Appearance
		}
		if p.CompactRows != nil {
			s.CompactRows = p.CompactRows
		}
		if p.ShowRate != nil {
			s.ShowRate = p.ShowRate
		}
		if p.FloatingControls != nil {
			s.FloatingControls = p.FloatingControls
		}
		if p.PendingAlerts != nil {
			s.PendingAlerts = p.PendingAlerts
		}
		accepted.DisplayOptions = p.DisplayOptions
	case "standby":
		if p.Standby == nil {
			return errReadInvalid
		}
		accepted.Standby, s.Standby = p.Standby, p.Standby
	case "observer":
		if p.AutoObserver != nil {
			s.AutoObserver = p.AutoObserver
		}
		if p.ObserverPort != nil {
			// Android lets the user clear the field while typing. A remote
			// submission is final, so it must contain a usable port.
			if *p.ObserverPort < 0 || *p.ObserverPort > 99999 || remote && (*p.ObserverPort < 1 || *p.ObserverPort > 65535) {
				return errReadInvalid
			}
			s.ObserverPort = p.ObserverPort
		}
		accepted.ObserverOptions = p.ObserverOptions
	case "guard":
		if p.GuardTarget == nil || *p.GuardTarget != "" && !workspace.ValidPackage(*p.GuardTarget) {
			return errReadInvalid
		}
		accepted.GuardTarget, s.GuardTarget = p.GuardTarget, p.GuardTarget
	case "backend":
		if p.Backend == nil || !validBackend(*p.Backend) {
			return errReadInvalid
		}
		accepted.Backend = p.Backend
		s.Backend = p.Backend
	case "https":
		if p.HTTPS == nil || !p.HTTPS.valid() {
			return errReadInvalid
		}
		accepted.HTTPS = p.HTTPS
		s.HTTPS = p.HTTPS
	case "rules":
		if p.Rules == nil {
			return errReadInvalid
		}
		old := map[string]savedRule{}
		for _, r := range *s.Rules {
			old[r.ID] = r
		}
		seen := map[string]bool{}
		for i, r := range *p.Rules {
			if seen[r.ID] || !validRule(r) {
				return errReadInvalid
			}
			seen[r.ID] = true
			prev, found := old[r.ID]
			r.ChangedAt = prev.ChangedAt
			if found && prev.Enabled != r.Enabled {
				r.ChangedAt = time.Now().UnixMilli()
			}
			(*p.Rules)[i] = r
		}
		accepted.Rules = p.Rules
		s.Rules = p.Rules
	case "analysis":
		if p.Scope != nil {
			if !validScope(*p.Scope) {
				return errReadInvalid
			}
			accepted.Scope = p.Scope
			s.Scope = p.Scope
		}
		if p.Presets != nil {
			if !validPresets(*p.Presets) {
				return errReadInvalid
			}
			accepted.Presets = p.Presets
			s.Presets = p.Presets
		}
	case "extensions":
		accepted.Scripts, accepted.Order = p.Scripts, p.Order
		if accepted != p {
			return errReadInvalid
		}
		return plan.buildExtensions(remote)
	case "sources":
		if p.Sources == nil || len(*p.Sources) > 8 {
			return errReadInvalid
		}
		sources := slices.Clone(*p.Sources)
		seen := map[string]bool{}
		for i, v := range sources {
			if !v.valid() || seen[v.URL] {
				return errReadInvalid
			}
			seen[v.URL] = true
			// Only the phone fetches a catalog, after approval. A new trust
			// anchor can never inherit a previous key's verified directory.
			sources[i].Refresh = false
			if !slices.Contains(*s.Sources, sources[i]) {
				(*p.Sources)[i].Refresh = true
			}
		}
		accepted.Sources = p.Sources
		s.Sources = &sources
	default:
		return errReadInvalid
	}
	if p != accepted {
		return errReadInvalid
	}
	return nil
}

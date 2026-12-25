package main

import (
	"context"
	"slices"
)

// Metadata is descriptive, never a command or a grant. In particular a
// contribution cannot choose its own operation, host permissions or effect.
type pluginAction struct {
	PluginID       string        `json:"pluginId"`
	Name           string        `json:"name"`
	Version        string        `json:"version"`
	Kind           string        `json:"kind"`
	ID             string        `json:"id"`
	Title          string        `json:"title"`
	Effect         string        `json:"effect"`
	Operation      string        `json:"operation,omitempty"`
	RequiredFields []string      `json:"requiredFields,omitempty"`
	Unavailable    string        `json:"unavailable,omitempty"`
	Ref            string        `json:"actionRef,omitempty"`
	Fields         []pluginField `json:"fields,omitempty"`
	Extension      string        `json:"extension,omitempty"`
}

var contributionKinds = []string{
	"tools", "decoders", "encoders", "inspectors", "analyzers", "exporters",
	"annotations", "passive", "request", "response", "responders", "networkProfiles",
}

func (m pluginManifest) inspectorFields() []string {
	var fields []string
	if m.allows("request.url.read") {
		fields = append(fields, "url")
	}
	if m.allows("headers.metadata") || m.allows("request.headers.read") || m.allows("response.headers.read") {
		fields = append(fields, "headers")
	}
	if m.allows("request.body.read") || m.allows("response.body.read") {
		fields = append(fields, "bodies")
	}
	return fields
}

func (c readClient) describeAction(b pluginBinding, revision string) pluginAction {
	m := b.p.pkg.Manifest
	a := pluginAction{PluginID: m.ID, Name: m.Name, Version: m.Version, Kind: b.kind,
		ID: b.item.ID, Title: b.item.Title, Effect: "readOnly"}
	switch b.kind {
	case "tools":
		a.Operation = "plugin_tool"
	case "encoders", "decoders":
		a.Operation = "plugin_transform"
	case "inspectors":
		a.Operation, a.RequiredFields = "plugin_inspect", m.inspectorFields()
		if !c.permits("targets") || slices.ContainsFunc(a.RequiredFields, func(field string) bool { return !c.canRead(field) }) {
			a.Unavailable = "forbidden"
		}
	case "analyzers", "exporters":
		a.Operation = "plugin_session"
		if !m.allows("session.read") || !c.permits("targets") {
			a.Unavailable = "forbidden"
		}
	case "annotations", "passive":
		// These are existing scoped queries, never per-plugin invocations.
		field := "tags"
		if b.kind == "passive" {
			field = "checks"
		}
		a.Operation, a.RequiredFields = "records_"+field, []string{field}
		if !c.canRead(field) {
			a.Unavailable = "forbidden"
		}
		return a
	default:
		a.Effect, a.Unavailable = "device", "needs_device_action"
		return a
	}
	if m.allows("storage") || m.allows("session.storage") {
		a.Effect = "isolated"
	}
	if !c.canUseTool(a.Operation) {
		a.Unavailable = "forbidden"
	}
	if a.Unavailable == "" {
		a.Ref = readDigest(revision, m.ID, b.p.saved.Digest, b.kind, b.item.ID)
		a.Fields, a.Extension = b.item.Fields, b.item.Extension
	}
	return a
}

type actionSnapshot struct {
	revision string
	tags     uint64
	loaded   bool
	bindings []pluginBinding
}

// Installed packages are immutable. Copy just the current bindings under
// the host lock. No VM invocation, form encoding or disk access under it.
func (c readClient) actions() actionSnapshot {
	h := &c.e.plugins
	h.mu.RLock()
	generation, tags, loaded := h.actionVersion, h.tagVersion, h.loaded
	list := slices.Clone(h.list)
	var network *installedPlugin
	if h.network != nil {
		network = h.network.plugin
	}
	h.mu.RUnlock()
	s := actionSnapshot{revision: c.actionVersion(generation), tags: tags, loaded: loaded}
	for _, p := range list {
		if !p.saved.Enabled && p != network {
			continue
		}
		for _, kind := range contributionKinds {
			for _, item := range p.pkg.Manifest.Contributes[kind] {
				s.bindings = append(s.bindings, pluginBinding{h, p, kind, item})
			}
		}
	}
	return s
}

func (c readClient) actionVersion(generation uint64) string {
	return readDigest(c.e.reads.instance, c.grant, "plugins", generation)
}

func (c readClient) pluginRevision() string {
	h := &c.e.plugins
	h.mu.RLock()
	v := h.actionVersion
	h.mu.RUnlock()
	return c.actionVersion(v)
}

func (c readClient) addPluginActions(caps *readCapabilities) {
	s := c.actions()
	caps.PluginRevision = s.revision
	if c.canRead("tags") {
		caps.TagRevision = readDigest(c.grant, s.tags)
	}
	caps.Operations = append(caps.Operations, "plugin_actions")
	for _, b := range s.bindings {
		a := c.describeAction(b, s.revision)
		if a.Ref != "" && !slices.Contains(caps.Operations, a.Operation) {
			caps.Operations = append(caps.Operations, a.Operation)
		}
	}
}

func (c readClient) pluginActions(ctx context.Context, q pageRequest) (toolPage[pluginAction], error) {
	s := c.actions()
	if !s.loaded {
		return toolPage[pluginAction]{}, errNeedsDevice
	}
	items := make([]pluginAction, 0, len(s.bindings))
	for _, b := range s.bindings {
		items = append(items, c.describeAction(b, s.revision))
	}
	page, err := pageTools(ctx, c, q, "plugin_actions", s.revision, items)
	if s.revision != c.pluginRevision() {
		return toolPage[pluginAction]{}, errReadRevision
	}
	return page, err
}

// A grant-specific reference is re-derived only for runnable contributions.
// Re-enabling the same digest or rolling back an update cannot revive one.
type selectedAction struct {
	pluginBinding
	ref, revision string
}

func (c readClient) selectAction(op, ref string) (selectedAction, error) {
	if !c.canUseTool("plugin_actions") || !c.canUseTool(op) {
		return selectedAction{}, errReadForbidden
	}
	if ref == "" {
		return selectedAction{}, errReadInvalid
	}
	s := c.actions()
	for _, b := range s.bindings {
		a := c.describeAction(b, s.revision)
		if a.Ref == ref && a.Operation == op {
			return selectedAction{b, ref, s.revision}, nil
		}
	}
	return selectedAction{}, errReadRevision
}

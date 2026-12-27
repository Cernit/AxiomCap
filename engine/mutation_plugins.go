package main

import (
	"context"
	"maps"
	"slices"
)

type installedQuery struct {
	pageRequest
	IncludeSettings bool `json:"includeSettings,omitempty"`
}

type pluginInfo struct {
	ID          string         `json:"pluginId"`
	Name        string         `json:"name"`
	Version     string         `json:"version"`
	Enabled     bool           `json:"enabled"`
	Kinds       []string       `json:"kinds"`
	Permissions []string       `json:"permissions"`
	Scope       pluginScope    `json:"scope"`
	Settings    []pluginField  `json:"settings,omitempty"`
	Values      map[string]any `json:"values,omitempty"`
	Hidden      []string       `json:"hidden,omitempty"`
}

// Installed packages include disabled items that plugin_actions deliberately
// skips. Only expose form metadata and user preferences. A package's source,
// activation handle, private storage and VM state stay on the phone.
func (c readClient) installed(ctx context.Context, q installedQuery) (toolPage[pluginInfo], error) {
	h := &c.e.plugins
	h.mu.RLock()
	if !h.loaded {
		h.mu.RUnlock()
		return toolPage[pluginInfo]{}, errNeedsDevice
	}
	generation, list := h.actionVersion, slices.Clone(h.list)
	var active *installedPlugin
	if h.network != nil {
		active = h.network.plugin
	}
	h.mu.RUnlock()
	items := make([]pluginInfo, 0, len(list))
	for _, p := range list {
		m := p.pkg.Manifest
		item := pluginInfo{ID: m.ID, Name: m.Name, Version: m.Version, Enabled: p.saved.Enabled || active == p, Scope: p.saved.Scope,
			Kinds: []string{}, Permissions: append([]string{}, m.Permissions...)}
		for _, kind := range contributionKinds {
			if len(m.Contributes[kind]) > 0 {
				item.Kinds = append(item.Kinds, kind)
			}
		}
		if q.IncludeSettings {
			item.Values = maps.Clone(p.saved.Values)
			for _, f := range m.Settings {
				if privateField(f.ID) || privateField(f.Title) {
					item.Hidden = append(item.Hidden, f.ID)
					delete(item.Values, f.ID)
					continue
				}
				item.Settings = append(item.Settings, f)
			}
		}
		items = append(items, item)
	}
	return pageTools(ctx, c, q.pageRequest, readDigest("plugins_list", q.IncludeSettings), c.actionVersion(generation), items)
}

type pluginChange struct {
	ID       string         `json:"operationId"`
	Expected string         `json:"expectedRevision"`
	PluginID string         `json:"pluginId"`
	Action   string         `json:"action"`
	Scope    *pluginScope   `json:"scope,omitempty"`
	Values   map[string]any `json:"values,omitempty"`
}

// Resolve and validate again under the same writer lock as Android. Settings
// are a patch, but a supplied scope replaces the complete scope. Saving a
// form disables the plugin, just as it does on the phone.
func (c readClient) preparePlugin(q pluginChange) (command, error) {
	h := &c.e.plugins
	if q.Expected == "" || !pluginID.MatchString(q.PluginID) {
		return command{}, errReadInvalid
	}
	if c.pluginRevision() != q.Expected {
		return command{}, errReadRevision
	}
	p, index := h.find(q.PluginID)
	if p == nil {
		return command{}, errReadMissing
	}
	cmd := command{ID: q.PluginID, Action: q.Action, Plugin: pluginOptions{Digest: p.saved.Digest}}
	if q.Action != "settings" && (q.Scope != nil || q.Values != nil) {
		return command{}, errReadInvalid
	}
	switch q.Action {
	case "settings":
		if q.Scope == nil && len(q.Values) == 0 {
			return command{}, errReadInvalid
		}
		scope := p.saved.Scope
		if q.Scope != nil {
			scope = *q.Scope
		}
		if scope.validate() != nil {
			return command{}, errReadInvalid
		}
		values := map[string]any{}
		maps.Copy(values, p.saved.Values)
		for _, f := range p.pkg.Manifest.Settings {
			if _, ok := q.Values[f.ID]; ok && (privateField(f.ID) || privateField(f.Title)) {
				return command{}, errNeedsDevice
			}
		}
		maps.Copy(values, q.Values)
		values, err := fieldValues(p.pkg.Manifest.Settings, values)
		if err != nil || scope == p.saved.Scope && maps.Equal(values, p.saved.Values) {
			return command{}, errReadInvalid
		}
		cmd.Plugin.Scope, cmd.Plugin.Values = scope, values
	case "disable":
		h.mu.RLock()
		enabled := p.saved.Enabled || h.network != nil && h.network.plugin == p
		h.mu.RUnlock()
		if !enabled {
			return command{}, errReadInvalid
		}
	case "up":
		if index == 0 {
			return command{}, errReadInvalid
		}
	default:
		return command{}, errReadInvalid
	}
	return cmd, nil
}

func (p *remotePeer) requestPlugin(ctx context.Context, q pluginChange) (mutationResult, error) {
	c := p.reader
	return p.propose(ctx, mutationResult{ID: q.ID, Action: "plugin_configure"}, q, func() (mutationPlan, error) {
		if _, err := c.preparePlugin(q); err != nil {
			return mutationPlan{}, err
		}
		return mutationPlan{count: 1, preview: mutationPreview{Decision: q.Action}, commit: func() (mutationOutcome, error) {
			h := &c.e.plugins
			h.writer.Lock()
			defer h.writer.Unlock()
			cmd, err := c.preparePlugin(q)
			if err != nil {
				return mutationOutcome{}, err
			}
			if p.revoked() {
				return mutationOutcome{}, errUnauthorized
			}
			if err := h.change(cmd); err != nil {
				return mutationOutcome{}, errStorage
			}
			return mutationOutcome{Revision: c.pluginRevision()}, nil
		}}, nil
	})
}

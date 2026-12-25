package main

import (
	"context"
	"errors"
	"slices"
	"time"
)

// A profile is a one-capture grant. The package and its settings persist, but
// neither the pending confirmation nor the live grant enters the registry.
type networkGrant struct {
	plugin                          *installedPlugin
	scope                           pluginScope
	profile                         networkProfile
	apps                            *captureApps
	target, backend, session, token string
}

func (e *Engine) previewNetwork(cmd command) (any, error) {
	h := &e.plugins
	p, _ := h.find(cmd.ID)
	if p == nil || p.saved.Digest != cmd.Plugin.Digest || !p.pkg.Manifest.allows("network.shape") ||
		len(p.pkg.Manifest.Contributes["networkProfiles"]) != 1 {
		return nil, errPluginChanged
	}
	c, session, _ := e.config()
	setup := cmd.Config
	if c.Mode == "debug" {
		if c.plugins == nil || cmd.Session != session {
			return nil, errors.New("请在可控的抓包会话中启用网络模拟")
		}
		setup = c
	} else if cmd.Session != "" || (setup.Backend != "vpn" && setup.Backend != "tproxy") {
		return nil, errors.New("请先选择本地 VPN 或 Root 透明代理")
	}
	if err := setup.validateApps(); err != nil {
		return nil, err
	}
	g := &networkGrant{plugin: p, scope: p.saved.Scope, target: setup.Target, apps: setup.Apps,
		backend: setup.Backend, session: cmd.Session}
	if g.scope.App == "" {
		g.scope.App = g.target
	} else if !g.apps.allows(g.target, g.scope.App) {
		return nil, errors.New("插件范围与目标应用不符，请修改设置与范围")
	}
	if g.scope.App == "" && g.scope.Host == "" {
		return nil, errors.New("请选择单个应用或在设置与范围中指定精确主机")
	}
	if err := g.scope.validate(); err != nil {
		return nil, err
	}

	h.mu.Lock()
	if h.session != session || !slices.Contains(h.list, p) {
		h.mu.Unlock()
		return nil, errPluginChanged
	}
	if h.network != nil {
		h.mu.Unlock()
		return nil, errors.New("请先关闭已启用的网络模拟")
	}
	h.preview = g
	h.mu.Unlock()

	// Register and evaluate exactly once, with settings only. The user
	// approves the host-validated numbers, even for non-deterministic JS.
	item := p.pkg.Manifest.Contributes["networkProfiles"][0]
	b := pluginBinding{h, p, "networkProfiles", item}
	start := time.Now()
	out, err := p.pkg.invoke(context.Background(), pluginInput{
		Kind: b.kind, Key: item.ID, Settings: p.saved.Values, Ctx: map[string]any{},
	}, true)
	var profile networkProfile
	if err == nil {
		err = profile.decode(out)
	}
	if err != nil {
		b.record("模拟参数无效", time.Since(start).Milliseconds())
		return nil, err
	}
	b.record("已生成模拟参数", time.Since(start).Milliseconds())
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.preview != g {
		return nil, errPluginChanged
	}
	g.profile, g.token = profile, uid()
	return map[string]any{"Profile": profile, "Scope": g.scope, "Token": g.token}, nil
}

func (h *pluginHost) enableNetwork(p *installedPlugin, token string) error {
	h.mu.Lock()
	defer h.mu.Unlock()
	g := h.preview
	if g == nil || g.plugin != p || token == "" || g.token != token || h.network != nil {
		return errors.New("模拟设置或抓包会话已变化，请重新确认")
	}
	h.network, h.preview = g, nil
	h.actionVersion++
	return nil
}

func (h *pluginHost) clearNetwork(p *installedPlugin) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.network != nil && (p == nil || h.network.plugin == p) {
		h.network = nil
		h.actionVersion++
	}
	if p == nil || h.preview != nil && h.preview.plugin == p {
		h.preview = nil
	}
}

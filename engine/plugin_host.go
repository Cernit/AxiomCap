package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
)

// Mutations are serialized separately from snapshot reads. Neither disk I/O
// nor JS execution runs under the lock used by the proxy to select hooks.
type pluginHost struct {
	loaded           bool // guarded by mu, published with list
	writer           sync.Mutex
	actionVersion    uint64 // changes even when the same package is re-enabled
	tagVersion       uint64
	tags             map[string]cachedTags
	mu               sync.RWMutex
	dir              string
	list             []*installedPlugin
	session          string
	preview, network *networkGrant
}

type pluginOptions struct {
	Activation        string
	Digest, Kind, Key string
	Scope             pluginScope
	Values            map[string]any
}

type pluginSaved struct {
	Digest   string
	Previous string `json:",omitempty"`
	Enabled  bool
	Scope    pluginScope
	Values   map[string]any
	Storage  json.RawMessage `json:",omitempty"`
}

type pluginEvent struct {
	At, Duration        int64
	Kind, Title, Result string
}

type pluginMemory struct {
	events   []pluginEvent
	session  json.RawMessage
	revision uint64
	sequence uint64
}

type installedPlugin struct {
	activation      string // private to this enable cycle, never persisted
	pkg             *pluginPackage
	saved           pluginSaved
	previousVersion string
	mem             *pluginMemory // guarded by pluginHost.mu
}

type pluginBinding struct {
	host *pluginHost
	p    *installedPlugin
	kind string
	item contribution
}

func (h *pluginHost) resetSession(id string, c Config) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.session = id
	h.preview = nil
	if g := h.network; g != nil {
		if g.session == "" && c.plugins == h && g.backend == c.Backend && g.target == c.Target && g.apps.equal(c.Apps) {
			g.session = id
		} else {
			h.network = nil
			h.actionVersion++
		}
	}
	for _, p := range h.list {
		if p.saved.Enabled && p.pkg.Manifest.allows("session.storage") && len(p.pkg.Manifest.Contributes["annotations"]) > 0 {
			h.invalidateTagsLocked()
		}
		p.mem.session = nil
		p.mem.sequence = 0
		p.mem.revision++
	}
}

func (h *pluginHost) match(f flow, req *http.Request, code int, stage string, order []string, rank int) *Script {
	h.mu.RLock()
	defer h.mu.RUnlock()
	var best *Script
	for _, p := range h.list {
		items := p.pkg.Manifest.Contributes[stage]
		if !p.saved.Enabled || len(items) == 0 {
			continue
		}
		n := rewriteRank(order, "plugin:"+p.pkg.Manifest.ID)
		if n >= rank {
			continue
		}
		r := p.saved.Scope.rule(stage)
		if r.matches(f, req, code, true) {
			r.ID, r.Name = p.pkg.Manifest.ID, p.pkg.Manifest.Name
			best = &Script{Rule: r, plugin: &pluginBinding{h, p, stage, items[0]}}
			rank = n
			if rank == 0 {
				break
			}
		}
	}
	return best
}

func (b pluginBinding) record(result string, duration int64) {
	b.host.mu.Lock()
	defer b.host.mu.Unlock()
	m := b.p.mem
	if len(m.events) >= 40 {
		m.events = m.events[1:]
	}
	m.events = append(m.events, pluginEvent{time.Now().UnixMilli(), duration, b.kind, b.item.Title, result})
}

func (h *pluginHost) snapshot() map[string]any {
	h.mu.RLock()
	defer h.mu.RUnlock()
	items := make([]any, 0, len(h.list))
	for _, p := range h.list {
		item := map[string]any{"Package": p.pkg, "Enabled": p.saved.Enabled, "Activation": p.activation, "Values": p.saved.Values,
			"Scope": p.saved.Scope, "Previous": p.previousVersion, "HasStorage": len(p.saved.Storage) > 0}
		if g := h.network; g != nil && g.plugin == p {
			item["Enabled"], item["NetworkProfile"], item["NetworkScope"] = true, g.profile, g.scope
		}
		items = append(items, item)
	}
	return map[string]any{"Items": items, "TagVersion": h.tagVersion}
}

func (h *pluginHost) find(id string) (*installedPlugin, int) {
	h.mu.RLock()
	defer h.mu.RUnlock()
	for i, p := range h.list {
		if p.pkg.Manifest.ID == id {
			return p, i
		}
	}
	return nil, -1
}

func (h *pluginHost) load(digest string) (*pluginPackage, []byte, error) {
	if pluginDigest.MatchString(digest) {
		raw, err := os.ReadFile(filepath.Join(h.dir, digest+".axplugin"))
		if err == nil {
			p, err := parsePlugin(raw)
			if err == nil && p.Digest == digest {
				return p, raw, nil
			}
		}
	}
	return nil, nil, errors.New("插件文件缺失或校验失败")
}

func (h *pluginHost) open(dir string) error {
	if !filepath.IsAbs(dir) {
		return errors.New("插件目录无效")
	}
	if h.dir != "" {
		if h.dir != dir {
			return errors.New("插件目录已打开")
		}
		return nil
	}
	if err := os.MkdirAll(dir, 0700); err != nil {
		return err
	}
	var records []pluginSaved
	data, err := os.ReadFile(filepath.Join(dir, "registry.json"))
	if err != nil && !os.IsNotExist(err) {
		return err
	}
	if err == nil && (json.Unmarshal(data, &records) != nil || len(records) > maxPlugins) {
		return errors.New("插件目录已损坏，已停止加载")
	}
	h.dir = dir
	var list []*installedPlugin
	for _, r := range records {
		p, _, err := h.load(r.Digest)
		if err != nil || r.Scope.validate() != nil {
			continue
		}
		v, err := fieldValues(p.Manifest.Settings, r.Values)
		if err != nil {
			continue
		}
		r.Values = v
		if len(p.Manifest.Contributes["networkProfiles"]) != 0 {
			r.Enabled = false
		}
		item := &installedPlugin{pkg: p, saved: r, mem: &pluginMemory{}}
		if r.Enabled {
			item.activation = uid()
		}
		if r.Previous != "" {
			if prev, _, err := h.load(r.Previous); err == nil && prev.Manifest.ID == p.Manifest.ID {
				item.previousVersion = prev.Manifest.Version
			} else {
				item.saved.Previous = ""
			}
		}
		list = append(list, item)
	}
	h.mu.Lock()
	if !slices.Equal(tagPlugins(h.list), tagPlugins(list)) {
		h.invalidateTagsLocked()
	}
	h.list = list
	h.actionVersion++
	h.loaded = true
	h.mu.Unlock()
	return nil
}

func writePluginFile(dir, name string, data []byte) error {
	f, err := os.CreateTemp(dir, ".write-")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	if _, err = f.Write(data); err == nil {
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return err
	}
	return os.Rename(f.Name(), filepath.Join(dir, name))
}

// Publish only after the complete new index has been committed. Keep one
// previous package for manual rollback; never reuse its grants or its data.
func (h *pluginHost) publish(next []*installedPlugin) error {
	if h.dir == "" {
		return errors.New("插件目录尚未打开")
	}
	records := make([]pluginSaved, 0, len(next))
	keep := map[string]bool{}
	for _, p := range next {
		records = append(records, p.saved)
		keep[p.saved.Digest] = true
		keep[p.saved.Previous] = true
	}
	data, err := json.Marshal(records)
	if err != nil {
		return err
	}
	if err = writePluginFile(h.dir, "registry.json", data); err != nil {
		return err
	}
	h.mu.Lock()
	old := h.list
	h.list = next
	h.actionVersion++
	if !slices.Equal(tagPlugins(old), tagPlugins(next)) {
		h.invalidateTagsLocked()
	}
	// Settings, replacement, rollback and removal invalidate both grants.
	if h.network != nil && !slices.Contains(next, h.network.plugin) {
		h.network = nil
	}
	if h.preview != nil && !slices.Contains(next, h.preview.plugin) {
		h.preview = nil
	}
	h.mu.Unlock()
	for _, p := range old {
		for _, digest := range []string{p.saved.Digest, p.saved.Previous} {
			if !keep[digest] && pluginDigest.MatchString(digest) {
				os.Remove(filepath.Join(h.dir, digest+".axplugin"))
			}
		}
	}
	return nil
}

func (h *pluginHost) change(cmd command) error {
	old, idx := h.find(cmd.ID)
	opt := cmd.Plugin
	if h.dir == "" {
		return errors.New("无法打开插件目录")
	}
	next := slices.Clone(h.list) // writer lock excludes other publishes
	var p installedPlugin
	if old != nil {
		p = *old
	}
	if cmd.Action != "install" && (old == nil || old.saved.Digest != opt.Digest) {
		return errors.New("插件已变更，请刷新")
	}
	switch cmd.Action {
	case "install", "rollback":
		var pkg *pluginPackage
		var err error
		if cmd.Action == "install" {
			pkg, err = parsePlugin(cmd.Data)
		} else {
			pkg, _, err = h.load(old.saved.Previous)
		}
		if err != nil {
			return err
		}
		if pkg.Manifest.ID != cmd.ID || cmd.Action == "install" && pkg.Digest != opt.Digest {
			return errors.New("插件与预览不一致")
		}
		if old == nil && len(next) >= maxPlugins {
			return fmt.Errorf("最多安装 %d 个插件", maxPlugins)
		}
		if old != nil && old.saved.Digest == pkg.Digest {
			return errors.New("已安装相同的插件包")
		}
		if err = pkg.check(false, nil); err != nil {
			return err
		}
		p = installedPlugin{pkg: pkg, mem: &pluginMemory{}}
		p.saved = pluginSaved{Digest: pkg.Digest, Scope: pkg.Manifest.Scope}
		p.saved.Values, _ = fieldValues(pkg.Manifest.Settings, nil)
		if old != nil {
			p.saved.Previous = old.saved.Digest
			p.previousVersion = old.pkg.Manifest.Version
			p.saved.Scope = old.saved.Scope
		}
		if cmd.Action == "install" {
			if err = writePluginFile(h.dir, pkg.Digest+".axplugin", cmd.Data); err != nil {
				return err
			}
		}
	case "enable":
		if len(p.pkg.Manifest.Contributes["networkProfiles"]) != 0 {
			return h.enableNetwork(old, cmd.Token)
		}
		if len(p.pkg.Manifest.Contributes["responders"]) != 0 && p.saved.Scope.Host == "" {
			return errors.New("本地应答必须指定精确主机名或 IP")
		}
		if err := p.pkg.check(true, p.saved.Values); err != nil {
			return err
		}
		p.saved.Enabled = true
		p.activation = uid()
	case "disable":
		if len(p.pkg.Manifest.Contributes["networkProfiles"]) != 0 {
			h.clearNetwork(old)
			return nil
		}
		p.saved.Enabled = false
	case "settings":
		if err := opt.Scope.validate(); err != nil {
			return err
		}
		v, err := fieldValues(p.pkg.Manifest.Settings, opt.Values)
		if err != nil {
			return err
		}
		p.saved.Values = v
		p.saved.Scope = opt.Scope
		p.saved.Enabled = false
	case "clear":
		p.saved.Storage = nil
		p.saved.Enabled = false
	case "up":
		if idx > 0 {
			next[idx-1], next[idx] = next[idx], next[idx-1]
		}
		return h.publish(next)
	case "remove":
		return h.publish(slices.Delete(next, idx, idx+1))
	default:
		return errors.New("未知插件操作")
	}
	if !p.saved.Enabled {
		p.activation = ""
	}
	if old != nil {
		if p.mem == old.mem {
			h.mu.RLock()
			p.mem = &pluginMemory{events: slices.Clone(old.mem.events)}
			h.mu.RUnlock()
		}
		next[idx] = &p
	} else {
		next = append(next, &p)
	}
	return h.publish(next)
}

func (e *Engine) pluginCommand(cmd command) (any, error) {
	h := &e.plugins
	switch cmd.Action {
	case "previewNetwork":
		return e.previewNetwork(cmd)
	case "clearNetwork":
		h.clearNetwork(nil)
		return h.snapshot(), nil
	case "catalogUpdates":
		var c pluginCatalog
		if !decodeRequest(cmd.Read, &c, maxLocalQuery) || !c.valid() {
			return nil, errReadInvalid
		}
		return h.catalogUpdates(c), nil
	case "verifyCatalog":
		return verifyPluginCatalog(cmd.Data, cmd.Plugin.Key, cmd.Rev, cmd.Plugin.Digest)
	case "inspect":
		p, err := parsePlugin(cmd.Data)
		if err != nil {
			return nil, err
		}
		if cmd.Plugin.Digest != "" && cmd.Plugin.Digest != p.Digest {
			return nil, errors.New("插件包与已签名的目录不匹配")
		}
		if err = p.check(false, nil); err != nil {
			return nil, err
		}
		return p, nil
	case "run":
		return e.runPlugin(cmd)
	case "events", "source", "export":
		p, _ := h.find(cmd.ID)
		if p == nil || p.saved.Digest != cmd.Plugin.Digest {
			return nil, errors.New("未找到此版本的插件")
		}
		if cmd.Action == "events" {
			h.mu.RLock()
			events := slices.Clone(p.mem.events)
			h.mu.RUnlock()
			slices.Reverse(events)
			return map[string]any{"Events": events}, nil
		}
		if cmd.Action == "source" {
			return map[string]any{"Files": p.pkg.Files}, nil
		}
		_, raw, err := h.load(p.saved.Digest)
		return map[string]any{"Data": raw}, err
	case "list":
		return h.snapshot(), nil
	}
	h.writer.Lock()
	defer h.writer.Unlock()
	if cmd.Action == "open" {
		if err := h.open(cmd.Path); err != nil {
			return nil, err
		}
	} else if err := h.change(cmd); err != nil {
		return nil, err
	}
	return h.snapshot(), nil
}

func (p *pluginPackage) check(register bool, values map[string]any) error {
	mode := "compile"
	if register {
		mode = "register"
	}
	_, err := p.invoke(context.Background(), pluginInput{Kind: mode, Settings: values}, true)
	if err != nil {
		return fmt.Errorf("插件检查失败 · %s", strings.TrimSpace(err.Error()))
	}
	return nil
}

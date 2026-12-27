package main

import (
	"path/filepath"
	"strings"
	"testing"
)

func TestRemotePluginSettingsShareRegistryAndRecheckRevision(t *testing.T) {
	d := startRemoteTest(t)
	p, other := d.pair("mcp"), d.pair("web")
	e := d.e
	cmd := installTestPlugin(t, e, pluginFromDir(t, filepath.Join("..", "plugins", "business")))
	pluginCall(t, e, cmd)
	var base toolPage[pluginInfo]
	if raw := d.post(p, "plugins_list", "{}", 200, nil); strings.Contains(raw, "values") || strings.Contains(raw, "activation") || strings.Contains(raw, "Storage") || strings.Contains(raw, "main.js") {
		t.Fatal(raw)
	}
	d.post(p, "plugins_list", installedQuery{IncludeSettings: true}, 200, &base)
	if len(base.Items) != 1 || !base.Items[0].Enabled || base.Items[0].Values["showOK"] != true || base.Version == "" {
		t.Fatal(base)
	}
	q := pluginChange{ID: uid(), Expected: base.Version, PluginID: cmd.ID, Action: "settings", Scope: &pluginScope{Host: "local.test"}, Values: map[string]any{"showOK": false}}
	d.post(other, "plugin_configure", q, 409, nil)
	var task mutationResult
	d.post(p, "plugin_configure", q, 200, &task)
	if task.State != "pending" || task.Preview.Decision != "settings" {
		t.Fatal(task)
	}
	result := d.runTask(p)
	if result.State != "succeeded" || result.Revision == "" || result.Revision == base.Version {
		t.Fatal(result)
	}
	current, _ := e.plugins.find(cmd.ID)
	if current.saved.Enabled || current.saved.Values["field"] != "code" || current.saved.Values["showOK"] != false || current.saved.Scope.Host != "local.test" {
		t.Fatal("incorrect settings")
	}
	copy := newEngine()
	pluginCall(t, copy, command{Action: "open", Path: e.plugins.dir})
	loaded, _ := copy.plugins.find(cmd.ID)
	if loaded == nil || loaded.saved.Values["showOK"] != false || loaded.saved.Enabled {
		t.Fatal("change not persisted")
	}
	d.post(p, "plugin_configure", q, 200, &task)
	if task.Revision != result.Revision || task.State != "succeeded" {
		t.Fatal(task)
	}
	for _, bad := range []pluginChange{
		{Action: "enable"}, {Action: "remove"}, {Action: "settings"}, {Action: "up"},
		{Action: "settings", Values: map[string]any{"field": true}},
		{Action: "settings", Values: map[string]any{"alien": 0}},
		{Action: "disable", Scope: q.Scope},
	} {
		bad.PluginID, bad.Expected, bad.ID = cmd.ID, result.Revision, uid()
		d.post(p, "plugin_configure", bad, 400, nil)
	}
	q.Expected, q.ID, q.Values = result.Revision, uid(), map[string]any{"success": "1"}
	d.post(p, "plugin_configure", q, 200, nil)
	// A concurrent change in the local UI invalidates the queued operation.
	cmd.Action = "settings"
	cmd.Plugin.Values = map[string]any{"field": "other"}
	pluginCall(t, e, cmd)
	failed := d.runTask(p)
	if failed.Error != "revision_conflict" || failed.State != "failed" {
		t.Fatal(failed)
	}
	current, _ = e.plugins.find(cmd.ID)
	if current.saved.Values["field"] != "other" || current.saved.Values["success"] != "0" {
		t.Fatal("overwrote concurrent settings")
	}
}

func TestRemoteGuardLogBoundedAndNoPayload(t *testing.T) {
	d := startRemoteTest(t)
	p := d.pair("mcp")
	e := d.e
	e.switchMode(Config{Mode: "guard", Backend: "vpn"})
	defer e.switchMode(Config{Mode: "off"})
	add := func(i int) {
		x := liveRow(e, i)
		x.Path = "/not-part-of-guard-log"
		x.Request.URL = x.Path
		x.Hits = []Hit{{ID: uid(), Name: "example", Action: "allow"}}
		e.put(x)
	}
	for i := range 4 {
		add(i)
	}
	q := pageRequest{Limit: 2}
	var first, second guardPage
	raw := d.post(p, "guard_events", q, 200, &first)
	if strings.Contains(raw, "not-part-of-guard-log") || first.Next == "" || first.Items[0].At != 4 || first.Total != 4 || first.Incomplete {
		t.Fatal(raw)
	}
	add(4)
	q.Cursor = first.Next
	d.post(p, "guard_events", q, 200, &second)
	if second.Next != "" || second.Items[0].At != 2 || second.Items[1].At != 1 {
		t.Fatal(second)
	}
	for i := 5; i < 510; i++ {
		add(i)
	}
	d.post(p, "guard_events", q, 409, nil)
	var last guardPage
	d.post(p, "guard_events", "{}", 200, &last)
	if last.Total != 500 || !last.Incomplete || last.Evicted != 10 {
		t.Fatal(last.Total, last.Evicted)
	}
}

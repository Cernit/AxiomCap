package main

import (
	"encoding/base64"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
)

func (d *remoteTest) actionList(p testPeer) map[string]pluginAction {
	d.t.Helper()
	var page toolPage[pluginAction]
	d.post(p, "plugin_actions", "{}", 200, &page)
	m := map[string]pluginAction{}
	for _, a := range page.Items {
		m[a.Kind] = a
	}
	return m
}

func TestAnalysisPluginActionsAndDataIsolation(t *testing.T) {
	d := startRemoteTest(t)
	ex := analysisExamples(t)
	id := uid()
	rows := make([]Exchange, 3)
	for i, host := range []string{"one.test", "two.test", "one.test"} {
		rows[i] = Exchange{Summary: Summary{ID: uid(), Session: id, Host: host, At: int64(i + 10), Duration: 16, Method: "POST", Path: "/buy?q=hidden", Code: 200, Comment: "secret-note"},
			Request:  &Message{Method: "POST", URL: "https://" + host + "/buy?q=hidden", Headers: http.Header{"Authorization": {"secret-header"}}},
			Response: &Message{Code: 200, Body: []byte(`{"code":1001,"message":"demo"}`)}}
	}
	if err := d.e.importRows(d.root, rows, nil, nil); err != nil {
		t.Fatal(err)
	}
	web, ai := d.pair("web"), d.pair("mcp")
	d.allowTools(web, id)
	d.host(command{Op: "remoteApprove", ID: ai.id, IDs: []string{id}, AnalysisTools: analysisTools, QueryFields: []string{"targets"}, DetailFields: []string{"headers", "url", "bodies", "tags"}})
	d.post(web, "plugin_actions", "{}", 403, nil)
	for _, name := range []string{"json-tools", "business", "session-report", "mock"} {
		cmd := installTestPlugin(t, d.e, bundled(t, name))
		if name == "business" || name == "session-report" {
			settings := cmd
			settings.Action = "settings"
			settings.Plugin.Scope.Host = "one.test"
			pluginCall(t, d.e, settings)
		}
		pluginCall(t, d.e, cmd)
	}
	registry := filepath.Join(d.e.plugins.dir, "registry.json")
	before, err := os.ReadFile(registry)
	if err != nil {
		t.Fatal(err)
	}
	for _, p := range []testPeer{web, ai} {
		var caps remoteCapabilities
		d.post(p, "capabilities", "{}", 200, &caps)
		for _, op := range []string{"plugin_actions", "plugin_tool", "plugin_inspect", "plugin_session", "plugin_transform"} {
			if !slices.Contains(caps.Operations, op) {
				t.Fatal(op, caps)
			}
		}
		var page toolPage[pluginAction]
		raw := d.post(p, "plugin_actions", pageRequest{Limit: 1}, 200, &page)
		if page.Version != caps.PluginRevision || page.Next == "" || page.Total != 8 || len(page.Items) != 1 ||
			strings.Contains(raw, "one.test") || strings.Contains(raw, "settings") || strings.Contains(raw, "Storage") {
			t.Fatal(raw)
		}
		if p == web {
			d.post(ai, "plugin_actions", pageRequest{Limit: 1, Cursor: page.Next}, 409, nil)
		}
		actions := d.actionList(p)
		if a := actions["response"]; a.Ref != "" || a.Effect != "device" || a.Unavailable != "needs_device_action" {
			t.Fatal(a)
		}
		if a := actions["annotations"]; a.Ref != "" || a.Operation != "records_tags" {
			t.Fatal(a)
		}
		tool := actions["tools"]
		if len(tool.Fields) != 2 || tool.Effect != "isolated" || tool.Ref == "" {
			t.Fatal(tool)
		}
		q := pluginToolQuery{tool.Ref, ex.Params}
		var panel pluginReport
		d.post(p, "plugin_tool", q, 200, &panel)
		if len(panel.Sections) != 1 || panel.Sections[0].Title != "items.0.name" {
			t.Fatal(panel)
		}
		var text string
		if json.Unmarshal(panel.Sections[0].JSON, &text) != nil || text != ex.PluginText {
			t.Fatal(text)
		}
		if p == web {
			d.post(ai, "plugin_tool", q, 409, nil)
		}
		d.post(p, "plugin_tool", pluginToolQuery{tool.Ref, map[string]any{"bad": false}}, 400, nil)
		d.post(p, "plugin_tool", pluginToolQuery{tool.Ref, map[string]any{"path": 3}}, 400, nil)
		d.post(p, "plugin_tool", pluginToolQuery{tool.Ref, map[string]any{"path": strings.Repeat("a", 4097)}}, 400, nil)
		d.post(p, "plugin_tool", pluginToolQuery{actions["decoders"].Ref, nil}, 409, nil)
		codec := pluginBytesQuery{actions["encoders"].Ref, byteInput{new("eyJiIjoxLCJhIjoyfQ==")}}
		var transformed pluginReport
		d.post(p, "plugin_transform", codec, 200, &transformed)
		if transformed.Data == nil || *transformed.Data != base64.StdEncoding.EncodeToString([]byte("{\n  \"a\": 2,\n  \"b\": 1\n}")) {
			t.Fatal(transformed)
		}
		for _, source := range []string{workingSet, closedHistory} {
			base := sampleRef(t, d, id, source, 0)
			inspect := pluginRecordQuery{actions["inspectors"].Ref, base}
			var view pluginReport
			raw := d.post(p, "plugin_inspect", inspect, 200, &view)
			if view.Sample == nil || *view.Sample != base || len(view.Sections) != 1 || view.Sections[0].Title != "业务异常" || view.Sections[0].Text != "demo" ||
				strings.Contains(raw, "secret") || strings.Contains(raw, "hidden") {
				t.Fatal(raw)
			}
			inspect.Ref.RecordID = rows[1].ID
			d.post(p, "plugin_inspect", inspect, 400, nil)
			inspect.Ref.SessionID = uid()
			d.post(p, "plugin_inspect", inspect, 404, nil)
			session := pluginSessionQuery{pluginToolQuery{actions["analyzers"].Ref, nil}, base.Ref.InstanceID, id, source, base.Version}
			var report pluginReport
			raw = d.post(p, "plugin_session", session, 200, &report)
			if report.Session == nil || report.Session.Total != 3 || report.Session.Count != 2 || len(report.Sections) != 1 ||
				!slices.Equal(report.Sections[0].Rows[1], []string{"one.test", "2", "0", "16 ms"}) || strings.Contains(raw, "two.test") {
				t.Fatal(raw)
			}
			session.Ref = actions["exporters"].Ref
			var export pluginReport
			d.post(p, "plugin_session", session, 200, &export)
			if export.Extension != "md" || export.Text == nil || !strings.Contains(*export.Text, "one.test") || strings.Contains(*export.Text, "two.test") {
				t.Fatal(export)
			}
			session.Version = "old"
			d.post(p, "plugin_session", session, 409, nil)
			session.Instance = uid()
			d.post(p, "plugin_session", session, 404, nil)
		}
	}
	after, err := os.ReadFile(registry)
	if err != nil || string(before) != string(after) {
		t.Fatal("preview persisted plugin state", err)
	}
}

const actionManifest = `{"id":"test.tools.actions","version":"1.0.0","name":"Actions","apiVersion":1,
	"permissions":["storage","session.storage","response.body.read","request.url.read","request.headers.read"],
	"contributes":{"tools":[{"id":"run"}],"inspectors":[{"id":"inspect"}],"annotations":[{"id":"tag"}]}}`
const actionJS = `axiom.registerTool("run", () => {
	const old=axiom.storage.get("k") || "empty";
	axiom.storage.set("k", "private");
	return {sections:[{text:old}]};
});
axiom.registerInspector("inspect", ctx=>({sections:[{text:ctx.response.body}]}));
axiom.registerAnnotation("tag", () => ({text:"live"}));`

func TestAnalysisPluginInvalidationAndGrants(t *testing.T) {
	d := startRemoteTest(t)
	id := importShop(t, d.e, d.root)
	web, ai := d.pair("web"), d.pair("mcp")
	d.allowTools(web, id)
	d.host(command{Op: "remoteApprove", ID: ai.id, IDs: []string{id}, QueryFields: queryFields,
		DetailFields: []string{"headers", "url"}, AnalysisTools: []string{"plugin_actions", "plugin_inspect"}})
	state := func() remoteCapabilities {
		var caps remoteCapabilities
		d.post(web, "capabilities", "{}", 200, &caps)
		return caps
	}
	initial := state()
	cmd := installTestPlugin(t, d.e, pluginZip(t, "manifest.json", actionManifest, "main.js", actionJS))
	if len(d.actionList(web)) != 0 || state().PluginRevision == initial.PluginRevision {
		t.Fatal("installed disabled contribution became runnable")
	}
	pluginCall(t, d.e, cmd)
	partial := d.actionList(ai)
	if a := partial["inspectors"]; a.Ref != "" || a.Unavailable != "forbidden" || !slices.Equal(a.RequiredFields, []string{"url", "headers", "bodies"}) {
		t.Fatal("partial inspector grant", a)
	}
	if partial["tools"].Ref != "" || partial["annotations"].Ref != "" || partial["annotations"].Unavailable != "forbidden" {
		t.Fatal(partial)
	}
	full := d.actionList(web)
	d.post(ai, "plugin_inspect", pluginRecordQuery{full["inspectors"].Ref, sampleRef(t, d, id, workingSet, 0)}, 409, nil)
	// Simulate a phone UI tool invocation. It can read/write private state.
	local := cmd
	local.Action, local.Plugin.Kind, local.Plugin.Key = "run", "tools", "run"
	local.Plugin.Activation = d.e.plugins.list[0].activation
	if !strings.Contains(pluginCall(t, d.e, local), "empty") {
		t.Fatal("local store not initialized")
	}
	previous := full["tools"].Ref
	actions := d.actionList(web)
	tool := pluginToolQuery{actions["tools"].Ref, nil}
	d.post(web, "plugin_tool", pluginToolQuery{previous, nil}, 409, nil)
	for range 2 {
		var panel pluginReport
		d.post(web, "plugin_tool", tool, 200, &panel)
		if panel.Sections[0].Text != "empty" {
			t.Fatal("exposed private storage")
		}
	}
	if p, _ := d.e.plugins.find(cmd.ID); string(p.saved.Storage) != `{"k":"private"}` {
		t.Fatal("remote wrote to local storage")
	}
	// Disabling after discovery invalidates both actions and tags. The same
	// digest and even a rollback must not resurrect an earlier reference.
	before := state()
	base := extensionInput(t, d.e.localReader(d.root), id, workingSet)
	var tagPage extensionPage
	d.post(web, "records_tags", base, 200, &tagPage)
	if tagPage.Tags.Tagged.Count != 6 {
		t.Fatal(tagPage.Tags)
	}
	var page toolPage[pluginAction]
	d.post(web, "plugin_actions", pageRequest{Limit: 1}, 200, &page)
	cmd.Action = "disable"
	pluginCall(t, d.e, cmd)
	after := state()
	if before.PluginRevision == after.PluginRevision || before.TagRevision == after.TagRevision || len(d.e.plugins.tags) != 0 ||
		slices.Contains(after.Operations, "plugin_tool") || len(d.actionList(web)) != 0 {
		t.Fatal("old capability after disable", after)
	}
	d.post(web, "plugin_actions", pageRequest{Limit: 1, Cursor: page.Next}, 409, nil)
	d.post(web, "plugin_tool", tool, 409, nil)
	cmd.Action = "enable"
	pluginCall(t, d.e, cmd)
	if _, err := d.e.pluginCommand(local); err != errPluginChanged {
		t.Fatal("old phone action survived disable and re-enable", err)
	}
	d.post(web, "plugin_tool", tool, 409, nil)
	tool.Ref = d.actionList(web)["tools"].Ref
	cmd.Action = "settings"
	pluginCall(t, d.e, cmd)
	d.post(web, "plugin_tool", tool, 409, nil)
	cmd.Action = "enable"
	pluginCall(t, d.e, cmd)
	tool.Ref = d.actionList(web)["tools"].Ref
	update := installTestPlugin(t, d.e, pluginZip(t, "manifest.json", strings.Replace(actionManifest, "1.0.0", "2.0.0", 1), "main.js", actionJS))
	pluginCall(t, d.e, update)
	d.post(web, "plugin_tool", tool, 409, nil)
	newAction := d.actionList(web)["tools"]
	if newAction.Version != "2.0.0" || newAction.Ref == tool.Ref {
		t.Fatal(newAction)
	}
	update.Action = "rollback"
	pluginCall(t, d.e, update)
	pluginCall(t, d.e, cmd)
	d.post(web, "plugin_tool", tool, 409, nil)
	d.post(web, "plugin_tool", pluginToolQuery{newAction.Ref, nil}, 409, nil)
	tool.Ref = d.actionList(web)["tools"].Ref
	d.host(command{Op: "remoteRevoke", ID: web.id})
	d.post(web, "plugin_tool", tool, 401, nil)
	again := d.pair("web")
	d.allowTools(again, id)
	d.post(again, "plugin_tool", tool, 409, nil)
	tool.Ref = d.actionList(again)["tools"].Ref
	cmd.Action = "remove"
	pluginCall(t, d.e, cmd)
	d.post(again, "plugin_tool", tool, 409, nil)
	if !reflect.DeepEqual(d.actionList(again), map[string]pluginAction{}) {
		t.Fatal("removed plugin remains discoverable")
	}
}

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestAnalysisRetainedOriginals(t *testing.T) {
	d := startRemoteTest(t)
	x := Exchange{Summary: Summary{ID: uid(), Session: uid(), Code: 200, Host: "partial.test", Method: "GET", Path: "/items"},
		Request:  &Message{URL: "https://partial.test/items", Method: "GET"},
		Response: &Message{Code: 200, Headers: http.Header{"Content-Type": {"text/plain"}}, Body: []byte("part"), Size: 99}}
	d.e.put(x)
	manifest := `{"id":"test.preview.partial","apiVersion":1,"version":"1.0.0","name":"preview","permissions":["response.body.read"],
        "contributes":{"inspectors":[{"id":"response"}]}}`
	source := `axiom.registerInspector("response", ({response:r})=>({sections:[{
        text:r.partial && r.body == null && r.bodyBase64 == null ? "partial" : "exposed"
    }]}));`
	pluginCall(t, d.e, installTestPlugin(t, d.e, pluginZip(t, "manifest.json", manifest, "main.js", source)))
	p := d.pair("mcp")
	d.allowTools(p, x.Session)
	ref := sampleRef(t, d, x.Session, workingSet, 0)
	var report pluginReport
	d.post(p, "plugin_inspect", pluginRecordQuery{d.actionList(p)["inspectors"].Ref, ref}, 200, &report)
	if !report.Incomplete || len(report.Sections) != 1 || report.Sections[0].Text != "partial" {
		t.Fatal(report)
	}
	var result draftResult
	draft := scriptDraft{Stage: "response", Source: "response.status = 201"}
	d.post(p, "scripts_test", scriptTest{ref, scriptCheck{draft}}, 200, &result)
	if !result.Incomplete || result.Notice == "" || result.Preview != nil {
		t.Fatal(result)
	}
	s, _ := draft.script()
	if _, err := d.e.testScript(s, x.ID); err == nil {
		t.Fatal("Android accepted a truncated sample")
	}
	if x.Response.Partial {
		t.Fatal("modified the original response")
	}
}

func TestAnalysisSessionRejectsOversizeArchive(t *testing.T) {
	for _, tc := range []struct {
		name string
		n    int
		body []byte
	}{
		{"rows", rowLimit + 1, nil},
		{"payload", historyReadBytes/bodyLimit + 1, bytes.Repeat([]byte("a"), bodyLimit)},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c, rows := readArchive(t, tc.n, tc.body)
			id := rows[0].Session
			list := mustRecords(t, c, recordsQuery{SessionID: id, Source: closedHistory})
			q := pluginSessionQuery{Instance: c.e.reads.instance, Session: id, Source: closedHistory, Version: list.Version}
			if _, err := c.pluginHistory(t.Context(), q, func(Exchange) {}); err != errReadScope || len(c.e.rows) != 0 {
				t.Fatal("expected unsupported_scope without loading a working set", err)
			}
		})
	}
}

func TestAnalysisOutputAndVMQuota(t *testing.T) {
	d := startRemoteTest(t)
	id := importShop(t, d.e, d.root)
	manifest := `{"id":"test.output.limits","version":"1.0.0","name":"limits","apiVersion":1,
        "permissions":["session.read"],"contributes":{"exporters":[{"id":"large"}],"tools":[{"id":"slow"}]}}`
	code := `axiom.registerExporter("large", () => "<".repeat(200000));
           axiom.registerTool("slow", () => { for (;;) {} });`
	pluginCall(t, d.e, installTestPlugin(t, d.e, pluginZip(t, "manifest.json", manifest, "main.js", code)))
	p := d.pair("web")
	d.allowTools(p, id)
	a := d.actionList(p)
	ref := sampleRef(t, d, id, workingSet, 0)
	q := pluginSessionQuery{pluginToolQuery{a["exporters"].Ref, nil}, ref.Ref.InstanceID, id, workingSet, ref.Version}
	if got := d.post(p, "plugin_session", q, 422, nil); strings.TrimSpace(got) != `{"error":"output_limit"}` {
		t.Fatal("an escaped response must be refused, not truncated", len(got))
	}
	var report pluginReport
	d.post(p, "plugin_tool", pluginToolQuery{a["tools"].Ref, nil}, 200, &report)
	if report.Notice != errScriptTimeout.Error() || len(pluginSlots) != 0 || len(d.e.reads.slots) != 0 {
		t.Fatal(report)
	}

	for range cap(d.e.reads.slots) {
		if err := d.e.reads.acquire(t.Context()); err != nil {
			t.Fatal(err)
		}
		defer d.e.reads.release()
	}
	d.post(p, "scripts_check", scriptCheck{analysisExamples(t).Script}, 429, nil)
	d.post(p, "capabilities", "{}", 200, nil)
}

func TestAnalysisWaitingVMRevoked(t *testing.T) {
	d := startRemoteTest(t)
	p := d.pair("web")
	d.host(command{Op: "remoteApprove", ID: p.id, AnalysisTools: []string{"plugin_actions", "plugin_tool", "scripts_check"}})
	cmd := installTestPlugin(t, d.e, pluginZip(t, "manifest.json", actionManifest, "main.js", actionJS))
	pluginCall(t, d.e, cmd)
	actions := d.actionList(p)
	d.e.remote.mu.Lock()
	peer := d.e.remote.current.peers[p.role]
	d.e.remote.mu.Unlock()
	// A caller that resolved an action before disable must recheck it after
	// obtaining a slot, even if the same package has already been re-enabled.
	stale, err := peer.reader.selectAction("plugin_tool", actions["tools"].Ref)
	if err != nil {
		t.Fatal(err)
	}
	cmd.Action = "disable"
	pluginCall(t, d.e, cmd)
	cmd.Action = "enable"
	pluginCall(t, d.e, cmd)
	if _, err = peer.reader.invokeAction(t.Context(), stale, map[string]any{}, nil); err != errReadRevision {
		t.Fatal(err)
	}
	current := d.actionList(p)["tools"].Ref
	for range cap(pluginSlots) {
		pluginSlots <- struct{}{}
		defer func() { <-pluginSlots }()
	}
	done := make(chan error, 2)
	for name, input := range map[string]any{
		"plugin_tool": pluginToolQuery{current, nil}, "scripts_check": scriptCheck{analysisExamples(t).Script},
	} {
		raw, _ := json.Marshal(input)
		go func() {
			_, err := peer.remoteOperation(peer.ctx, "/v1/"+name, raw)
			done <- err
		}()
	}
	deadline := time.After(2 * time.Second)
	for len(d.e.reads.slots) != 2 {
		select {
		case <-deadline:
			t.Fatal("offline tools did not acquire both read slots")
		case err := <-done:
			t.Fatal("unexpected result", err)
		case <-time.After(time.Millisecond):
		}
	}
	if len(scriptSlots) != 0 {
		t.Fatal("offline work occupied a live rewrite slot")
	}
	d.host(command{Op: "remoteRevoke", ID: p.id})
	for range 2 {
		select {
		case err := <-done:
			if err != context.Canceled {
				t.Fatal(err)
			}
		case <-deadline:
			t.Fatal("revoke did not cancel queued work")
		}
	}
	if len(d.e.reads.slots) != 0 {
		t.Fatal("retained a read slot after revocation")
	}
}

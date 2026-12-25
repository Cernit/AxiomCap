package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"os"
	"reflect"
	"slices"
	"strings"
	"testing"
)

type toolExamples struct {
	Transform   transformQuery
	Transformed byteResult
	Smart       smartQuery
	Decoded     byteResult
	Rule        ruleDraft
	Script      scriptDraft
	Log         string
	Proto       struct {
		Type, Method, Request string
		Response              []string
	}
	Params     map[string]any
	PluginText string
}

func analysisExamples(t *testing.T) toolExamples {
	t.Helper()
	raw, err := os.ReadFile("../tools/fixtures/core/analysis-tools.json")
	var examples toolExamples
	if err != nil || !decodeRequest(raw, &examples, 8192) {
		t.Fatal("invalid shared analysis fixture", err)
	}
	return examples
}

func (d *remoteTest) allowTools(peer testPeer, sessions ...string) {
	d.t.Helper()
	d.host(command{Op: "remoteApprove", ID: peer.id, IDs: sessions,
		QueryFields: queryFields, DetailFields: detailFields, AnalysisTools: analysisTools})
}

// Exercise the same boundary the Android bridge calls, including its wire
// result shape (some tools already serialize while enforcing the byte cap).
func (d *remoteTest) localTool(op string, q, result any) {
	d.t.Helper()
	input, err := json.Marshal(q)
	if err != nil {
		d.t.Fatal(err)
	}
	out, err := d.e.execute(command{Op: op, Read: input, Path: d.root}, nil)
	if err != nil {
		d.t.Fatal(op, err)
	}
	raw, err := json.Marshal(out)
	if err != nil || json.Unmarshal(raw, result) != nil {
		d.t.Fatal(op, "invalid JNI payload", err)
	}
}

func TestAnalysisToolGrantIsolation(t *testing.T) {
	d := startRemoteTest(t)
	session := importShop(t, d.e, d.root)
	web, ai := d.pair("web"), d.pair("mcp")
	for _, actions := range [][]string{
		{"unknown"}, {"bytes_transform", "bytes_transform"}, {"plugin_tool"}, {"plugin_session"},
		{"records_protobuf"}, {"scripts_test"}, {"plugin_actions", "plugin_inspect"},
	} {
		_, err := d.e.remoteCommand(command{Op: "remoteApprove", ID: web.id, IDs: []string{session}, AnalysisTools: actions})
		if err != errReadInvalid {
			t.Fatal(actions, err)
		}
	}
	d.host(command{Op: "remoteApprove", ID: web.id, IDs: []string{session}, DetailFields: detailFields, QueryFields: queryFields,
		Mutations: []string{"schema_list"}, ConfigAccess: "edit", ConfigDomains: []string{"rules", "extensions"}})
	var caps remoteCapabilities
	d.post(web, "capabilities", "{}", 200, &caps)
	// Content + query + management grants do not imply analysis execution.
	for _, op := range append(slices.Clone(analysisTools), "protobuf_types") {
		if slices.Contains(caps.Operations, op) || caps.PluginRevision != "" {
			t.Fatal(op, caps)
		}
		d.post(web, op, "{}", 403, nil)
	}
	for _, op := range []string{"transform", "smartDecode", "protoDecode", "checkScript", "testScript", "workspaceRulePreview", "plugin"} {
		d.post(web, op, "{}", 404, nil)
	}
	d.host(command{Op: "remoteApprove", ID: ai.id, AnalysisTools: []string{"bytes_smart_decode", "scripts_check"}})
	var page sessionPage
	d.post(ai, "sessions_list", "{}", 200, &page)
	if len(page.Items) != 0 {
		t.Fatal("standalone grant can read history")
	}
	d.post(ai, "bytes_transform", "{}", 403, nil)
	d.post(ai, "scripts_test", "{}", 403, nil)
	d.post(ai, "scripts_check", scriptCheck{analysisExamples(t).Script}, 200, nil)
	d.host(command{Op: "remoteRevoke", ID: ai.id})
	for _, op := range append(slices.Clone(analysisTools), "protobuf_types") {
		d.post(ai, op, "{}", 401, nil)
	}
	d.post(web, "capabilities", "{}", 200, nil)
}

func TestAnalysisBytesJNIAndHTTP(t *testing.T) {
	d := startRemoteTest(t)
	ex := analysisExamples(t)
	web, ai := d.pair("web"), d.pair("mcp")
	for _, peer := range []testPeer{web, ai} {
		d.host(command{Op: "remoteApprove", ID: peer.id, AnalysisTools: []string{"bytes_transform", "bytes_smart_decode"}})
	}
	for _, tc := range []struct {
		op   string
		q    any
		want byteResult
	}{
		{"bytes_transform", ex.Transform, ex.Transformed}, {"bytes_smart_decode", ex.Smart, ex.Decoded},
	} {
		var got byteResult
		d.localTool(tc.op, tc.q, &got)
		if !reflect.DeepEqual(got, tc.want) {
			t.Fatal(got)
		}
		for _, peer := range []testPeer{web, ai} {
			var remote byteResult
			d.post(peer, tc.op, tc.q, 200, &remote)
			if !reflect.DeepEqual(remote, got) {
				t.Fatal(tc.op, remote)
			}
		}
	}
	for _, bad := range []string{`{}`, `{"action":"hex.encode"}`, `{"action":"hex.encode","data":[255]}`,
		`{"action":"hex.encode","data":"AQ==","DATA":"Ag=="}`, `{"action":"hex.encode","data":"AQ==\n"}`,
		`{"action":"url.decode","data":null}`, `{"action":"hex.encode","data":"AB=="}`,
		`{"action":"plugin","data":"QQ=="}`, `{"action":"gzip.encode","data":"","path":"/"}`} {
		d.post(web, "bytes_transform", bad, 400, nil)
	}
	for _, steps := range []int{-1, 0, 7} {
		q := ex.Smart
		q.MaxSteps = steps
		d.post(web, "bytes_smart_decode", q, 400, nil)
	}
	for _, tc := range []struct {
		action       string
		size, status int
		ok           bool
	}{
		{"base64.encode", 0, 200, true}, {"sha256", decodedLimit, 200, true}, {"hex.encode", decodedLimit / 2, 200, true},
		{"hex.encode", decodedLimit/2 + 1, 200, false}, {"hex.decode", 3, 200, false}, {"sha256", decodedLimit + 1, 400, false},
	} {
		raw := bytes.Repeat([]byte{0xff}, tc.size)
		q := transformQuery{byteInput{new(base64.StdEncoding.EncodeToString(raw))}, tc.action}
		var result byteResult
		d.post(ai, "bytes_transform", q, tc.status, &result)
		if tc.ok {
			want, err := transform(tc.action, raw)
			if err != nil || len(result.Steps) != 1 || result.Steps[0] != newByteStep(tc.action, want) {
				t.Fatal(tc, err)
			}
		} else if tc.status == 200 && (len(result.Steps) != 0 || result.Notice == "") {
			t.Fatal("failure reported as empty success")
		}
	}
	ex.Smart.MaxSteps = 1
	var result byteResult
	d.post(web, "bytes_smart_decode", ex.Smart, 200, &result)
	if !slices.Equal(result.Steps, ex.Decoded.Steps[:1]) {
		t.Fatal(result)
	}
	d.post(web, "bytes_smart_decode", `{"data":"e30=","maxSteps":6}`, 200, &result)
	if len(result.Steps) != 0 || result.Notice == "" {
		t.Fatal(result)
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := d.e.localReader(d.root).analysisTool(ctx, "bytes_transform", nil); err != context.Canceled {
		t.Fatal("cancelled task reserved a slot", err)
	}
}

func sampleRef(t *testing.T, d *remoteTest, id, source string, index int) recordLookup {
	t.Helper()
	page := mustRecords(t, d.e.localReader(d.root), recordsQuery{SessionID: id, Source: source})
	return recordLookup{page.Items[index].Ref, source, page.Version}
}

func TestAnalysisRuleAndScriptSamples(t *testing.T) {
	d := startRemoteTest(t)
	ex := analysisExamples(t)
	session, other := importShop(t, d.e, d.root), importShop(t, d.e, d.root)
	web, ai := d.pair("web"), d.pair("mcp")
	d.allowTools(web, session)
	d.allowTools(ai, session)
	before := d.e.snapshot(0)
	for _, source := range []string{workingSet, closedHistory} {
		q := sampleRef(t, d, session, source, 3)
		r := ruleQuery{q, ex.Rule}
		s := scriptTest{q, scriptCheck{ex.Script}}
		var local ruleResult
		d.localTool("rules_preview", r, &local)
		var test draftResult
		d.localTool("scripts_test", s, &test)
		if local.Result != "match" || test.Preview == nil || test.Preview.Log != ex.Log {
			t.Fatal(local, test)
		}
		for _, peer := range []testPeer{web, ai} {
			var result ruleResult
			d.post(peer, "rules_preview", r, 200, &result)
			if result != local {
				t.Fatal(result, local)
			}
			withHeader := r
			withHeader.Rule.Header = "Accept: application/json"
			d.post(peer, "rules_preview", withHeader, 200, &result)
			if result.Result != "match" {
				t.Fatal(result)
			}
			withHeader.Rule.Header = "Accept: text/html"
			d.post(peer, "rules_preview", withHeader, 200, &result)
			if result.Result != "miss" {
				t.Fatal(result)
			}
			var check checkResult
			d.post(peer, "scripts_check", s.scriptCheck, 200, &check)
			if !check.Valid || check.Notice != "" {
				t.Fatal(check)
			}
			var trial draftResult
			d.post(peer, "scripts_test", s, 200, &trial)
			p := trial.Preview
			if p == nil || !p.Matches || !p.Changed || p.Before.Status != 503 || p.After.Status != 202 ||
				p.After.Body == nil || *p.After.Body != "preview" || trial.recordLookup != q {
				t.Fatal(trial)
			}
			p.DurationMs = test.Preview.DurationMs
			if !reflect.DeepEqual(p, test.Preview) {
				t.Fatal("cross-client dry run disagreed")
			}
			wrong := sampleRef(t, d, other, source, 3)
			for _, tc := range []struct {
				ref    recordLookup
				status int
			}{
				{wrong, 404}, {recordLookup{q.Ref, source, ""}, 400}, {recordLookup{q.Ref, source, "stale"}, 409},
				{recordLookup{recordRef{uid(), session, q.Ref.RecordID}, source, q.Version}, 404},
				{recordLookup{recordRef{q.Ref.InstanceID, session, wrong.Ref.RecordID}, source, q.Version}, 404},
			} {
				d.post(peer, "rules_preview", ruleQuery{tc.ref, ex.Rule}, tc.status, nil)
				d.post(peer, "scripts_test", scriptTest{tc.ref, s.scriptCheck}, tc.status, nil)
			}
		}
	}
	for _, code := range []string{"const =", "throw new Error('not executed')"} {
		var check checkResult
		d.post(ai, "scripts_check", scriptCheck{scriptDraft{Stage: "request", Source: code}}, 200, &check)
		if check.Valid != strings.HasPrefix(code, "throw") || check.Valid == (check.Notice != "") {
			t.Fatal(check)
		}
	}
	for _, code := range []string{"", strings.Repeat("x", scriptSourceLimit+1), "\x00"} {
		d.post(web, "scripts_check", scriptCheck{scriptDraft{Stage: "request", Source: code}}, 400, nil)
	}
	q := sampleRef(t, d, session, workingSet, 3)
	for _, code := range []string{"while (true) {}", `response.headers["Set-Cookie"]="x"`, "response.body='x'.repeat(70000)"} {
		var trial draftResult
		d.post(web, "scripts_test", scriptTest{q, scriptCheck{scriptDraft{Stage: "response", Source: code}}}, 200, &trial)
		if trial.Preview != nil || trial.Notice == "" {
			t.Fatal(trial)
		}
	}
	if !reflect.DeepEqual(before, d.e.snapshot(0)) || d.e.workspace.domains != nil || len(d.e.pending) > 0 {
		t.Fatal("preview changed live, archived or saved state")
	}
}

func TestAnalysisPreviewFieldPermissionsAndUnknown(t *testing.T) {
	d := startRemoteTest(t)
	id := uid()
	x := Exchange{Summary: Summary{Session: id, ID: uid(), Path: "/x", Method: "GET", Host: "api.test"},
		Request: &Message{URL: "https://api.test/x", Method: "GET"}}
	d.e.put(x)
	web, ai := d.pair("web"), d.pair("mcp")
	d.host(command{Op: "remoteApprove", ID: web.id, IDs: []string{id}, AnalysisTools: []string{"rules_preview"}})
	d.allowTools(ai, id)
	q := sampleRef(t, d, id, workingSet, 0)
	for _, rule := range []ruleDraft{
		{Action: "request", Header: "X-ID"}, {Action: "request", App: "example"}, {Action: "request", IP: "10.0.0.1"},
	} {
		d.post(web, "rules_preview", ruleQuery{q, rule}, 403, nil)
		var result ruleResult
		d.post(ai, "rules_preview", ruleQuery{q, rule}, 200, &result)
		if result.Result != "unknown" {
			t.Fatal(rule, result)
		}
	}
	d.post(web, "rules_preview", ruleQuery{q, ruleDraft{Action: "request", Method: "GET"}}, 200, nil)
	for _, code := range []int{0, 99, 600, 900} {
		d.post(web, "rules_preview", ruleQuery{q, ruleDraft{Action: "response", Code: &code}}, 400, nil)
	}
	for _, op := range []string{"scripts_test", "rules_preview", "scripts_check"} {
		d.post(ai, op, `{"Original":{},"FD":3,"script":{"source":"1","stage":"response"}}`, 400, nil)
	}
	x.Request = &Message{URL: "https://api.test/x", Method: "GET", Headers: http.Header{"Cookie": {"SECRET"}, "Authorization": {"SECRET"}}}
	d.e.put(x)
	q = sampleRef(t, d, id, workingSet, 0)
	var trial draftResult
	raw := d.post(ai, "scripts_test", scriptTest{q, scriptCheck{scriptDraft{Stage: "request", Source: "console.log(request.headers)"}}}, 200, &trial)
	if trial.Preview == nil || trial.Preview.Log != "{}" || strings.Contains(raw, "SECRET") {
		t.Fatal("protected header disclosed")
	}
}

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"

	"dev.axiomcap/remote"
	"dev.axiomcap/remote/contracttest"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func connectTestClient(t *testing.T, p *phone) *mcp.ClientSession {
	t.Helper()
	return connectTestProfile(t, p, fullProfile)
}

func connectTestProfile(t *testing.T, p *phone, profile toolProfile) *mcp.ClientSession {
	t.Helper()
	ctx := t.Context()
	a, b := mcp.NewInMemoryTransports()
	s, err := server(p, profile).Connect(ctx, a, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	client := mcp.NewClient(&mcp.Implementation{Name: "test", Version: "1"}, nil)
	c, err := client.Connect(ctx, b, nil)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	return c
}

func TestSelectedDeviceAndReadThroughMCP(t *testing.T) {
	const credential = "private-credential"
	online := pinnedTestPhone(t, func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "POST" || r.Header.Get("Content-Type") != "application/json" || r.Header.Get("Origin") != "" {
			t.Error("bad request")
		}
		body, _ := io.ReadAll(r.Body)
		if r.URL.Path == "/v1/pair" || r.Header.Get("Authorization") != "" {
			t.Error("MCP must use the paired transport")
		}
		if mutationStub(t, r.URL.Path, body, w) {
			return
		}
		switch r.URL.Path {
		case "/v1/records_list":
			if strings.Contains(string(body), `"host":"test.local"`) {
				io.WriteString(w, `{"version":"v","items":[],"matched":0}`)
				return
			}
			if !strings.Contains(string(body), `"limit":1`) || !strings.Contains(string(body), `"cursor":"page2"`) ||
				!strings.Contains(string(body), `"upstreamCode":503`) || !strings.Contains(string(body), `"isFailure":false`) {
				t.Errorf("dropped selector: %s", body)
			}
			for _, part := range []string{`"order":"duration"`, `"nowMs":123456`, `"exactHost":true`, `"protocols":["HTTP/2"]`, `"negative":true`, `"scope":"responseBody"`} {
				if !strings.Contains(string(body), part) {
					t.Errorf("dropped %s in %s", part, body)
				}
			}
			io.WriteString(w, `{"version":"v","items":[{"ref":{"instanceId":"i","sessionId":"s","recordId":"r"},"upstreamCode":503}]}`)
		case "/v1/records_analyze":
			for _, want := range []string{`"ref":{"instanceId":"i","sessionId":"s","recordId":"r"}`, `"sessionId":"s"`, `"version":"v"`, `"isFailure":false`, `"host":"test.local"`, `"limit":2`, `"cursor":"scan"`} {
				if !strings.Contains(string(body), want) {
					t.Errorf("analysis dropped %s: %s", want, body)
				}
			}
			io.WriteString(w, `{"report":{"latency":{"p95Ms":910}}}`)
		case "/v1/records_messages", "/v1/records_checks", "/v1/records_tags":
			if !strings.Contains(string(body), `"version":"v"`) || !strings.Contains(string(body), `"host":"test.local"`) {
				t.Errorf("lost host: %s", body)
			}
			if r.URL.Path == "/v1/records_tags" && (!strings.Contains(string(body), `"tagged":false`) || !strings.Contains(string(body), `"negative":true`)) {
				t.Errorf("lost exclusion: %s", body)
			}
			io.WriteString(w, `{"scanComplete":true}`)
		case "/v1/records_get":
			w.WriteHeader(401)
			io.WriteString(w, `{"error":"unauthorized","debug":"private-credential"}`)
		case "/v1/records_inspect", "/v1/records_compare":
			parts := []string{`"version":"v"`, `"source":"closedHistory"`, `"direction":"response"`, `"part":"body"`, `"limit":2`, `"cursor":"more"`}
			if r.URL.Path == "/v1/records_inspect" {
				parts = append(parts, `"ref":{"instanceId":"i","sessionId":"s","recordId":"a"}`, `"actual":true`)
			} else {
				parts = append(parts, `"left":{"instanceId":"i","sessionId":"s","recordId":"a"}`, `"right":{"instanceId":"i","sessionId":"s","recordId":"b"}`,
					`"rightActual":true`, `"leftActual":true`, `"onlyChanged":true`)
			}
			for _, want := range parts {
				if !strings.Contains(string(body), want) {
					t.Errorf("missing %s in %s", want, body)
				}
			}
			io.WriteString(w, `{"durationDeltaMs":-656,"fields":[{"name":"id#2","a":null,"b":"99999999999999999999"}]}`)
		case "/v1/capture_mark", "/v1/capture_pause", "/v1/capture_resume", "/v1/capture_start", "/v1/capture_stop", "/v1/operations_get":
			if !strings.Contains(string(body), `"operationId":"0123456789abcdef"`) {
				t.Error("missing operation ID")
			}
			if r.URL.Path == "/v1/capture_stop" {
				w.WriteHeader(409)
				io.WriteString(w, `{"error":"stale_session"}`)
				return
			}
			io.WriteString(w, `{"operationId":"0123456789abcdef","state":"pending"}`)
		case "/v1/config_get", "/v1/config_preview", "/v1/config_apply":
			if r.URL.Path == "/v1/config_preview" && !strings.Contains(string(body), `"domain"`) && (!strings.Contains(string(body), `"groups":[]`) || !strings.Contains(string(body), `"packages":[]`)) {
				t.Error("empty collection dropped")
			}
			io.WriteString(w, `{"savedRevision":"123456789012345678901234","change":{"state":"pending"}}`)
		case "/v1/capabilities":
			http.Redirect(w, r, "/other", 307)
		default:
			t.Errorf("unexpected request: %s", r.URL.Path)
		}
	})
	ctx := t.Context()
	var connected atomic.Bool
	c := connectTestClient(t, &phone{request: func(ctx context.Context, method, path string, body []byte) (*http.Response, error) {
		if !connected.Load() {
			return nil, errPair
		}
		return online.request(ctx, method, path, body)
	}})
	list, err := c.ListTools(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	if info := c.InitializeResult().ServerInfo; info.Name != "axiomcap-mcp" || info.Version != executableVersion {
		t.Fatal(info)
	}
	names := make([]string, 0, len(list.Tools))
	for _, tool := range list.Tools {
		if tool.Name != "server_info" && tool.Name != "records_body_export" { // Desktop tools have no dedicated phone route.
			names = append(names, tool.Name)
		}
	}
	contracttest.Operations(t, "../../docs/design/remote-v1.yaml", names)
	call := func(name, args, want string, failed bool) {
		t.Helper()
		r, err := c.CallTool(ctx, &mcp.CallToolParams{Name: name, Arguments: json.RawMessage(args)})
		if err != nil {
			t.Fatal(err)
		}
		b, err := json.Marshal(r)
		if err != nil || r.IsError != failed || !strings.Contains(string(b), want) || strings.Contains(string(b), credential) || !failed && r.StructuredContent == nil {
			t.Fatalf("unexpected %s result, failure=%t, structured=%t", name, r.IsError, r.StructuredContent != nil)
		}
	}
	call("sessions_list", "{}", "pair_required", true)
	checkAnalysisInputs(t, call)
	// Optional fields must be omitted. The SDK must reject explicit nulls
	// and retired filter fields instead of silently widening a query.
	for _, filter := range []string{
		`null`, `{"scope":null}`, `{"scope":[]}`, `{"scope":[{"address":"example.test"}]}`,
		`{"methods":null}`, `{"isFailure":null}`, `{"text":null}`, `{"site":null}`,
	} {
		call("records_list", `{"sessionId":"s","source":"workingSet","filter":`+filter+`}`, "validating", true)
	}
	call("records_analyze", `{"sessionId":"s","source":"closedHistory","ref":null}`, "validating", true)
	call("records_analyze", `{"sessionId":"s","source":"closedHistory","filter":{"scope":null}}`, "validating", true)
	for _, tool := range list.Tools {
		if tool.Name == "pair" || tool.Name == "unpair" {
			t.Fatal(tool.Name)
		}
	}
	connected.Store(true)
	checkMutationTools(t, list.Tools, call)
	for _, tool := range list.Tools {
		if (captureWrite(tool.Name) || tool.Name == "config_apply" || tool.Name == "config_preview") && tool.Annotations != nil && tool.Annotations.ReadOnlyHint {
			t.Fatal("write marked as read", tool.Name)
		}
	}
	const rev = `"expectedRevision":"123456789012345678901234"`
	call("config_get", "{}", "savedRevision", false)
	call("config_get", `{"domain":"extensions"}`, "savedRevision", false)
	call("config_get", `{"domain":"unknown"}`, "validating", true)
	for _, change := range []string{
		`"domain":"backend","patch":{"backend":"ecapture"}`,
		`"domain":"https","patch":{"httpsPolicy":{"Bypass":true,"Only":[],"Exclude":[]}}`,
		`"domain":"https","patch":{"httpsPolicy":{"Bypass":false,"AutoBypass":false,"Only":[],"Exclude":[]}}`,
		`"domain":"rules","patch":{"rules":[{"ID":"r","Action":"request","Enabled":true}]}`,
		`"domain":"analysis","patch":{"presets":[{"Name":"A","Text":{"Term":"error","Field":"all"}}]}`,
		`"domain":"extensions","patch":{"scripts":[{"ID":"s","Name":"x","Action":"request","Enabled":false,"Source":"` + strings.Repeat(" ", 5000) + `return"}]}`,
	} {
		call("config_preview", "{"+rev+","+change+"}", "pending", false)
	}
	for _, change := range []string{
		`"domain":"backend","patch":{"backend":"other"}`,
		`"domain":"rules","patch":{"rules":null}`,
		`"domain":"analysis","patch":{"scope":[]}`,
		`"domain":"analysis","patch":{"presets":[{"Name":"A","IDs":["x"]}]}`,
		`"domain":"sources","patch":{"sources":[]}`,
	} {
		call("config_preview", "{"+rev+","+change+"}", "validating", true)
	}
	for _, kib := range []string{"64", "16384", "32768", "65536"} {
		call("config_preview", "{"+rev+`,"patch":{"target":{"mode":"all","packages":[]},"groups":[],"recording":{"budgetMiB":512,"bodyKiB":`+kib+`}}}`, "pending", false)
	}
	for _, patch := range []string{`{}`, `{"target":null}`, `{"groups":null}`, `{"recording":{"budgetMiB":7,"bodyKiB":64}}`,
		`{"recording":{"budgetMiB":1024,"bodyKiB":65537}}`} {
		call("config_preview", "{"+rev+`,"patch":`+patch+"}", "validating", true)
	}
	call("config_apply", "{"+rev+`,"confirmationId":"123456789012345678901234"}`, "pending", false)
	call("config_apply", "{"+rev+`,"confirmationId":"123456789012345678901234","confirmed":true}`, "validating", true)
	const op = `"operationId":"0123456789abcdef"`
	const target = op + `,"sessionId":"123456789012345678901234"`
	call("capture_start", "{"+op+"}", "pending", false)
	call("capture_start", "{"+op+`,"config":{}}`, "validating", true)
	call("capture_mark", "{"+target+`,"label":"step"}`, "pending", false)
	call("capture_pause", "{"+target+"}", "pending", false)
	call("capture_resume", "{"+target+"}", "pending", false)
	call("capture_stop", "{"+target+"}", "stale_session", true)
	call("operations_get", "{"+op+"}", "pending", false)
	const ext = `"sessionId":"s","source":"closedHistory","version":"v","filter":{"host":"test.local"}`
	call("records_messages", `{`+ext+`,"direction":"in","protocol":"MQTT","term":"x"}`, "scanComplete", false)
	call("records_checks", `{`+ext+`}`, "scanComplete", false)
	call("records_tags", `{`+ext+`,"tags":{"tagged":false},"term":"x","negative":true}`, "scanComplete", false)
	call("records_tags", `{`+ext+`,"tags":null}`, "validating", true)
	call("records_messages", `{`+ext+`,"direction":"send"}`, "validating", true)
	call("records_checks", `{`+ext+`,"recheck":true}`, "validating", true)
	const left = `{"instanceId":"i","sessionId":"s","recordId":"a"}`
	const right = `{"instanceId":"i","sessionId":"s","recordId":"b"}`
	const opts = `"direction":"response","source":"closedHistory","part":"body","version":"v","limit":2,"cursor":"more"`
	call("records_inspect", `{"ref":`+left+`,"actual":true,`+opts+`}`, "99999999999999999999", false)
	call("records_compare", `{"left":`+left+`,"right":`+right+`,"leftActual":true,"rightActual":true,"onlyChanged":true,`+opts+`}`, "-656", false)
	call("records_inspect", `{"ref":`+left+`,"actual":null,`+opts+`}`, "validating", true)
	call("records_compare", `{"left":`+left+`,"right":`+right+`,"Original":{},`+opts+`}`, "validating", true)
	call("records_compare", `{"left":`+left+`,"right":`+right+`,"direction":"response","source":"closedHistory","part":"body"}`, "validating", true)
	for _, edit := range [][2]string{
		{`"body"`, `"all"`}, {`"body"`, `"form"`}, {`"body"`, `"query"`}, {`"response"`, `"both"`},
		{`"closedHistory"`, `"all"`}, {`"v"`, `""`}, {`"limit":2`, `"limit":81`},
	} {
		options := strings.Replace(opts, edit[0], edit[1], 1)
		call("records_inspect", `{"ref":`+left+`,`+options+`}`, "validating", true)
		call("records_compare", `{"left":`+left+`,"right":`+right+`,`+options+`}`, "validating", true)
	}
	call("records_inspect", `{"ref":`+left+`,`+strings.Replace(opts, "body", "summary", 1)+`}`, "validating", true)
	call("records_analyze", `{"sessionId":"s","source":"closedHistory","version":"v","filter":{"host":"test.local","isFailure":false},"ref":{"instanceId":"i","sessionId":"s","recordId":"r"},"limit":2,"cursor":"scan"}`, "p95Ms", false)
	call("records_list", `{"sessionId":"s","source":"workingSet","filter":{"host":"test.local"}}`, `"matched":0`, false)
	call("records_list", `{"sessionId":"s","source":"closedHistory","limit":1,"cursor":"page2","filter":{"upstreamCode":503,"isFailure":false,"order":"duration","minutes":5,"nowMs":123456,"protocols":["HTTP/2"],"exactHost":true,"text":{"term":"t","scope":"responseBody","negative":true}}}`, "recordId", false)
	call("records_get", `{"ref":{"instanceId":"i","sessionId":"s","recordId":"r"},"source":"closedHistory","version":"v"}`, "unauthorized", true)
	call("capabilities", "{}", "device_unavailable", true)
}

// Every shared example must survive the MCP input binding. In particular,
// dropping an explicit false can broaden the result.
func TestQueryFixturesRoundTrip(t *testing.T) {
	raw, err := os.ReadFile("../fixtures/core/query-baseline.json")
	if err != nil {
		t.Fatal(err)
	}
	var fixtures struct {
		Shop []struct {
			Name   string
			Filter json.RawMessage
		}
	}
	if err := json.Unmarshal(raw, &fixtures); err != nil || len(fixtures.Shop) == 0 {
		t.Fatal("shop fixtures", err)
	}
	for _, tc := range fixtures.Shop {
		t.Run(tc.Name, func(t *testing.T) {
			var f recordFilter
			decoder := json.NewDecoder(bytes.NewReader(tc.Filter))
			decoder.DisallowUnknownFields()
			if err := decoder.Decode(&f); err != nil {
				t.Fatal(err)
			}
			out, err := json.Marshal(f)
			if err != nil {
				t.Fatal(err)
			}
			var expected, got any
			if json.Unmarshal(tc.Filter, &expected) != nil || json.Unmarshal(out, &got) != nil || !reflect.DeepEqual(expected, got) {
				t.Fatalf("%s became %s", tc.Filter, out)
			}
		})
	}
}

// Mirror requests through the SDK and verify that false values, cleared
// fields, cross-session references and pinned versions reach the phone.
func TestLiveAndSettingsToolContract(t *testing.T) {
	var forwarded atomic.Int32
	c := connectTestClient(t, pinnedTestPhone(t, func(w http.ResponseWriter, r *http.Request) {
		forwarded.Add(1)
		var args map[string]any
		if err := json.NewDecoder(r.Body).Decode(&args); err != nil {
			t.Error(err)
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"path": r.URL.Path, "input": args})
	}))
	ctx := t.Context()
	tools, err := c.ListTools(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	for _, tool := range tools.Tools {
		var schema struct {
			Properties map[string]struct {
				Enum       []string       `json:"enum"`
				Properties map[string]any `json:"properties"`
			} `json:"properties"`
		}
		raw, _ := json.Marshal(tool.InputSchema)
		if err := json.Unmarshal(raw, &schema); err != nil {
			t.Fatal(tool.Name, err)
		}
		switch tool.Name {
		case "config_get", "config_preview":
			if !reflect.DeepEqual(schema.Properties["domain"].Enum, remote.ConfigDomains()) {
				t.Fatal("config domains", tool.Name)
			}
			if tool.Name == "config_preview" {
				patch := schema.Properties["patch"].Properties
				for _, domain := range append([]string{""}, remote.ConfigDomains()...) {
					for _, name := range remote.ConfigFields(domain) {
						if _, exists := patch[name]; !exists {
							t.Fatal("missing property", domain, name)
						}
						delete(patch, name)
					}
				}
				if len(patch) != 0 {
					t.Fatal("unassigned patch fields", patch)
				}
			}
		case "records_list", "records_get", "records_body", "records_analyze", "records_inspect", "records_compare", "records_explore", "records_tags", "records_checks", "records_fields", "records_messages", "session_get":
			if !reflect.DeepEqual(schema.Properties["source"].Enum, remote.ReadSources()) {
				t.Fatal(tool.Name, "missing source")
			}
			fallthrough
		case "plugins_list", "plugin_configure":
			if tool.Annotations == nil || tool.Annotations.ReadOnlyHint != (tool.Name != "plugin_configure") {
				t.Fatal("read-only annotation", tool.Name)
			}
		}
	}
	const ref = `{"instanceId":"i","sessionId":"s","recordId":"r"}`
	const sample = `"ref":` + ref + `,"source":"liveHistory","version":"v"`
	const body = sample + `,"direction":"response"`
	const compare = `"left":` + ref + `,"right":{"instanceId":"i","sessionId":"s2","recordId":"r2"},"source":"liveHistory","version":"v","direction":"response","part":"summary"`
	const plugin = `"operationId":"0123456789abcdef","expectedRevision":"1234567890abcdef1234567890abcdef","pluginId":"org.test"`
	const rev = `"expectedRevision":"123456789012345678901234",`
	for _, tc := range []struct {
		tool, args string
		valid      bool
	}{
		{"capture_apps", `"query":"dev.` + strings.Repeat("a", 251) + `"`, true},
		{"capture_apps", `"query":"dev.` + strings.Repeat("a", 252) + `"`, false},
		{"capture_apps", `"query":"dev.` + strings.Repeat("a", 85) + `","byLabel":true`, false},
		{"capture_apps", `"query":"` + strings.Repeat("a", 81) + `"`, false},
		{"records_analyze", `"source":"liveHistory","sessionId":"s","includeContext":true,"limit":3`, true},
		{"records_list", `"source":"liveHistory","sessionId":"s","version":"v","includeContext":true,"limit":10`, true},
		{"records_get", sample + `,"includeContext":true`, true},
		{"records_body", body + `,"encoding":"utf8","offset":65536,"limit":2048`, true},
		{"records_body", body + `,"offset":-1`, false},
		{"records_body", body + `,"limit":65537`, false},
		{"records_body", body + `,"encoding":"json"`, false},
		{"records_explore", sample + `,"cursor":"next","limit":1`, true},
		{"session_get", `"sessionId":"s","source":"liveHistory","version":"v"`, true},
		{"records_compare", compare + `,"rightSource":"closedHistory","rightVersion":"v2","limit":10`, true},
		{"records_compare", compare + `,"rightSource":"closedHistory"`, false},
		{"records_compare", compare + `,"rightVersion":"v2"`, false},
		{"plugins_list", `"includeSettings":true`, true},
		{"plugin_configure", plugin + `,"action":"settings","scope":{},"values":{"compact":false,"title":"","count":0}`, true},
		{"plugin_configure", plugin + `,"action":"up"`, true},
		{"plugin_configure", plugin + `,"action":"disable","values":{"active":true}`, false},
		{"plugin_configure", plugin + `,"action":"settings"`, false},
		{"config_preview", rev + `"domain":"display","patch":{"appearance":"LIGHT","compactRows":false,"showRate":false,"pendingAlerts":false,"floatingControls":false}`, true},
		{"config_preview", rev + `"domain":"observer","patch":{"autoObserver":false,"observerPort":65535}`, true},
		{"config_preview", rev + `"domain":"standby","patch":{"standby":false}`, true},
		{"config_preview", rev + `"domain":"display","patch":{"standby":false,"compactRows":true}`, false},
		{"config_preview", rev + `"domain":"display","patch":{"appearance":"invalid"}`, false},
		{"config_preview", rev + `"domain":"observer","patch":{"observerPort":65536}`, false},
	} {
		before := forwarded.Load()
		raw := json.RawMessage("{" + tc.args + "}")
		result, err := c.CallTool(ctx, &mcp.CallToolParams{Name: tc.tool, Arguments: raw})
		if err != nil || result.IsError == tc.valid {
			t.Fatalf("%s %s: %v %+v", tc.tool, raw, err, result)
		}
		if !tc.valid {
			if forwarded.Load() != before {
				t.Fatal("invalid request sent to device", tc.tool)
			}
			continue
		}
		var input any
		if err := json.Unmarshal(raw, &input); err != nil {
			t.Fatal(err)
		}
		want := map[string]any{"path": "/v1/" + tc.tool, "input": input}
		// SDK versions may bind numbers to json.Number or float64.
		expected, _ := json.Marshal(want)
		got, err := json.Marshal(result.StructuredContent)
		if err != nil || !bytes.Equal(expected, got) {
			t.Fatalf("%s %s became %+v", tc.tool, raw, result.StructuredContent)
		}
	}
}

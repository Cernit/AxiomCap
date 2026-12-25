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

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func connectTestClient(t *testing.T, p *phone) *mcp.ClientSession {
	t.Helper()
	ctx := t.Context()
	a, b := mcp.NewInMemoryTransports()
	s, err := server(p).Connect(ctx, a, nil)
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
			if strings.Contains(string(body), `"scope":[]`) {
				io.WriteString(w, `{"version":"v","items":[],"matched":0}`)
				return
			}
			if !strings.Contains(string(body), `"limit":1`) || !strings.Contains(string(body), `"cursor":"page2"`) ||
				!strings.Contains(string(body), `"upstreamCode":503`) || !strings.Contains(string(body), `"isFailure":false`) {
				t.Errorf("dropped selector: %s", body)
			}
			for _, part := range []string{`"order":"duration"`, `"nowMs":123456`, `"enabled":false`, `"protocols":["HTTP/2"]`, `"negative":true`, `"scope":"responseBody"`} {
				if !strings.Contains(string(body), part) {
					t.Errorf("dropped %s in %s", part, body)
				}
			}
			io.WriteString(w, `{"version":"v","items":[{"ref":{"instanceId":"i","sessionId":"s","recordId":"r"},"upstreamCode":503}]}`)
		case "/v1/records_analyze":
			for _, want := range []string{`"ref":{"instanceId":"i","sessionId":"s","recordId":"r"}`, `"sessionId":"s"`, `"version":"v"`, `"isFailure":false`, `"scope":[]`, `"limit":2`, `"cursor":"scan"`} {
				if !strings.Contains(string(body), want) {
					t.Errorf("analysis dropped %s: %s", want, body)
				}
			}
			io.WriteString(w, `{"report":{"latency":{"p95Ms":910}}}`)
		case "/v1/records_messages", "/v1/records_checks", "/v1/records_tags":
			if !strings.Contains(string(body), `"version":"v"`) || !strings.Contains(string(body), `"scope":[]`) {
				t.Errorf("lost scope: %s", body)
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
	if err != nil || len(list.Tools) != 44 {
		t.Fatal(err)
	}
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
	// before binding turns them into a missing filter or an enabled rule.
	for _, filter := range []string{
		`null`, `{"scope":null}`, `{"scope":[{"address":"example.test","enabled":null}]}`,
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
		if (strings.HasPrefix(tool.Name, "capture_") && tool.Name != "capture_status" || tool.Name == "config_apply" || tool.Name == "config_preview") && tool.Annotations != nil && tool.Annotations.ReadOnlyHint {
			t.Fatal("write marked as read", tool.Name)
		}
	}
	const rev = `"expectedRevision":"123456789012345678901234"`
	call("config_get", "{}", "savedRevision", false)
	call("config_get", `{"domain":"extensions"}`, "savedRevision", false)
	call("config_get", `{"domain":"guard"}`, "validating", true)
	for _, change := range []string{
		`"domain":"backend","patch":{"backend":"ecapture"}`,
		`"domain":"https","patch":{"httpsPolicy":{"Bypass":true,"Only":[],"Exclude":[]}}`,
		`"domain":"rules","patch":{"rules":[{"ID":"r","Action":"request","Enabled":true}]}`,
		`"domain":"analysis","patch":{"scope":[],"presets":[{"Name":"A","Text":{"Term":"error","Field":"all"}}]}`,
		`"domain":"extensions","patch":{"scripts":[{"ID":"s","Name":"x","Action":"request","Enabled":false,"Source":"` + strings.Repeat(" ", 5000) + `return"}]}`,
		`"domain":"sources","patch":{"sources":[]}`,
	} {
		call("config_preview", "{"+rev+","+change+"}", "pending", false)
	}
	for _, change := range []string{
		`"domain":"backend","patch":{"backend":"other"}`,
		`"domain":"rules","patch":{"rules":null}`,
		`"domain":"analysis","patch":{"presets":[{"Name":"A","IDs":["x"]}]}`,
		`"domain":"sources","patch":{"sources":[{"url":"test","key":"key","digest":"a"}]}`,
	} {
		call("config_preview", "{"+rev+","+change+"}", "validating", true)
	}
	call("config_preview", "{"+rev+`,"patch":{"target":{"mode":"all","packages":[]},"groups":[],"recording":{"budgetMiB":512,"bodyKiB":64}}}`, "pending", false)
	for _, patch := range []string{`{}`, `{"target":null}`, `{"groups":null}`, `{"guardTarget":"dev.app"}`, `{"recording":{"budgetMiB":7,"bodyKiB":64}}`} {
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
	const ext = `"sessionId":"s","source":"closedHistory","version":"v","filter":{"scope":[]}`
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
	call("records_analyze", `{"sessionId":"s","source":"closedHistory","version":"v","filter":{"scope":[],"isFailure":false},"ref":{"instanceId":"i","sessionId":"s","recordId":"r"},"limit":2,"cursor":"scan"}`, "p95Ms", false)
	call("records_list", `{"sessionId":"s","source":"workingSet","filter":{"scope":[]}}`, `"matched":0`, false)
	call("records_list", `{"sessionId":"s","source":"closedHistory","limit":1,"cursor":"page2","filter":{"upstreamCode":503,"isFailure":false,"order":"duration","minutes":5,"nowMs":123456,"protocols":["HTTP/2"],"scope":[{"address":"example.test","enabled":false}],"text":{"term":"t","scope":"responseBody","negative":true}}}`, "recordId", false)
	call("records_get", `{"ref":{"instanceId":"i","sessionId":"s","recordId":"r"},"source":"closedHistory","version":"v"}`, "unauthorized", true)
	call("capabilities", "{}", "device_unavailable", true)
}

// Every shared example must survive the MCP input binding. In particular,
// dropping an empty scope or an explicit false can broaden the result.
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

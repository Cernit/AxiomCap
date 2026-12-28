package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"maps"
	"net/http"
	"regexp"
	"slices"
	"strings"
	"sync"
	"testing"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestHeadlessCaptureTools(t *testing.T) {
	const session = "1234567890abcdef12345678"
	ids := make(map[string]bool)
	var lock sync.Mutex
	var starts, checks int
	var labels []bool
	idPattern := regexp.MustCompile(`^[A-Za-z0-9_-]{16,64}$`)
	client := connectTestClient(t, pinnedTestPhone(t, func(w http.ResponseWriter, r *http.Request) {
		lock.Lock()
		defer lock.Unlock()
		name := strings.TrimPrefix(r.URL.Path, "/v1/")
		var args map[string]any
		if err := json.NewDecoder(r.Body).Decode(&args); err != nil {
			t.Error(err)
			return
		}
		if !captureWrite(name) {
			if r.Header.Get("Prefer") != "" || args["operationId"] != nil {
				t.Error("read became a write")
			}
			switch name {
			case "capture_apps":
				if args["query"] != "NetLab" {
					t.Error(args)
				}
				labels = append(labels, args["byLabel"] == true)
				io.WriteString(w, `{"items":[{"packageName":"dev.netlab","label":"NetLab"}],"truncated":false,"matchedBy":"packageName"}`)
			case "capture_preflight":
				checks++
				if len(args) != 0 {
					t.Error("preflight carried configuration", args)
				}
				io.WriteString(w, `{"ready":true,"packageName":"dev.netlab","status":{"workspaceVisible":false}}`)
			default:
				t.Error(name)
			}
			return
		}
		id, _ := args["operationId"].(string)
		if r.Header.Get("Prefer") != "wait=3" || !idPattern.MatchString(id) || ids[id] {
			t.Error("missing wait or reused ID", name, args)
		}
		ids[id] = true
		if name == "capture_start" {
			starts++
			if len(args) != 1 {
				t.Error(args)
			}
		} else if args["sessionId"] != session {
			t.Error(args)
		}
		fmt.Fprintf(w, `{"operationId":"%s","action":"%s","state":"succeeded","status":{"sessionId":"%s"}}`, id, name, session)
	}))
	ctx := t.Context()
	list, err := client.ListTools(ctx, nil)
	if err != nil {
		t.Fatal(err)
	}
	for _, tool := range list.Tools {
		if strings.HasPrefix(tool.Name, "capture_") && (tool.Annotations == nil || tool.Annotations.ReadOnlyHint == captureWrite(tool.Name)) {
			t.Fatal("incorrect side effect classification", tool.Name)
		}
	}
	call := func(name, args, want string, fail bool) {
		t.Helper()
		r, err := client.CallTool(ctx, &mcp.CallToolParams{Name: name, Arguments: json.RawMessage(args)})
		if err != nil {
			t.Fatal(err)
		}
		body, _ := json.Marshal(r)
		if r.IsError != fail || !strings.Contains(string(body), want) {
			t.Fatal(name, string(body))
		}
	}
	call("capture_apps", `{"query":"NetLab"}`, "dev.netlab", false)
	call("capture_apps", `{"query":"NetLab","byLabel":true}`, "dev.netlab", false)
	call("capture_preflight", "{}", "workspaceVisible", false)
	for _, name := range []string{"capture_pause", "capture_resume", "capture_mark", "capture_stop"} {
		call(name, `{"sessionId":"`+session+`"}`, "succeeded", false)
		call(name, "{}", "validating", true)
	}
	call("capture_start", `{"operationId":"my-unique-start-key"}`, "my-unique-start-key", false)
	call("capture_start", "{}", session, false)
	for _, name := range []string{"capture_start", "capture_preflight"} {
		for _, input := range []string{
			`{"packageName":"dev.netlab"}`, `{"basicVpn":true}`, `{"basicVpn":false}`, `{"basicVpn":null}`,
			`{"packageName":"dev.netlab","basicVpn":true}`, `{"backend":"vpn"}`, `{"target":"dev.netlab"}`,
			`{"confirmed":true}`, `{"root":true}`, `{"standby":true}`,
		} {
			call(name, input, "validating", true)
		}
	}
	call("capture_apps", `{"query":""}`, "validating", true)
	call("capture_apps", `{"query":"NetLab","byLabel":null}`, "validating", true)
	call("capture_apps", "{}", "validating", true)
	call("capture_preflight", `{"operationId":"my-unique-start-key"}`, "validating", true)
	call("capture_start", `{"operationId":""}`, "validating", true)
	call("operations_get", "{}", "validating", true)
	lock.Lock()
	defer lock.Unlock()
	if len(ids) != 6 || !slices.Equal(labels, []bool{false, true}) || checks != 1 || starts != 2 {
		t.Fatal("unexpected phone requests", ids, labels, checks, starts)
	}
}

var invalidPacketInputs = []string{
	`{"packets":null}`, `{"packets":0}`, `{"serverFirstPort":9000}`, `{"packets":false,"serverFirstPort":9000}`,
	`{"packets":true,"serverFirstPort":null}`, `{"packets":true,"serverFirstPort":"9000"}`,
	`{"packets":true,"serverFirstPort":53}`, `{"packets":true,"serverFirstPort":0}`,
	`{"packets":true,"serverFirstPort":65536}`, `{"packets":true,"serverFirstPort":9.5}`,
}

func TestPacketOptionsThroughMCP(t *testing.T) {
	requests := make(chan map[string]any, 1)
	client := connectTestClient(t, pinnedTestPhone(t, func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			t.Error(err)
			return
		}
		id, _ := body["operationId"].(string)
		if r.URL.Path == "/v1/capture_start" {
			if len(id) < 16 || r.Header.Get("Prefer") != "wait=3" {
				t.Error("missing operation ID or short wait")
			}
			delete(body, "operationId")
		} else if r.URL.Path != "/v1/capture_preflight" || id != "" {
			t.Error("unexpected request", r.URL.Path)
		}
		requests <- body
		io.WriteString(w, `{"packets":true}`)
	}))
	for _, name := range []string{"capture_preflight", "capture_start"} {
		for _, args := range []map[string]any{
			{}, {"packets": false}, {"packets": true}, {"packets": true, "serverFirstPort": 1.0},
			{"packets": true, "serverFirstPort": 65535.0},
		} {
			r, err := client.CallTool(t.Context(), &mcp.CallToolParams{Name: name, Arguments: args})
			if err != nil || r.IsError {
				t.Fatal(name, args, r, err)
			}
			if got := <-requests; !maps.Equal(got, args) {
				t.Fatal("altered one-shot options", name, args, got)
			}
		}
		for _, body := range invalidPacketInputs {
			r, err := client.CallTool(t.Context(), &mcp.CallToolParams{Name: name, Arguments: json.RawMessage(body)})
			if err != nil || !r.IsError || len(requests) != 0 {
				t.Fatal("invalid packet request reached the phone", name, body, r, err)
			}
		}
	}
}

func TestRawCaptureControlRejectsOverridesBeforeTransport(t *testing.T) {
	p := &phone{request: func(context.Context, string, string, []byte) (*http.Response, error) {
		t.Fatal("sent a configuration override")
		return nil, nil
	}}
	for _, name := range []string{"capture_preflight", "capture_start"} {
		bad := []string{
			`{"packageName":"dev.netlab"}`, `{"basicVpn":true}`, `{"backend":"vpn"}`, `{"operationId":"my-unique-start-key","target":"dev.netlab"}`,
			`{"operationId":null,"packets":false}`, `{"operationId":"bad","packets":true}`, "null",
		}
		for _, body := range append(bad, invalidPacketInputs...) {
			if err := p.post(t.Context(), name, json.RawMessage(body), nil); err == nil || err.Error() != "invalid_argument" {
				t.Fatal(name, body, err)
			}
		}
	}
}

func TestCaptureRecoveryAfterLostResponse(t *testing.T) {
	var seen []string
	p := &phone{request: func(_ context.Context, method, path string, body []byte) (*http.Response, error) {
		if method != "POST" || path != "/v1/capture_start" {
			t.Fatal("unexpected retry", method, path)
		}
		seen = append(seen, string(body))
		return nil, unavailable
	}}
	for i, input := range []string{"{}", "{  }"} {
		err := p.post(t.Context(), "capture_start", json.RawMessage(input), nil)
		if len(seen) != i+1 {
			t.Fatal("duplicate post", seen)
		}
		var q captureOperation
		if json.Unmarshal([]byte(seen[i]), &q) != nil || q.ID == "" || err == nil || !strings.Contains(err.Error(), q.ID) || !strings.Contains(err.Error(), "operations_get") {
			t.Fatal(err, seen)
		}
	}
	for _, input := range []string{`{"operationId":null}`, `{"OperationId":"keep-this-identifier"}`, `{"operationId":""}`, `null`, `[]`} {
		if got, id := withCaptureID([]byte(input)); string(got) != input || id != "" {
			t.Fatal("replaced invalid or supplied ID", string(got), id)
		}
	}
	const duplicate = `"packageName":"dev.netlab","PackageName":"dev.other"`
	if got, _ := withCaptureID([]byte("{" + duplicate + "}")); !strings.Contains(string(got), duplicate) {
		t.Fatal("lost duplicate field", string(got))
	}
}

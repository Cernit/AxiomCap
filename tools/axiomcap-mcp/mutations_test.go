package main

import (
	"bytes"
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

// Exercise the documented wire examples through the real MCP bindings. The
// loopback fixture answers in sequence, including a disconnected replay's
// unknown outcome. A second HTTP call for one tool invocation is a failure.
func TestMutationExamplesRoundTrip(t *testing.T) {
	testExampleRoundTrip(t, "remote-v1-mutations.json")
}

func TestAnalysisExamplesRoundTrip(t *testing.T) {
	testExampleRoundTrip(t, "remote-v1-tools.json")
}

func testExampleRoundTrip(t *testing.T, name string) {
	t.Helper()
	raw, err := os.ReadFile("../../docs/design/" + name)
	if err != nil {
		t.Fatal(err)
	}
	var examples []struct {
		Operation         string
		Request, Response map[string]any
	}
	if err := json.Unmarshal(raw, &examples); err != nil || len(examples) == 0 {
		t.Fatal("invalid remote examples", err)
	}
	var calls atomic.Int32
	p := pinnedTestPhone(t, func(w http.ResponseWriter, r *http.Request) {
		i := int(calls.Add(1)) - 1
		var got map[string]any
		if i >= len(examples) || r.URL.Path != "/v1/"+examples[i].Operation ||
			json.NewDecoder(r.Body).Decode(&got) != nil || !reflect.DeepEqual(got, examples[i].Request) {
			t.Errorf("unexpected request for example %d: %s %v", i+1, r.URL.Path, got)
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		json.NewEncoder(w).Encode(examples[i].Response)
	})
	c := connectTestClient(t, p)
	for i, example := range examples {
		t.Run(example.Operation, func(t *testing.T) {
			got, err := c.CallTool(t.Context(), &mcp.CallToolParams{Name: example.Operation, Arguments: example.Request})
			if err != nil || got.IsError {
				t.Fatalf("example %d failed: %v (%v)", i+1, got, err)
			}
			// The SDK and encoding/json can use different Go number types.
			// Compare the JSON delivered to the client, including nulls.
			want, _ := json.Marshal(example.Response)
			actual, err := json.Marshal(got.StructuredContent)
			if err != nil || !bytes.Equal(actual, want) {
				t.Fatalf("example %d: expected %s, got %s (%v)", i+1, want, actual, err)
			}
			if int(calls.Load()) != i+1 {
				t.Fatalf("expected exactly one HTTP call per example, got %d after %d", calls.Load(), i+1)
			}
		})
	}
}

func mutationStub(t *testing.T, path string, data []byte, w http.ResponseWriter) bool {
	t.Helper()
	body := string(data)
	switch path {
	case "/v1/records_annotate":
		if !strings.Contains(body, `"highlight":""`) || strings.Contains(body, `"comment":`) || !strings.Contains(body, `"revision":`) {
			t.Errorf("changed annotation patch: %s", body)
		}
	case "/v1/files_stage":
		if strings.Contains(body, `"offset":8589934591`) {
			if !strings.Contains(body, `"size":8589934592`) || !strings.Contains(body, `"data":"YQ=="`) {
				t.Error("lost final upload byte")
			}
			io.WriteString(w, `{"fileId":"staged","next":8589934592}`)
			return true
		}
		if !strings.Contains(body, `"offset":0`) || len(body) <= 4096 {
			t.Error("lost staged bytes")
		}
		io.WriteString(w, `{"fileId":"staged","next":196608}`)
		return true
	case "/v1/files_read":
		if strings.Contains(body, `"offset":8589934591`) {
			io.WriteString(w, `{"data":"YQ==","next":8589934592}`)
			return true
		}
		if !strings.Contains(body, `"offset":0`) {
			t.Error("lost offset")
		}
		json.NewEncoder(w).Encode(map[string]any{"data": strings.Repeat("A", 262144), "next": 196608})
		return true
	case "/v1/session_export":
		if !strings.Contains(body, `"recordIds":[`) || strings.Contains(body, `"wholeSource":true`) || !strings.Contains(body, `"includeBodies":true`) {
			t.Errorf("changed export target: %s", body)
		}
	case "/v1/schema_list":
		io.WriteString(w, `{"active":"","groups":[],"revision":"catalog"}`)
		return true
	case "/v1/schema_select":
		if !strings.Contains(body, `"groupId":""`) {
			t.Error("lost explicit deactivation")
		}
	case "/v1/records_replay":
		if !strings.Contains(body, `"variant":"sent"`) || !strings.Contains(body, `"ref":`) {
			t.Error("lost variant or reference")
		}
	case "/v1/pending_resolve":
		if !strings.Contains(body, `"stage":"response"`) || !strings.Contains(body, `"decision":"abort"`) {
			t.Error("lost stage or decision")
		}
	case "/v1/session_import", "/v1/session_delete", "/v1/schema_import", "/v1/schema_remove":
	default:
		return false
	}
	if !strings.Contains(body, `"operationId":"0123456789abcdef"`) {
		t.Error("lost operationId")
	}
	io.WriteString(w, `{"operationId":"0123456789abcdef","state":"pending"}`)
	return true
}

func checkMutationTools(t *testing.T, tools []*mcp.Tool, call func(string, string, string, bool)) {
	t.Helper()
	for _, tool := range tools {
		switch tool.Name {
		case "records_annotate", "files_stage", "session_export", "session_import", "session_delete", "schema_import", "schema_select", "schema_remove", "pending_resolve", "records_replay":
			if tool.Annotations != nil && tool.Annotations.ReadOnlyHint {
				t.Error("write marked as read", tool.Name)
			}
		case "files_read", "schema_list":
			if tool.Annotations == nil || !tool.Annotations.ReadOnlyHint {
				t.Error("missing read hint", tool.Name)
			}
		}
	}
	const id = `"0123456789abcdef01234567"`
	const rev = `"0123456789abcdef0123456789abcdef"`
	const op = `"operationId":"0123456789abcdef"`
	const session = `"instanceId":` + id + `,"sessionId":` + id
	const scope = op + `,` + session + `,"source":"workingSet"`
	const target = `{"recordId":` + id + `,"revision":` + rev + `}`
	const patch = `{` + scope + `,"targets":[` + target + `]`
	const export = `{` + scope + `,"format":"har","version":` + rev
	const schema = `{` + op + `,"expectedRevision":` + rev
	const traffic = `{` + op + `,"ref":{` + session + `,"recordId":` + id + `},"source":"workingSet","revision":` + rev
	const stage = `{"uploadId":"0123456789abcdef","offset":0,"size":196608,"name":`
	call("records_annotate", patch+`,"highlight":""}`, "pending", false)
	for _, invalid := range []string{`}`, `,"highlight":null}`, `,"comment":null}`, `,"highlight":"cyan"}`, `,"comment":"s","revision":""}`} {
		call("records_annotate", patch+invalid, "validating", true)
	}
	call("records_annotate", `{`+scope+`,"targets":[`+target+`,`+target+`],"comment":"both"}`, "validating", true)
	call("files_stage", stage+`"demo.har","data":"`+strings.Repeat("A", 262144)+`"}`, "196608", false)
	large := strings.Replace(stage, "196608", "8589934592", 1)
	call("files_stage", large+`"large.axcap","data":"`+strings.Repeat("A", 262144)+`"}`, "196608", false)
	last := strings.Replace(large, `"offset":0`, `"offset":8589934591`, 1)
	call("files_stage", last+`"large.json","data":"YQ=="}`, "8589934592", false)
	for _, ext := range []string{"HaR", "https", "http", "Proto", "protoset"} {
		call("files_stage", large+`"large.`+ext+`","data":"YQ=="}`, "validating", true)
	}
	call("files_stage", strings.Replace(large, "8589934592", "8589934593", 1)+`"large.json","data":"YQ=="}`, "validating", true)
	call("files_stage", stage+`"../demo.har","data":"YQ=="}`, "validating", true)
	call("files_read", `{"offset":0,"fileId":`+id+`}`, "196608", false)
	call("files_read", `{"offset":8589934591,"fileId":`+id+`}`, "8589934592", false)
	call("files_read", `{"offset":8589934592,"fileId":`+id+`}`, "validating", true)
	call("session_import", `{`+op+`,"fileId":`+id+`}`, "pending", false)
	call("session_import", `{`+op+`,"path":"demo.har"}`, "validating", true)
	call("session_delete", `{`+op+`,`+session+`}`, "pending", false)
	call("session_delete", `{`+op+`,`+session+`,"confirmed":true}`, "validating", true)
	call("session_export", export+`,"recordIds":[`+id+`],"includeBodies":true}`, "pending", false)
	for _, invalid := range []string{`}`, `,"wholeSource":false}`, `,"recordIds":[]}`, `,"recordIds":null}`,
		`,"recordIds":[` + id + `],"wholeSource":true}`, `,"recordIds":[` + id + `,` + id + `]}`} {
		call("session_export", export+invalid, "validating", true)
	}
	call("schema_list", "{}", "catalog", false)
	call("schema_import", schema+`,"fileIds":[`+id+`]}`, "pending", false)
	call("schema_select", schema+`,"groupId":""}`, "pending", false)
	call("schema_select", schema+`}`, "validating", true)
	call("schema_remove", schema+`,"groupId":""}`, "validating", true)
	call("schema_remove", schema+`,"groupId":"`+strings.Repeat("1", 64)+`"}`, "pending", false)
	call("pending_resolve", traffic+`,"stage":"response","decision":"abort"}`, "pending", false)
	call("pending_resolve", traffic+`,"stage":"response","decision":"edit"}`, "validating", true)
	call("records_replay", traffic+`,"variant":"sent"}`, "pending", false)
	for _, extra := range []string{`"Original":{}`, `"url":"http://example.test"`, `"ticket":"x"`, `"edit":{}`} {
		call("records_replay", traffic+`,"variant":"request",`+extra+`}`, "validating", true)
	}
}

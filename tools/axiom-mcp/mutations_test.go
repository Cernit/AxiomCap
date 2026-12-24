package main

import (
	"encoding/json"
	"io"
	"net/http"
	"strings"
	"testing"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func mutationStub(t *testing.T, path string, data []byte, w http.ResponseWriter) bool {
	t.Helper()
	body := string(data)
	switch path {
	case "/v1/records_annotate":
		if !strings.Contains(body, `"highlight":""`) || strings.Contains(body, `"comment":`) || !strings.Contains(body, `"revision":`) {
			t.Errorf("changed annotation patch: %s", body)
		}
	case "/v1/files_stage":
		if !strings.Contains(body, `"offset":0`) || len(body) <= 4096 {
			t.Error("lost staged bytes")
		}
		io.WriteString(w, `{"fileId":"staged","next":196608}`)
		return true
	case "/v1/files_read":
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
	call("files_stage", stage+`"../demo.har","data":"YQ=="}`, "validating", true)
	call("files_read", `{"offset":0,"fileId":`+id+`}`, "196608", false)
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

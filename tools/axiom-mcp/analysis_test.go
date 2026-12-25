package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// Validate scope and the SDK's scalar bindings before a request could be
// forwarded. A valid input with a false or zero value reaches the pair gate.
func checkAnalysisInputs(t *testing.T, call func(string, string, string, bool)) {
	t.Helper()
	const rev = `"0123456789abcdef0123456789abcdef"`
	const id = `"0123456789abcdef01234567"`
	const ref = `"ref":{"instanceId":` + id + `,"sessionId":` + id + `,"recordId":` + id + `}`
	const sample = `{` + ref + `,"version":` + rev + `,"source":"workingSet",`
	const proto = sample + `"direction":"request","schemaVersion":` + rev + `,"frame":`
	const action = `{"actionRef":` + rev + `,"params":`
	for _, tc := range []struct{ op, args string }{
		{"bytes_transform", `{"action":"url.decode","data":[1,2]}`},
		{"bytes_transform", `{"action":"plugin","data":""}`},
		{"bytes_transform", `{"action":"form.decode","data":"A/"}`},
		{"bytes_smart_decode", `{"data":"AQ==","maxSteps":7}`},
		{"protobuf_types", `{"limit":81}`},
		{"records_protobuf", proto + `32}`},
		{"records_protobuf", proto + `null}`},
		{"records_protobuf", sample + `"direction":"request"}`},
		{"rules_preview", sample + `"rule":{"action":"request","code":200}}`},
		{"rules_preview", sample + `"rule":{"action":"response","code":0}}`},
		{"scripts_check", `{"script":{"source":"a","stage":"request","enabled":true}}`},
		{"scripts_test", sample + `"script":{"stage":"response","source":""}}`},
		{"plugin_actions", `{"cursor":null}`},
		{"plugin_tool", action + `{"key":[]}}`},
		{"plugin_tool", action + `{"key":null}}`},
		{"plugin_tool", action + `{"constructor":true}}`},
		{"plugin_transform", `{"actionRef":` + rev + `,"data":"","path":"private"}`},
		{"plugin_inspect", sample + `"actionRef":"plugin-id"}`},
		{"plugin_session", `{"instanceId":` + id + `,"sessionId":` + id + `,"source":"workingSet","version":` + rev + `,"actionRef":` + rev + `,"filter":{}}`},
	} {
		call(tc.op, tc.args, "validating", true)
	}
	call("plugin_tool", action+`{"bool":false,"number":0,"text":""}}`, "pair_required", true)
	call("records_protobuf", proto+`0}`, "pair_required", true)
}

func TestAnalysisByteLimitsThroughConnectors(t *testing.T) {
	// Simulate the maximum envelope, including the newline from Encoder.
	data := strings.Repeat("A", 349524) + "AA=="
	step := `{"action":"gzip.decode","bytes":262144,"data":"` + data + `"}`
	result := `{"steps":[` + strings.Repeat(step+",", 5) + step + "]}\n"
	args := smartDecode{Data: data, MaxSteps: 6}
	body, _ := json.Marshal(args)
	p := pinnedTestPhone(t, func(w http.ResponseWriter, r *http.Request) {
		input, err := io.ReadAll(r.Body)
		if err != nil || string(input) != string(body) || r.Header.Get("Authorization") != "Bearer mobile" {
			t.Error("wrong byte envelope or credential")
		}
		io.WriteString(w, result)
	})
	var response json.RawMessage
	if err := p.post(t.Context(), "bytes_smart_decode", "mobile", args, &response); err != nil || string(response) != strings.TrimSpace(result) {
		t.Fatal("MCP dropped a bounded result", err, len(response))
	}
	b := &browser{host: "127.0.0.1:3456", phone: p, handle: "local", token: "mobile"}
	for _, tc := range []struct {
		data   string
		status int
	}{
		{string(body), 200}, {strings.Repeat("x", inputLimit("bytes_smart_decode")+1), 400},
	} {
		r := httptest.NewRequest("POST", "/v1/bytes_smart_decode", strings.NewReader(tc.data))
		r.Host = b.host
		r.Header.Set("Authorization", "Bearer local")
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Origin", "http://"+b.host)
		w := httptest.NewRecorder()
		b.ServeHTTP(w, r)
		if w.Code != tc.status || w.Code == 200 && w.Body.String() != result {
			t.Fatal("bad browser limit", w.Code, w.Body.Len())
		}
	}
}

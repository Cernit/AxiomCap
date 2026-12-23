package main

import (
	"bytes"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"reflect"
	"strings"
	"testing"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestPairAndReadThroughMCP(t *testing.T) {
	const credential = "private-credential"
	api := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != "POST" || r.Header.Get("Content-Type") != "application/json" || r.Header.Get("Origin") != "" {
			t.Error("bad request")
		}
		body, _ := io.ReadAll(r.Body)
		if r.URL.Path == "/v1/pair" {
			if r.Header.Get("Authorization") != "" || string(body) != `{"client":"mcp"}` {
				t.Error("bad pair request")
			}
			io.WriteString(w, `{"token":"private-credential","code":"012345","expiresMs":12345}`)
			return
		}
		if r.Header.Get("Authorization") != "Bearer "+credential {
			t.Error("missing credential")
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
		case "/v1/records_get":
			w.WriteHeader(401)
			io.WriteString(w, `{"error":"unauthorized","debug":"private-credential"}`)
		case "/v1/capabilities":
			http.Redirect(w, r, "/other", 307)
		default:
			t.Errorf("unexpected request: %s", r.URL.Path)
		}
	}))
	defer api.Close()
	ctx := t.Context()
	a, b := mcp.NewInMemoryTransports()
	s, err := server(newPhone(api.Listener.Addr().(*net.TCPAddr).Port)).Connect(ctx, a, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	client := mcp.NewClient(&mcp.Implementation{Name: "test", Version: "1"}, nil)
	c, err := client.Connect(ctx, b, nil)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	list, err := c.ListTools(ctx, nil)
	if err != nil || len(list.Tools) != 7 {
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
	call("pair", "{}", "012345", false)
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

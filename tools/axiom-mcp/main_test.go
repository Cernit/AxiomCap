package main

import (
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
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
			if !strings.Contains(string(body), `"limit":1`) || !strings.Contains(string(body), `"cursor":"page2"`) ||
				!strings.Contains(string(body), `"upstreamCode":503`) || !strings.Contains(string(body), `"isFailure":false`) {
				t.Errorf("dropped selector: %s", body)
			}
			io.WriteString(w, `{"version":"v","items":[{"ref":{"instanceId":"i","sessionId":"s","recordId":"r"},"upstreamCode":503}]}`)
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
	if err != nil || len(list.Tools) != 6 {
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
	call("pair", "{}", "012345", false)
	call("records_list", `{"sessionId":"s","source":"closedHistory","limit":1,"cursor":"page2","filter":{"upstreamCode":503,"isFailure":false}}`, "recordId", false)
	call("records_get", `{"ref":{"instanceId":"i","sessionId":"s","recordId":"r"},"source":"closedHistory","version":"v"}`, "unauthorized", true)
	call("capabilities", "{}", "device_unavailable", true)
}

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestServerInfoOfflineAndCapabilities(t *testing.T) {
	calls := 0
	client := connectTestClient(t, recordPhone(t, func(name string, args toolJSON) toolJSON {
		calls++
		if name != "capabilities" || len(args) != 0 {
			t.Error(name, args)
		}
		return toolJSON{"apiVersion": "v1", "serverVersion": "phone-value", "operations": []string{"capture_apps"}}
	}))
	info := recordCall(t, client, "server_info", toolJSON{})
	if calls != 0 || info["serverVersion"] != executableVersion || info["installedVersion"] != executableVersion ||
		info["restartRequired"] != false || info["apiVersion"] != "v1" {
		t.Fatal(info, calls)
	}
	var cli bytes.Buffer
	if err := (&desktop{}).run(t.Context(), []string{"call", "server_info"}, nil, &cli); err != nil || !strings.Contains(cli.String(), executableVersion) {
		t.Fatal(err, cli.String())
	}
	if err := (&desktop{}).run(t.Context(), []string{"call", "server_info", `{"path":"ignored"}`}, nil, &cli); err == nil {
		t.Fatal("accepted a caller-supplied path")
	}
	caps := recordCall(t, client, "capabilities", toolJSON{})
	if calls != 1 || caps["serverVersion"] != info["serverVersion"] || caps["apiVersion"] != "v1" || caps["operations"] == nil {
		t.Fatal(caps, calls)
	}
}

func TestInstallationDetectsReplacement(t *testing.T) {
	root := t.TempDir()
	file := filepath.Join(root, "program")
	if err := os.WriteFile(file, []byte("initial"), 0600); err != nil {
		t.Fatal(err)
	}
	initial, err := os.Stat(file)
	if err != nil {
		t.Fatal(err)
	}
	test := installation{file, initial}
	if test.info()["restartRequired"] != false {
		t.Fatal(test.info())
	}
	for _, tc := range []struct {
		data    string
		version any
	}{
		{"no stamp", nil},
		{"AxiomCapMCP/9.8.7!", "9.8.7"},
		{"AxiomCapMCP/1.2.secret!", nil},
		{strings.Repeat("x", 65530) + "AxiomCapMCP/10.6.42!", "10.6.42"},
	} {
		if err := os.WriteFile(file, []byte(tc.data), 0600); err != nil {
			t.Fatal(err)
		}
		info := test.info()
		if info["restartRequired"] != true || info["serverVersion"] != executableVersion || info["installedVersion"] != tc.version {
			t.Fatal(info)
		}
	}
	if err := os.Remove(file); err != nil {
		t.Fatal(err)
	}
	if info := test.info(); info["restartRequired"] != true || info["installedVersion"] != nil {
		t.Fatal(info)
	}
}

func TestMCPDiagnostics(t *testing.T) {
	for _, tc := range []struct {
		status             int
		body, code, advice string
	}{
		{401, `{"error":"unauthorized","debug":"never-return-me"}`, "unauthorized", "重新配对"},
		{200, `{"apiVersion":"v2","debug":"never-return-me"}`, "version_mismatch", "server_info"},
		{503, `{"error":"never-return-me"}`, "device_unavailable", "网络"},
		{403, `{"error":"needs_device_action"}`, "needs_device_action", "手机"},
		{422, `{"error":"storage_low","debug":"never-return-me"}`, "storage_low", "64 MiB"},
	} {
		client := connectTestClient(t, pinnedTestPhone(t, func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(tc.status)
			io.WriteString(w, tc.body)
		}))
		reply, err := client.CallTool(t.Context(), &mcp.CallToolParams{Name: "capabilities", Arguments: toolJSON{}})
		if err != nil || !reply.IsError {
			t.Fatal(reply, err)
		}
		data, _ := json.Marshal(reply.StructuredContent)
		var detail diagnostic
		if json.Unmarshal(data, &detail) != nil || detail.Code != tc.code || detail.Retryable ||
			!strings.Contains(detail.Suggestion, tc.advice) || strings.Contains(string(data), "never-return-me") ||
			!strings.Contains(reply.Content[0].(*mcp.TextContent).Text, detail.Message) {
			t.Fatal(string(data))
		}
	}
}

func TestRecoveryDiagnosticPreservesOperationID(t *testing.T) {
	calls := 0
	client := connectTestClient(t, &phone{request: func(_ context.Context, _, _ string, _ []byte) (*http.Response, error) {
		calls++
		return nil, unavailable
	}})
	for _, id := range []string{"", "operation-123456"} {
		args := toolJSON{}
		if id != "" {
			args["operationId"] = id
		}
		result, err := client.CallTool(t.Context(), &mcp.CallToolParams{Name: "capture_start", Arguments: args})
		if err != nil || !result.IsError {
			t.Fatal(err, result)
		}
		var d diagnostic
		raw, _ := json.Marshal(result.StructuredContent)
		if json.Unmarshal(raw, &d) != nil || !operationID.MatchString(d.OperationID) || id != "" && id != d.OperationID ||
			d.Retryable || !strings.Contains(d.String(), "operations_get") {
			t.Fatal(string(raw))
		}
	}
	if calls != 2 {
		t.Fatal(calls)
	}
}

func TestInstallationFollowsLaunchSymlink(t *testing.T) {
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	root := t.TempDir()
	link := filepath.Join(root, "axiomcap-mcp")
	if err := os.Symlink(exe, link); err != nil {
		t.Skip("symlinks unavailable:", err)
	}
	start := launchedFrom(link)
	if info := start.info(); info["restartRequired"] != false || info["installedVersion"] != executableVersion {
		t.Fatal(info)
	}
	// A non-executable file with a distribution stamp is enough for inspection.
	replacement := filepath.Join(root, "next")
	if err := os.WriteFile(replacement, []byte("AxiomCapMCP/9.8.7!"), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(link); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(replacement, link); err != nil {
		t.Fatal(err)
	}
	if info := start.info(); info["restartRequired"] != true || info["installedVersion"] != "9.8.7" || info["serverVersion"] != executableVersion {
		t.Fatal(info)
	}
}

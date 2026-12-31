package main

import (
	"encoding/json"
	"reflect"
	"slices"
	"sync/atomic"
	"testing"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestServeProfile(t *testing.T) {
	for _, tc := range []struct {
		args []string
		want toolProfile
	}{
		{nil, fullProfile},
		{[]string{"--profile", "full"}, fullProfile},
		{[]string{"--profile", "capture"}, captureProfile},
		{[]string{"--profile"}, ""},
		{[]string{"--profile", "unknown"}, ""},
		{[]string{"--other", "capture"}, ""},
		{[]string{"--profile", "capture", "extra"}, ""},
	} {
		got, err := parseServeProfile(tc.args)
		if got != tc.want || (err != nil) != (tc.want == "") {
			t.Errorf("serve %q: got %q, %v, want %q", tc.args, got, err, tc.want)
		}
	}
}

func TestCaptureProfileTools(t *testing.T) {
	c := connectTestProfile(t, recordPhone(t, func(name string, args toolJSON) toolJSON {
		t.Errorf("unexpected phone call: %s", name)
		return nil
	}), captureProfile)
	list, err := c.ListTools(t.Context(), nil)
	if err != nil {
		t.Fatal(err)
	}
	want := []string{
		"capabilities", "capture_apps", "capture_mark", "capture_pause", "capture_preflight",
		"capture_resume", "capture_start", "capture_status", "capture_stop",
		"config_apply", "config_get", "config_preview", "operations_get",
		"records_analyze", "records_body", "records_get", "records_inspect", "records_list",
		"server_info", "session_get", "sessions_list",
	}
	var names []string
	for _, tool := range list.Tools {
		names = append(names, tool.Name)
	}
	slices.Sort(names)
	if !slices.Equal(names, want) || list.NextCursor != "" {
		t.Fatalf("unexpected tool list %v, next %q", names, list.NextCursor)
	}
	// Leave room above the ~20 KiB baseline, but catch accidental schema expansion.
	if data, err := json.Marshal(list.Tools); err != nil || len(data) > 24<<10 {
		t.Fatalf("capture tool list exceeded 24 KiB or failed to encode: %d bytes, %v", len(data), err)
	}
	reply, err := c.CallTool(t.Context(), &mcp.CallToolParams{Name: "schema_list", Arguments: toolJSON{}})
	if err == nil && !reply.IsError {
		t.Error("full-only operation callable in capture profile")
	}
}

func TestCaptureProfilePreview(t *testing.T) {
	var forwarded atomic.Int32
	c := connectTestProfile(t, recordPhone(t, func(name string, args toolJSON) toolJSON {
		forwarded.Add(1)
		return args
	}), captureProfile)
	const rev = "1234567890abcdef12345678"
	preview := toolJSON{"expectedRevision": rev, "patch": toolJSON{
		"groups":    []any{},
		"target":    toolJSON{"mode": "include", "packages": []any{"dev.example"}},
		"recording": toolJSON{"budgetMiB": float64(128), "bodyKiB": float64(256)},
	}}
	if got := recordCall(t, c, "config_preview", preview); !reflect.DeepEqual(got, preview) {
		t.Fatalf("capture settings changed: %v", got)
	}
	for _, args := range []toolJSON{
		{"expectedRevision": rev, "patch": toolJSON{}},
		{"expectedRevision": rev, "domain": "standby", "patch": preview["patch"]},
		{"expectedRevision": rev, "patch": toolJSON{"scripts": []any{}}},
		{"expectedRevision": rev, "patch": toolJSON{"groups": nil}},
		{"expectedRevision": rev, "patch": toolJSON{"target": toolJSON{"mode": "invalid", "packages": []any{}}}},
		{"expectedRevision": rev, "patch": toolJSON{"recording": toolJSON{"budgetMiB": 1, "bodyKiB": 64}}},
	} {
		reply, err := c.CallTool(t.Context(), &mcp.CallToolParams{Name: "config_preview", Arguments: args})
		if err == nil && !reply.IsError {
			t.Errorf("accepted invalid capture settings: %v", args)
		}
	}
	if n := forwarded.Load(); n != 1 {
		t.Fatalf("unexpected phone call count: %d", n)
	}
}

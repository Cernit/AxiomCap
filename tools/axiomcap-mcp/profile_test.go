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

func TestUnpinScopeWarning(t *testing.T) {
	const rev = "1234567890abcdef12345678"
	three := toolJSON{"target": toolJSON{"mode": "include", "packages": []any{"dev.a", "dev.b", "dev.c"}}}
	four := toolJSON{"target": toolJSON{"mode": "include", "packages": []any{"dev.a", "dev.b", "dev.c", "dev.d"}}}
	preview := toolJSON{"expectedRevision": rev, "patch": four}
	view := toolJSON{"savedRevision": rev, "config": three, "change": toolJSON{
		"state": "preview", "confirmationId": "fedcba9876543210fedcba98", "patch": four,
	}}
	for _, profile := range []toolProfile{fullProfile, captureProfile} {
		t.Run(string(profile), func(t *testing.T) {
			var calls atomic.Int32
			c := connectTestProfile(t, recordPhone(t, func(name string, args toolJSON) toolJSON {
				calls.Add(1)
				switch name {
				case "config_get":
					return view
				case "config_preview":
					if !reflect.DeepEqual(args, preview) {
						t.Errorf("changed preview: %v", args)
					}
					return view
				case "capture_preflight":
					return toolJSON{"targetMode": "include", "packageCount": 4, "ready": true, "backend": "vpn"}
				default:
					t.Errorf("unexpected phone call: %s", name)
					return nil
				}
			}), profile)
			if got := recordCall(t, c, "config_get", toolJSON{}); !reflect.DeepEqual(got, view) {
				t.Fatalf("saved selection confused with preview: %v", got)
			}
			got := recordCall(t, c, "config_preview", preview)
			warning, _ := got["mcpUnpinWarning"].(toolJSON)
			if warning["code"] != "package_count_over_limit" || warning["maxApps"] != float64(3) || warning["message"] == nil {
				t.Fatalf("missing scope warning: %v", got)
			}
			delete(got, "mcpUnpinWarning")
			if !reflect.DeepEqual(got, view) {
				t.Fatalf("changed phone response: %v", got)
			}
			check := recordCall(t, c, "capture_preflight", toolJSON{})
			if !reflect.DeepEqual(check["mcpUnpinWarning"], warning) || check["ready"] != true || check["blocker"] != nil || calls.Load() != 3 {
				t.Fatalf("unexpected preflight or extra calls: %v, calls=%d", check, calls.Load())
			}
		})
	}
}

func TestUnpinWarningScopeSources(t *testing.T) {
	all := toolJSON{"target": toolJSON{"mode": "all", "packages": []any{}}}
	for _, tc := range []struct {
		name string
		out  toolJSON
		code string
	}{
		{"config_get", toolJSON{"config": all}, "all_apps"},
		{"config_preview", toolJSON{"config": all, "change": toolJSON{"patch": toolJSON{"groups": []any{}}}}, ""},
		{"capture_preflight", toolJSON{"targetMode": "include", "packageCount": 3.0, "status": toolJSON{"targetMode": "all"}}, ""},
		{"capture_preflight", toolJSON{"targetMode": "exclude", "ready": false, "blocker": "packets_require_single_app"}, "exclude_mode"},
		{"capture_preflight", toolJSON{"targetMode": "all", "backend": "ecapture"}, ""},
		{"capture_preflight", toolJSON{"ready": true}, ""},
		{"capture_status", toolJSON{"targetMode": "all", "backend": "tproxy"}, "all_apps"},
		{"capture_status", toolJSON{"targetMode": "include", "packageCount": 1.0}, ""},
		{"capture_apps", toolJSON{"targetMode": "all"}, ""},
	} {
		before, _ := json.Marshal(tc.out)
		addUnpinScopeWarning(tc.name, tc.out)
		warning, exists := tc.out["mcpUnpinWarning"].(toolJSON)
		if exists != (tc.code != "") || exists && warning["code"] != tc.code {
			t.Errorf("%s %s: want %q, got %v", tc.name, before, tc.code, warning)
		}
		delete(tc.out, "mcpUnpinWarning")
		if after, _ := json.Marshal(tc.out); string(after) != string(before) {
			t.Errorf("%s changed response: %s -> %s", tc.name, before, after)
		}
	}
}

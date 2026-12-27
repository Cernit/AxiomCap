package main

import (
	"encoding/json"
	"maps"
	"slices"
	"testing"

	"dev.axiomcap/remote"
	"dev.axiomcap/remote/contracttest"
)

func TestPhoneOperationAndConfigurationContract(t *testing.T) {
	d := setupWorkspace(t)
	p := d.pair("mcp")
	var caps remoteCapabilities
	d.post(p, "capabilities", "{}", 200, &caps)
	// These operations are advertised only when an installed contribution
	// of the matching kind has already been enabled on the device.
	for _, name := range analysisTools {
		if !slices.Contains(caps.Operations, name) && slices.Contains([]string{"plugin_tool", "plugin_inspect", "plugin_transform", "plugin_session"}, name) {
			caps.Operations = append(caps.Operations, name)
		}
	}
	contracttest.Operations(t, "../docs/design/remote-v1.yaml", caps.Operations)
	if !slices.Equal(caps.Sources, remote.ReadSources()) {
		t.Fatal(caps.Sources)
	}
	for _, domain := range append([]string{""}, caps.ConfigDomains...) {
		var view struct {
			Config map[string]json.RawMessage `json:"config"`
		}
		d.post(p, "config_get", map[string]string{"domain": domain}, 200, &view)
		want := remote.ConfigFields(domain)
		slices.Sort(want)
		if got := slices.Sorted(maps.Keys(view.Config)); !slices.Equal(got, want) {
			t.Fatalf("domain %q: got %v, want %v", domain, got, want)
		}
	}
}

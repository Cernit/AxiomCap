package main

import (
	"net/http"
	"strings"
	"testing"
)

func TestNetworkPluginPresets(t *testing.T) {
	e := newEngine()
	c := installTestPlugin(t, e, bundled(t, "weak-network"))
	c.Config = Config{Backend: "vpn", Target: "probe"}
	for preset, want := range map[string]networkProfile{
		"弱网":    {DelayMs: 400, JitterMs: 100, UpKiB: 32, DownKiB: 128},
		"高延迟":   {DelayMs: 1500, JitterMs: 300},
		"上传受限":  {UpKiB: 16},
		"间歇中断":  {DropPercent: 30},
		"等待后断开": {DropPercent: 100, StallMs: 15000},
	} {
		setNetwork(t, e, c, pluginScope{}, map[string]any{"mode": preset, "delayMs": 1.0})
		if got := e.plugins.network.profile; got != want {
			t.Errorf("%s: got %+v, want %+v", preset, got, want)
		}
	}
	for _, input := range []any{nil, "20", -1.0, 0.5, 30001.0} {
		c.Action = "settings"
		c.Plugin.Values = map[string]any{"mode": "自定义", "delayMs": input}
		if _, err := e.pluginCommand(c); err == nil {
			t.Errorf("invalid custom delay %v", input)
		}
	}
}

func TestNetworkPluginLifetime(t *testing.T) {
	e := newEngine()
	c := installTestPlugin(t, e, bundled(t, "weak-network"))
	c.Config = Config{Mode: "debug", Backend: "vpn", Target: "probe"}
	c.Action = "settings"
	c.Plugin.Values = map[string]any{"mode": "上传受限"}
	c.Plugin.Scope = pluginScope{Path: "/items"}
	pluginCall(t, e, c)
	c.Action = "enable"
	if _, err := e.pluginCommand(c); err == nil {
		t.Fatal("enabled without seeing the profile")
	}
	stale := prepareNetwork(t, e, c)
	ready := prepareNetwork(t, e, c)
	if _, err := e.pluginCommand(stale); err == nil || e.plugins.network != nil {
		t.Fatal("approved an obsolete preview")
	}
	if list := pluginCall(t, e, ready); !strings.Contains(list, `"NetworkProfile"`) || !strings.Contains(list, `"Enabled":true`) {
		t.Fatal(list)
	}
	// Even a registry write by an unrelated plugin cannot make the grant persistent.
	pluginCall(t, e, installTestPlugin(t, e, examplePlugin(t, "passive")))
	reopened := newEngine()
	pluginCall(t, reopened, command{Action: "open", Path: e.plugins.dir})
	p, _ := reopened.plugins.find(c.ID)
	if reopened.plugins.network != nil || p.saved.Enabled || p.saved.Values["mode"] != "上传受限" || p.saved.Scope.Path != "/items" {
		t.Fatal("unexpected persisted network state", p.saved)
	}
	e.switchMode(c.Config)
	req, _ := http.NewRequest("GET", "http://api.test/items", nil)
	check := func(app string, want bool) {
		t.Helper()
		got := e.plugins.simulate(flow{App: app}, req, e.session)
		if (got != nil) != want || got != nil && got.UpKiB != 16 {
			t.Fatal(app, got)
		}
	}
	check("probe", true)
	check("other", false)
	e.rules(nil)
	check("probe", true)
	e.switchMode(c.Config)
	check("probe", false)
	if _, err := e.pluginCommand(ready); err == nil {
		t.Fatal("reused previous grant")
	}
	for _, next := range []Config{
		{Mode: "off"}, {Mode: "guard", Backend: "vpn"},
		{Mode: "debug", Backend: "ecapture", Target: "probe"},
		{Mode: "debug", Backend: "vpn", Target: "other"},
		{Mode: "debug", Backend: "tproxy", Target: "probe"},
	} {
		e.switchMode(Config{Mode: "off"})
		pluginCall(t, e, prepareNetwork(t, e, c))
		e.switchMode(next)
		check("probe", false)
		e.switchMode(c.Config)
		check("probe", false)
	}
	stale = prepareNetwork(t, e, c)
	e.switchMode(c.Config)
	if _, err := e.pluginCommand(stale); err == nil {
		t.Fatal("activated after session changed")
	}
	pluginCall(t, e, prepareNetwork(t, e, c))
	check("probe", true)
	c.Action = "remove"
	pluginCall(t, e, c)
	check("probe", false)
}

func TestNetworkPluginBoundaries(t *testing.T) {
	const manifest = `{"id":"test.net","name":"Net","version":"1.0.0","apiVersion":1,"permissions":["network.shape"],"contributes":{"networkProfiles":[{"id":"test"}]}}`
	raw := func(m, js string) []byte { return pluginZip(t, "manifest.json", m, "main.js", js) }
	for _, m := range []string{
		strings.Replace(manifest, "network.shape", "request.write", 1),
		strings.Replace(manifest, `"network.shape"`, `"network.shape","request.url.read"`, 1),
		strings.Replace(manifest, `{"id":"test"}`, `{"id":"test"},{"id":"second"}`, 1),
		strings.Replace(manifest, `"networkProfiles"`, `"tools":[{"id":"tool"}],"networkProfiles"`, 1),
	} {
		if _, err := parsePlugin(raw(m, "// test")); err == nil {
			t.Fatal("accepted", m)
		}
	}
	e := newEngine()
	c := installTestPlugin(t, e, bundled(t, "weak-network"))
	c.Action = "previewNetwork"
	for _, cfg := range []Config{{Backend: "vpn"}, {Backend: "ecapture", Target: "probe"}} {
		c.Config = cfg
		if _, err := e.pluginCommand(c); err == nil {
			t.Fatal("accepted unscoped or read-only", cfg)
		}
	}
	e.switchMode(Config{Mode: "debug", Backend: "ecapture", Target: "probe"})
	c.Session = e.session
	if _, err := e.pluginCommand(c); err == nil {
		t.Fatal("allowed read-only capture")
	}
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Target: "probe"})
	for _, value := range []string{
		"null", "{}", "{delayMs:1.5}", "{upKiB:-1}", "{downKiB:65537}", "{delayMs:30001}", "{jitterMs:-1}",
		"{jitterMs:10001}", "{dropPercent:101}", "{stallMs:1}", "{dropPercent:1,stallMs:60001}",
		"{delayMs:5,app:'other'}", "{delayMs:1,dropPercent:NaN}", "{delayMs:1,host:'other'}",
		"{delayMs:1,stallMs:5}", "{delayMs:1,upKiB:'slow'}",
	} {
		bad := installTestPlugin(t, e, raw(manifest, `axiom.registerNetworkProfile("test",()=> (`+value+`));`))
		bad.Action, bad.Session = "previewNetwork", e.session
		if _, err := e.pluginCommand(bad); err == nil || e.plugins.network != nil {
			t.Fatal("accepted", value)
		}
	}
	// The handler gets no request, URL, storage, or session. Confirmation
	// must apply the precise profile previewed even with a random value.
	c = installTestPlugin(t, e, raw(manifest, `axiom.registerNetworkProfile("test",function() {
		if (arguments.length || axiom.storage || axiom.session) throw Error();
		return {delayMs:1+Math.floor(Math.random()*29999)};
	})`))
	ready := prepareNetwork(t, e, c)
	want := e.plugins.preview.profile
	pluginCall(t, e, ready)
	if e.plugins.network.profile != want {
		t.Fatal("preview changed")
	}
	c.Action = "settings"
	pluginCall(t, e, c)
	if e.plugins.network != nil {
		t.Fatal("settings kept old grant")
	}
}

func TestNetworkBeforeLocalResponse(t *testing.T) {
	r := setup(t)
	localTestProvider(t, r.Engine, "按顺序，最后一项重复")
	c := installTestPlugin(t, r.Engine, bundled(t, "weak-network"))
	setNetwork(t, r.Engine, c, pluginScope{App: "probe"}, map[string]any{"mode": "自定义", "dropPercent": 100.0})
	r.rules([]Rule{rule("block", "/items")})
	if got := <-r.fetch(t.Context(), "/items"); got.code != 403 {
		t.Fatal(got)
	}
	r.rules(nil)
	if got := <-r.fetch(t.Context(), "/items"); got.code != 0 {
		t.Fatal(got)
	}
	setNetwork(t, r.Engine, c, pluginScope{App: "probe"}, map[string]any{"mode": "自定义", "delayMs": 25.0})
	if got := <-r.fetch(t.Context(), "/items"); got.code != 200 || r.count.Load() != 0 {
		t.Fatal(got)
	}
	x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "本地应答" })
	if x.Simulation == nil || x.Simulation.DelayMs != 25 || x.Duration < 25 || x.Code != 0 {
		t.Fatal(x)
	}
}

func TestNetworkGrantReplacementAndRevocation(t *testing.T) {
	r := setup(t)
	c := installTestPlugin(t, r.Engine, bundled(t, "weak-network"))
	scope := pluginScope{App: "probe"}
	settings := map[string]any{"mode": "自定义", "dropPercent": 100.0}
	setNetwork(t, r.Engine, c, scope, settings)
	replacement := pluginZip(t, "manifest.json", `{"id":"dev.axiomcap.weak-network","name":"Next","version":"2.0.0","apiVersion":1,
		"permissions":["network.shape"],"contributes":{"networkProfiles":[{"id":"next"}]}}`,
		"main.js", `axiom.registerNetworkProfile("next",()=>({upKiB:1}))`)
	next := installTestPlugin(t, r.Engine, replacement)
	if r.plugins.network != nil {
		t.Fatal("replacement kept grant")
	}
	pluginCall(t, r.Engine, prepareNetwork(t, r.Engine, next))
	next.Action = "rollback"
	pluginCall(t, r.Engine, next)
	if r.plugins.network != nil {
		t.Fatal("rollback kept grant")
	}
	ready := prepareNetwork(t, r.Engine, c)
	pluginCall(t, r.Engine, command{Action: "clearNetwork"})
	if _, err := r.pluginCommand(ready); err == nil {
		t.Fatal("confirmed a cancelled preview")
	}
	setNetwork(t, r.Engine, c, scope, settings)
	c.Action, c.Session = "previewNetwork", r.session
	if _, err := r.pluginCommand(c); err == nil {
		t.Fatal("allowed a second active grant")
	}
	pluginCall(t, r.Engine, command{Action: "clearNetwork"})
	if got := <-r.fetch(t.Context(), "/real"); got.code != 200 {
		t.Fatal(got)
	}
}

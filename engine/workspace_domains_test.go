package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"reflect"
	"slices"
	"strings"
	"testing"
)

func TestConfigDomainMigration(t *testing.T) {
	legacy := map[string]string{
		"backend":      "unrecognized",
		"httpsPolicy":  `{"Bypass":false,"Only":["*.test"],"Exclude":null}`,
		"rules":        `[null,{"Action":"request","ID":"a","Host":"A.Test.","Enabled":true},{"Action":"allow","ID":"b","Host":"b.test"},{"Action":"response","ID":"c","CaptureSession":"tmp"}]`,
		"scope":        `[{"Address":"test","Children":true}]`,
		"presets":      `[{},{"Name":"search","Scope":true,"Minutes":15,"Order":"DURATION","Selected":"secret","Text":{"Term":"find","Field":"requestBody","IDs":["secret"]}}]`,
		"scripts":      `[{"ID":"broken","Action":"request","Name":"broken","Source":"if(","Enabled":true},{"ID":"both","Action":"response","Name":"two","Enabled":true,"PacketPlugin":{"Request":{"Headers":[],"Body":"","Source":"hidden()"},"Response":{"Headers":[{"Kind":"headerLine","Key":"x-key","Index":2,"Value":"ok"}]}}}]`,
		"rewriteOrder": `{"request":["plugin:old.catalog","script:both","script:both"],"response":["script:both","plugin:old.catalog"]}`,
	}
	w, _ := importDomains(legacy, nil)
	if *w.slot("backend").saved.Backend != "vpn" || !*w.slot("https").saved.HTTPS.Bypass {
		t.Fatal("unsafe backend or TLS migration")
	}
	if got := *w.slot("rules").saved.Rules; len(got) != 1 || got[0].ID != "a" {
		t.Fatal(got)
	}
	a := w.slot("analysis").saved
	raw, _ := json.Marshal(a)
	if len(*a.Presets) != 1 || strings.Contains(strings.ToLower(string(raw)), "scope") || (*a.Presets)[0].Minutes != 15 || strings.Contains(string(raw), "secret") || (*a.Presets)[0].Text.Term != "find" {
		t.Fatal(string(raw))
	}
	x := w.slot("extensions").saved
	stages := x.activeScripts()
	if len(*x.Scripts) != 2 || len(stages) != 2 || stages[0].ID != "both" || stages[0].Action != "request" || strings.Contains(stages[0].Source, "hidden") || stages[1].Action != "response" || !strings.Contains(stages[1].Source, "x-key") {
		t.Fatal(stages)
	}
	if !slices.Equal(x.Order.Request, []string{"plugin:old.catalog", "script:both", "script:broken"}) {
		t.Fatal(x.Order)
	}
	for _, bad := range []string{"!", "null", "{}", `{"Bypass":false,"Only":[]}`, `{"Bypass":false,"Only":["bad/path"],"Exclude":[]}`} {
		w, _ := importDomains(map[string]string{"httpsPolicy": bad}, nil)
		if !*w.slot("https").saved.HTTPS.Bypass {
			t.Fatal(bad)
		}
	}
}

func saveDomain(t *testing.T, e *Engine, name, patch string, success bool) *workspaceWrite {
	t.Helper()
	raw := `{"expectedRevision":"` + e.workspace.slot(name).revision + `","domain":"` + name + `","patch":` + patch + `}`
	value, err := e.workspaceCommand(command{Op: "workspacePrepare", Read: json.RawMessage(raw)})
	if err != nil {
		t.Fatal(name, err)
	}
	plan := value.(*workspaceWrite)
	if _, err = e.workspaceCommand(command{Op: "workspaceFinish", ID: plan.Revision, Confirmed: success}); err != nil {
		t.Fatal(err)
	}
	return plan
}

func TestConfigLiveProjections(t *testing.T) {
	e := setupWorkspace(t).e
	defer e.switchMode(Config{Mode: "off"})
	e.switchMode(Config{Mode: "debug", Target: "dev.original", Backend: "vpn"})
	const rules = `{"rules":[{"ID":"break","Action":"request","Host":"a.test","Enabled":true}]}`
	base := e.workspace.slot("rules").revision
	saveDomain(t, e, "rules", rules, false)
	if e.workspace.slot("rules").revision != base || len(e.cfg.Rules) != 0 {
		t.Fatal("failed write applied")
	}
	plan := saveDomain(t, e, "rules", rules, true)
	saveDomain(t, e, "backend", `{"backend":"tproxy"}`, true)
	saveDomain(t, e, "https", `{"httpsPolicy":{"Bypass":true,"Only":[],"Exclude":[]}}`, true)
	if len(e.cfg.Rules) != 1 || e.cfg.Rules[0].ID != "break" || e.cfg.Target != "dev.original" || e.cfg.Backend != "vpn" || !e.cfg.TLS.Bypass ||
		e.workspace.slot("rules").effective != plan.Revision || e.workspace.slot("backend").effective == e.workspace.slot("backend").revision {
		t.Fatal(e.cfg)
	}
	e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	saveDomain(t, e, "rules", rules, true)
	saveDomain(t, e, "https", `{"httpsPolicy":{"Bypass":true,"Only":[],"Exclude":[]}}`, true)
	saveDomain(t, e, "extensions", `{"scripts":[{"ID":"quick","Name":"form","Action":"request","Enabled":true,"Source":"hidden()","Changes":[{"Kind":"body","Value":"demo"}]}]}`, true)
	if len(e.cfg.Rules) != 1 || e.cfg.Rules[0].ID != "break" || !e.cfg.TLS.Bypass || len(e.cfg.Scripts) != 1 || !strings.Contains(e.cfg.Scripts[0].Source, "demo") {
		t.Fatal(e.cfg)
	}
	e.switchMode(Config{Mode: "debug", Backend: "ecapture"})
	saveDomain(t, e, "rules", rules, true)
	saveDomain(t, e, "extensions", `{"scripts":[]}`, true)
	if e.workspace.slot("rules").effective != "" || len(e.cfg.Rules) != 0 || e.cfg.Scripts != nil || e.cfg.RewriteOrder != nil {
		t.Fatal("observer mutated")
	}
}

func TestConfigGrantsAndCrossDomainConflicts(t *testing.T) {
	d := setupWorkspace(t)
	web, ai := d.pair("web"), d.pair("mcp")
	d.post(ai, "config_get", `{"domain":"extensions"}`, 200, nil)
	d.post(ai, "config_preview", `{}`, 400, nil)
	var caps remoteCapabilities
	d.post(web, "capabilities", "{}", 200, &caps)
	if !slices.Equal(caps.ConfigDomains, configDomains) {
		t.Fatal(caps)
	}
	var view configView
	d.post(ai, "config_get", `{"domain":"analysis"}`, 200, &view)
	payload := `{"domain":"analysis","expectedRevision":"` + view.Saved + `","patch":{"presets":[{"Name":"query","Order":"OLDEST","Text":{"Term":"ok","Field":"all"}}]}}`
	d.post(web, "config_preview", payload, 200, &view)
	d.post(web, "config_apply", view.Change.configApply, 200, &view)
	var other configView
	d.post(web, "config_get", "{}", 200, &other)
	if other.Change != nil || other.Config.Presets != nil {
		t.Fatal("cross domain disclosure")
	}
	saveDomain(t, d.e, "backend", `{"backend":"ecapture"}`, true)
	raw, err := d.e.workspaceCommand(command{Op: "workspaceTake", ID: web.id, Token: view.Change.ID})
	if err != nil {
		t.Fatal(err)
	}
	plan := raw.(*workspaceWrite)
	if _, err = d.e.workspaceCommand(command{Op: "workspaceFinish", ID: plan.Revision, Confirmed: true}); err != nil {
		t.Fatal(err)
	}
	got := configView{}
	d.post(ai, "config_get", `{"domain":"analysis"}`, 200, &got)
	if got.Change != nil || got.Saved != plan.Revision || got.Effective != got.Saved || !reflect.DeepEqual(plan.Config, got.Config) {
		t.Fatal(got)
	}
	d.post(web, "config_preview", payload, 409, nil)
}

func TestConfigRejectsMixedOrUnsafeEdits(t *testing.T) {
	d := setupWorkspace(t)
	web := d.pair("web")
	for domain, invalid := range map[string][]string{
		"backend":    {`{"backend":"tproxy","rules":[]}`, `{"backend":"vpn","observerPort":12}`, `{"backend":"bad"}`},
		"https":      {`{"httpsPolicy":{"Only":[],"Exclude":[]}}`, `{"httpsPolicy":{"Only":["https://bad"],"Exclude":[],"Bypass":true}}`},
		"rules":      {`{"rules":[{"ID":"x","Action":"allow","CaptureSession":"x"}]}`, `{"rules":[{"ID":"x","Action":"block","Host":"a.test"}]}`, `{"rules":[{"ID":"x","Action":"response","Code":605}]}`},
		"extensions": {`{"scripts":[{"ID":"a","Name":"code","Enabled":true,"Source":"return","Action":"response"}]}`, `{"scripts":[{"ID":"a","Name":"code","Source":"if(","Action":"response"}]}`, `{"scripts":[{"ID":"a","Name":"code","Action":"request","Changes":[{"Kind":"header","Key":"Cookie"}]}]}`},
		"analysis":   {`{"presets":[{"Name":"test","IDs":["x"]}]}`, `{"scope":[{"Address":"a.test"}]}`, `{"presets":[{"Name":"test","Scope":true}]}`, `{"presets":[{"Name":"a","Text":{"Term":"[","Field":"all","Regex":true}}]}`},
		"sources":    {`{"sources":[{"url":"file:///dir","key":"a"}]}`, `{"sources":[{"url":"https://a.test/list","key":"x","catalog":{}}]}`},
	} {
		for _, patch := range invalid {
			d.post(web, "config_preview", `{"domain":"`+domain+`","expectedRevision":"`+d.e.workspace.slot(domain).revision+`","patch":`+patch+`}`, 400, nil)
		}
	}
}

func TestConfigPluginOrderWhileLoading(t *testing.T) {
	d := startRemoteTest(t)
	e := d.e
	_, err := e.workspaceCommand(command{Op: "workspaceLoad", Read: json.RawMessage(`{"Values":{"rewriteOrder":"{\"response\":[\"plugin:old.catalog\"]}"}}`)})
	if err != nil {
		t.Fatal(err)
	}
	plan := saveDomain(t, e, "extensions", `{"scripts":[{"ID":"s","Name":"script","Action":"response","Source":"return"}]}`, true)
	if !slices.Equal(plan.Config.Order.Response, []string{"plugin:old.catalog", "script:s"}) {
		t.Fatal(plan.Config.Order)
	}
	q := configPreview{Expected: plan.Revision, Domain: "extensions", Patch: configFields{Order: &rewriteOrder{Request: []string{}, Response: []string{"script:s"}}}}
	if _, err = e.prepareConfig(q, true); err != errReadBusy {
		t.Fatal(err)
	}
	if err = e.plugins.open(t.TempDir()); err != nil {
		t.Fatal(err)
	}
	plan, err = e.prepareConfig(q, true)
	if err != nil || !slices.Equal(plan.Config.Order.Response, []string{"script:s"}) {
		t.Fatal(plan, err)
	}
}

func TestConfigSourcesAndPreviewEvidence(t *testing.T) {
	key := base64.StdEncoding.EncodeToString(make([]byte, 32))
	source := subscription{URL: "https://a.test/path/index.json", Key: key}
	if !source.valid() {
		t.Fatal(source)
	}
	for _, bad := range []string{"http://a.test/index", "https://a.test:65536/index", "https://a.test/../index", "https://user@a.test/index", "https://a.test/index?"} {
		if (subscription{URL: bad, Key: key}).valid() {
			t.Fatal(bad)
		}
	}
	raw := []byte(`{"Rule":{"Action":"block","Host":"A.TEST.","Method":"get","Path":"/path"},"Samples":[{"Host":"a.test","Method":"GET","Path":"/path?x=y"},{"Path":"/path"},{"Host":"a.test","Method":"GET","Path":"/other"}]}`)
	got, err := previewRules(raw)
	if err != nil || !slices.Equal(got.(map[string]any)["results"].([]string), []string{"match", "unknown", "miss"}) {
		t.Fatal(got, err)
	}
}

func TestConfigSubscriptionPlansRequireFreshTrust(t *testing.T) {
	d := setupWorkspace(t)
	e := d.e
	p := d.pair("mcp")
	key := base64.StdEncoding.EncodeToString(make([]byte, 32))
	patch := `{"sources":[{"url":"https://catalog.test/index.json","key":"` + key + `"}]}`
	rev := e.workspace.slot("sources").revision
	preview := `{"domain":"sources","expectedRevision":"` + rev + `","patch":` + patch + `}`
	var view configView
	d.post(p, "config_preview", preview, 200, &view)
	if !view.Change.Patch.refreshing() {
		t.Fatal("must fetch on first use")
	}
	d.post(p, "config_apply", view.Change.configApply, 200, &view)
	raw, err := e.workspaceCommand(command{Op: "workspaceTake", ID: p.id, Token: view.Change.ID})
	if err != nil {
		t.Fatal(err)
	}
	if _, err = e.workspaceCommand(command{Op: "workspaceFinish", ID: raw.(*workspaceWrite).Revision, Confirmed: false}); err != nil {
		t.Fatal(err)
	}
	d.post(p, "config_get", `{"domain":"sources"}`, 200, &view)
	if view.Change.State != "failed" || view.Saved != rev || len(*view.Config.Sources) != 0 {
		t.Fatal(view)
	}
	plan := saveDomain(t, e, "sources", patch, true)
	if !plan.Patch.refreshing() || plan.Config.refreshing() {
		t.Fatal("refresh persisted")
	}
	if saveDomain(t, e, "sources", patch, true).Patch.refreshing() {
		t.Fatal("unchanged source fetched")
	}
	rotated := strings.Replace(patch, key, base64.StdEncoding.EncodeToString([]byte(strings.Repeat("x", 32))), 1)
	if !saveDomain(t, e, "sources", rotated, false).Patch.refreshing() {
		t.Fatal("rotated key reused catalog")
	}
}

func TestConfigCanonicalScriptPreviewAndActivation(t *testing.T) {
	d := setupWorkspace(t)
	e := d.e
	p := d.pair("web")
	q := configPreview{Domain: "extensions", Expected: e.workspace.slot("extensions").revision}
	script := savedScript{ID: "one", Name: "Demo", Action: "response", Source: strings.Repeat(" ", 6000) + "return"}
	q.Patch.Scripts = &[]savedScript{script}
	// Use the real listener for a request beyond the old 4 KiB JSON limit.
	raw, _ := json.Marshal(q)
	resp, err := http.NewRequest("POST", d.base+"/v1/config_preview", bytes.NewReader(raw))
	if err != nil {
		t.Fatal(err)
	}
	resp.Header.Set("Content-Type", "application/json")
	response, err := p.http.Do(resp)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	var view configView
	if response.StatusCode != 200 || json.NewDecoder(response.Body).Decode(&view) != nil || view.Change == nil {
		t.Fatal(response.StatusCode)
	}
	if (*view.Change.Patch.Scripts)[0].Source != script.Source {
		t.Fatal("truncated")
	}
	payload, _ := json.Marshal(q.Patch)
	q.Expected = saveDomain(t, e, "extensions", string(payload), true).Revision
	script.Enabled = true
	q.Patch.Scripts = &[]savedScript{script}
	if _, err = e.prepareConfig(q, true); err != nil {
		t.Fatal(err)
	}
	(*q.Patch.Scripts)[0].Host = "other.test"
	if _, err = e.prepareConfig(q, true); err != errReadInvalid {
		t.Fatal("changed enabled script", err)
	}
}

func TestRequestDecisionRewrite(t *testing.T) {
	r := setup(t)
	if _, err := r.workspaceCommand(command{Op: "workspaceLoad", Read: json.RawMessage(`{}`)}); err != nil {
		t.Fatal(err)
	}
	const block = `{"ID":"stop","Name":"Skip ads","Action":"request","App":"probe","Host":"api.test","IP":"127.0.0.1","Path":"/ads","Header":"Host: api.test","Enabled":true,"Changes":[{"Kind":"block"}]}`
	const script = `{"ID":"log","Name":"Log","Action":"request","Source":"return","Enabled":true}`
	const allow = `{"ID":"permit","Name":"Allow ads","Action":"request","Host":"api.test","Path":"/ads","Enabled":true,"Changes":[{"Kind":"allow"}]}`
	const patch = `{"scripts":[` + allow + "," + block + "," + script + `]}`
	plan := saveDomain(t, r.Engine, "extensions", patch, true)
	if !slices.Equal(plan.Config.Order.Request, []string{"script:log"}) || len(plan.Config.Order.Response) != 0 {
		t.Fatal("a native action entered the script execution order", plan.Config.Order)
	}
	saveDomain(t, r.Engine, "rules", `{"rules":[{"ID":"bp","Action":"request","Host":"api.test","Path":"/ads","Enabled":true}]}`, true)
	cfg, _, _ := r.config()
	if !cfg.shouldSkipPreconnect(flow{App: "probe", Host: "api.test", IP: "127.0.0.1"}, r.session) {
		t.Fatal("block should suppress the upstream preconnect")
	}
	if got := <-r.fetch(t.Context(), "/ads?x=1"); got.code != 403 || r.count.Load() != 0 {
		t.Fatal("expected local block before breakpoint, allow or origin", got)
	}
	x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已阻断" })
	if x.RuleID != "stop" || x.Ticket != "" || len(x.ScriptRuns) > 0 || x.Sent != nil {
		t.Fatal("unexpected block record", x)
	}
	if got := <-r.fetch(t.Context(), "/feed"); got.code != 200 || r.count.Load() != 1 {
		t.Fatal("unrelated path was affected", got)
	}
	saved, _ := json.Marshal(plan.Config.Scripts)
	reloaded := importExtensions(map[string]string{"scripts": string(saved)})
	if !reflect.DeepEqual(reloaded.activeScripts(), cfg.Scripts) {
		t.Fatal("decision did not survive reload")
	}
	saveDomain(t, r.Engine, "rules", `{"rules":[]}`, true)
	saveDomain(t, r.Engine, "extensions", `{"scripts":[]}`, true)
	if got := <-r.fetch(t.Context(), "/ads"); got.code != 200 || r.count.Load() != 2 {
		t.Fatal("deleted block still active", got)
	}
}

func TestDecisionRewriteValidationAndLifetime(t *testing.T) {
	e := setupWorkspace(t).e
	const item = `{"ID":"one","Name":"Decision","Enabled":true,"Action":"request","Host":"api.test","Changes":[{"Kind":"block"}]}`
	if _, err := e.workspaceRuntime(command{Action: "debug", Read: []byte(`{"Temporary":[` + item + `]}`)}); err == nil {
		t.Fatal("accepted a capture-specific override")
	}
	for _, invalid := range []string{
		strings.Replace(item, "request", "response", 1),
		strings.Replace(item, "api.test", "", 1),
		strings.Replace(item, `"Host"`, `"Source":"hidden()","Host"`, 1),
		strings.Replace(item, `"Host"`, `"IP":"invalid","Host"`, 1),
		strings.Replace(item, `"Host"`, `"Header":"bad name","Host"`, 1),
		strings.Replace(item, `"block"`, `"block","Value":"ignored"`, 1),
		strings.Replace(item, `"block"}`, `"block"},{"Kind":"body"}`, 1),
	} {
		var s savedScript
		if json.Unmarshal([]byte(invalid), &s) != nil || s.normalize() {
			t.Fatal("accepted invalid request decision", invalid)
		}
	}
	runtime := func() Config {
		t.Helper()
		out, err := e.workspaceRuntime(command{Action: "debug"})
		if err != nil {
			t.Fatal(err)
		}
		raw, err := json.Marshal(out)
		if err != nil {
			t.Fatal(err)
		}
		cfg := Config{Mode: "debug", Backend: "vpn"}
		if err := json.Unmarshal(raw, &cfg); err != nil {
			t.Fatal(err)
		}
		return cfg
	}
	defer e.switchMode(Config{Mode: "off"})
	for _, action := range []string{"block", "allow"} {
		patch := `{"scripts":[` + strings.Replace(item, "block", action, 1) + `]}`
		saveDomain(t, e, "extensions", patch, true)
		cfg := runtime()
		if len(cfg.Rules) != 0 || len(cfg.Scripts) != 1 || cfg.Scripts[0].Action != action {
			t.Fatal("unexpected configuration returned to the app", cfg.Scripts, cfg.Rules)
		}
		for range 2 {
			e.switchMode(cfg)
			active, _, _ := e.config()
			if len(active.Rules) != 0 || len(active.Scripts) != 1 || active.Scripts[0].Action != action || !active.Scripts[0].Enabled {
				t.Fatal("capture did not inherit the saved rewrite", active.Scripts, active.Rules)
			}
			e.switchMode(Config{Mode: "off"})
		}
		saveDomain(t, e, "extensions", strings.Replace(patch, "true", "false", 1), true)
		if len(runtime().Scripts) != 0 || len(*e.workspace.slot("extensions").saved.Scripts) != 1 {
			t.Fatal("disabled rewrite should stay saved and inactive")
		}
		// A queued start with the earlier enabled snapshot cannot re-enable the rule.
		cfg.Rules = []Rule{{ID: "override", Action: action, Enabled: true}}
		e.switchMode(cfg)
		active, _, _ := e.config()
		if len(active.Rules) != 0 || len(active.Scripts) != 0 {
			t.Fatal("capture replaced saved state with a stale configuration")
		}
		e.switchMode(Config{Mode: "off"})
		saveDomain(t, e, "extensions", `{"scripts":[]}`, true)
	}
}

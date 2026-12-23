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
		"rules":        `[null,{"Action":"block","ID":"a","Host":"A.Test.","Enabled":true},{"Action":"allow","ID":"b","CaptureSession":"tmp"}]`,
		"scope":        `[{"Address":"test","Children":true}]`,
		"presets":      `[{},{"Name":"search","Minutes":15,"Order":"DURATION","Selected":"secret","Text":{"Term":"find","Field":"requestBody","IDs":["secret"]}}]`,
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
	if len(*a.Presets) != 1 || !*(*a.Scope)[0].Enabled || strings.Contains(string(raw), "secret") || (*a.Presets)[0].Text.Term != "find" {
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
	e.switchMode(Config{Mode: "guard", Target: "guard.test", Backend: "vpn"})
	const rules = `{"rules":[{"ID":"guard","Action":"block","Host":"a.test","Enabled":true},{"ID":"suspended","Action":"block","Path":"/deep","Enabled":true},{"ID":"break","Action":"request","Host":"a.test","Enabled":true}]}`
	base := e.workspace.slot("rules").revision
	saveDomain(t, e, "rules", rules, false)
	if e.workspace.slot("rules").revision != base || len(e.cfg.Rules) != 0 {
		t.Fatal("failed write applied")
	}
	plan := saveDomain(t, e, "rules", rules, true)
	saveDomain(t, e, "backend", `{"backend":"tproxy"}`, true)
	saveDomain(t, e, "https", `{"httpsPolicy":{"Bypass":true,"Only":[],"Exclude":[]}}`, true)
	if len(e.cfg.Rules) != 1 || e.cfg.Rules[0].ID != "guard" || e.cfg.Target != "guard.test" || e.cfg.Backend != "vpn" || e.cfg.TLS.Bypass ||
		e.workspace.slot("rules").effective != plan.Revision || e.workspace.slot("backend").effective == e.workspace.slot("backend").revision {
		t.Fatal(e.cfg)
	}
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Rules: []Rule{{ID: "tmp", Action: "allow"}}})
	saveDomain(t, e, "rules", rules, true)
	saveDomain(t, e, "https", `{"httpsPolicy":{"Bypass":true,"Only":[],"Exclude":[]}}`, true)
	saveDomain(t, e, "extensions", `{"scripts":[{"ID":"quick","Name":"form","Action":"request","Enabled":true,"Source":"hidden()","Changes":[{"Kind":"body","Value":"demo"}]}]}`, true)
	if len(e.cfg.Rules) != 2 || e.cfg.Rules[0].ID != "break" || e.cfg.Rules[1].ID != "tmp" || !e.cfg.TLS.Bypass || len(e.cfg.Scripts) != 1 || !strings.Contains(e.cfg.Scripts[0].Source, "demo") {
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
	d.host(command{Op: "remoteApprove", ID: web.id, ConfigAccess: "edit", ConfigDomains: configDomains})
	d.host(command{Op: "remoteApprove", ID: ai.id, ConfigAccess: "read", ConfigDomains: []string{"analysis"}})
	d.post(ai, "config_get", `{"domain":"extensions"}`, 403, nil)
	d.post(ai, "config_preview", `{}`, 403, nil)
	var caps remoteCapabilities
	d.post(web, "capabilities", "{}", 200, &caps)
	if !slices.Equal(caps.ConfigDomains, configDomains) {
		t.Fatal(caps)
	}
	var view configView
	d.post(ai, "config_get", `{"domain":"analysis"}`, 200, &view)
	payload := `{"domain":"analysis","expectedRevision":"` + view.Saved + `","patch":{"scope":[{"Address":"https://a.test","Exclude":true}],"presets":[{"Name":"query","Order":"OLDEST","Text":{"Term":"ok","Field":"all"}}]}}`
	d.post(web, "config_preview", payload, 200, &view)
	d.post(web, "config_apply", view.Change.configApply, 200, &view)
	var other configView
	d.post(web, "config_get", "{}", 200, &other)
	if other.Change != nil || other.Config.Scope != nil {
		t.Fatal("cross domain disclosure")
	}
	saveDomain(t, d.e, "backend", `{"backend":"ecapture"}`, true)
	raw, err := d.e.workspaceCommand(command{Op: "workspaceDecide", ID: web.id, Token: view.Change.ID, Confirmed: true})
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
	d.host(command{Op: "remoteApprove", ID: web.id, ConfigAccess: "edit", ConfigDomains: configDomains})
	for domain, invalid := range map[string][]string{
		"backend":    {`{"backend":"tproxy","rules":[]}`, `{"backend":"vpn","observerPort":12}`, `{"backend":"bad"}`},
		"https":      {`{"httpsPolicy":{"Only":[],"Exclude":[]}}`, `{"httpsPolicy":{"Only":["https://bad"],"Exclude":[],"Bypass":true}}`},
		"rules":      {`{"rules":[{"ID":"x","Action":"allow","CaptureSession":"x"}]}`, `{"rules":[{"ID":"x","Action":"block"}]}`, `{"rules":[{"ID":"x","Action":"response","Code":605}]}`},
		"extensions": {`{"scripts":[{"ID":"a","Name":"code","Enabled":true,"Source":"return","Action":"response"}]}`, `{"scripts":[{"ID":"a","Name":"code","Source":"if(","Action":"response"}]}`, `{"scripts":[{"ID":"a","Name":"code","Action":"request","Changes":[{"Kind":"header","Key":"Cookie"}]}]}`},
		"analysis":   {`{"presets":[{"Name":"test","IDs":["x"]}]}`, `{"scope":[{"Address":"a.test"},{"Address":"A.test."}]}`, `{"presets":[{"Name":"a","Text":{"Term":"[","Field":"all","Regex":true}}]}`},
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
	d.host(command{Op: "remoteApprove", ID: p.id, ConfigAccess: "edit", ConfigDomains: []string{"sources"}})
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
	raw, err := e.workspaceCommand(command{Op: "workspaceDecide", ID: p.id, Token: view.Change.ID, Confirmed: true})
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
	d.host(command{Op: "remoteApprove", ID: p.id, ConfigAccess: "edit", ConfigDomains: []string{"extensions"}})
	q := configPreview{Domain: "extensions", Expected: e.workspace.slot("extensions").revision}
	script := savedScript{ID: "one", Name: "Demo", Action: "response", Source: strings.Repeat(" ", 6000) + "return"}
	q.Patch.Scripts = &[]savedScript{script}
	// Use the real listener for a request beyond the old 4 KiB JSON limit.
	raw, _ := json.Marshal(q)
	resp, err := http.NewRequest("POST", d.base+"/v1/config_preview", bytes.NewReader(raw))
	if err != nil {
		t.Fatal(err)
	}
	resp.Header.Set("Origin", d.base)
	resp.Header.Set("Authorization", "Bearer "+p.token)
	resp.Header.Set("Content-Type", "application/json")
	response, err := d.http.Do(resp)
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

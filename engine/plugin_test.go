package main

import (
	"archive/zip"
	"bytes"
	"encoding/json"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

const testManifest = `{
"id":"test.axiom.example","version":"1.0.0","name":"Example","apiVersion":1,
"scope":{"host":"api.test","path":"/items"},
"permissions":["request.url.read","request.write","response.body.read","response.write","session.storage"],
"contributes":{"request":[{"id":"q"}],"response":[{"id":"r"}]}}`

const testPluginJS = `axiom.registerRequest("q",ctx=>{
  if ("headers" in ctx.request || "body" in ctx.request) throw Error("observable");
  ctx.request.url += "?page=2";
  axiom.session.set("n", (axiom.session.get("n") || 0)+1);
});
axiom.registerResponse("r",ctx=>{
  if ("headers" in ctx.response) throw Error("observable");
  ctx.response.body = ctx.response.body + axiom.session.get("n");
  ctx.response.status=201;
});`

func pluginZip(t *testing.T, files ...string) []byte {
	t.Helper()
	var buf bytes.Buffer
	w := zip.NewWriter(&buf)
	for i := 0; i < len(files); i += 2 {
		f, err := w.Create(files[i])
		if err != nil {
			t.Fatal(err)
		}
		if _, err = f.Write([]byte(files[i+1])); err != nil {
			t.Fatal(err)
		}
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func bundled(t *testing.T, name string) []byte {
	t.Helper()
	return pluginFromDir(t, filepath.Join("..", "plugins", name))
}

func examplePlugin(t *testing.T, name string) []byte {
	t.Helper()
	return pluginFromDir(t, filepath.Join("..", "examples", "plugins", name))
}

func pluginFromDir(t *testing.T, dir string) []byte {
	t.Helper()
	var parts []string
	for _, file := range []string{"manifest.json", "main.js"} {
		b, err := os.ReadFile(filepath.Join(dir, file))
		if err != nil {
			t.Fatal(err)
		}
		parts = append(parts, file, string(b))
	}
	return pluginZip(t, parts...)
}

func pluginCall(t *testing.T, e *Engine, c command) string {
	t.Helper()
	c.Op = "plugin"
	result, err := e.execute(c, nil)
	if err != nil {
		t.Fatalf("%s: %s", c.Action, err)
	}
	data, err := json.Marshal(result)
	if err != nil {
		t.Fatal(err)
	}
	return string(data)
}

func installTestPlugin(t *testing.T, e *Engine, raw []byte) command {
	t.Helper()
	if e.plugins.dir == "" {
		pluginCall(t, e, command{Action: "open", Path: t.TempDir()})
	}
	p, err := parsePlugin(raw)
	if err != nil {
		t.Fatal(err)
	}
	c := command{Action: "install", ID: p.Manifest.ID, Data: raw, Plugin: pluginOptions{Digest: p.Digest}}
	pluginCall(t, e, c)
	c.Data = nil
	c.Action = "enable"
	return c
}

func TestPluginPackageBoundaries(t *testing.T) {
	z := func(m, s string, extra ...string) []byte {
		return pluginZip(t, append([]string{"manifest.json", m, "main.js", s}, extra...)...)
	}
	for _, raw := range [][]byte{
		[]byte("no zip"), make([]byte, maxPluginPackage+1),
		z(testManifest, testPluginJS, "../foo.js", ""),
		z(testManifest, testPluginJS, "/absolute.js", ""),
		z(testManifest, testPluginJS, "main.js", ""), z(testManifest, testPluginJS, "lib/dex.so", ""),
		z(testManifest, strings.Repeat("a", maxPluginPackage)),
		z(testManifest, "\xff"), z(testManifest, "if ("),
		z(strings.Replace(testManifest, `"apiVersion":1`, `"apiVersion":2`, 1), testPluginJS),
		z(strings.Replace(testManifest, `"apiVersion":1`, `"apiVersion":2,"apiVersion":1`, 1), testPluginJS),
		z(strings.Replace(testManifest, "response.write", "request.headers.read", 1), testPluginJS),
		z(strings.Replace(testManifest, "session.storage", "android.call", 1), testPluginJS),
		z(strings.Replace(testManifest, "/items", "/items?a=1", 1), testPluginJS),
		z(testManifest, testPluginJS, "settings.json", `[{"id":"bad","type":"select","title":"bad","options":[]}]`),
	} {
		if _, err := newEngine().pluginCommand(command{Action: "inspect", Data: raw}); err == nil {
			t.Errorf("accepted %d bytes", len(raw))
		}
	}
	inspect := command{Action: "inspect", Data: z(testManifest, testPluginJS), Plugin: pluginOptions{Digest: strings.Repeat("a", 64)}}
	if _, err := newEngine().pluginCommand(inspect); err == nil {
		t.Fatal("accepted a package with a different digest")
	}
	// Installation never evaluates the module. Registration happens after consent.
	for _, code := range []string{`throw Error("no")`, `while(true) {}`, `require("/etc/hosts")`, `axiom.registerRequest("q",()=>{})`} {
		e := newEngine()
		c := installTestPlugin(t, e, z(testManifest, code))
		if _, err := e.pluginCommand(c); err == nil {
			t.Error("invalid registration", code)
		}
		if e.plugins.list[0].saved.Enabled {
			t.Fatal("enabled")
		}
	}
}

func TestPluginHooksAndLifecycle(t *testing.T) {
	r := setup(t)
	e := r.Engine
	c := installTestPlugin(t, e, pluginZip(t, "manifest.json", testManifest, "main.js", testPluginJS))
	fetch := func(path, origin string, status int, body string) {
		t.Helper()
		got := <-r.fetch(t.Context(), path)
		if got.code != status || got.body != body || <-r.origin != origin {
			t.Fatal(got, e.snapshot(0))
		}
	}
	fetch("/items", "/items", 200, `["oak"]`)
	pluginCall(t, e, c)
	fetch("/items", "/items?page=2", 201, `["oak"]1`)
	fetch("/items", "/items?page=2", 201, `["oak"]2`)
	fetch("/other", "/other", 200, `["oak"]`)
	x := waitFor(t, e, func(x Exchange) bool { return x.Delivered != nil })
	if x.Response.Code != 200 || x.Delivered.Headers.Get("X-Original") != "yes" || x.Request.URL == x.Sent.URL ||
		len(x.ScriptRuns) != 2 || x.ScriptRuns[1].PluginID != c.ID {
		t.Fatal(x)
	}
	r.rules(nil, script("request", "/items", `request.url+="?legacy"`))
	fetch("/items", "/items?legacy", 201, `["oak"]2`)
	r.rules([]Rule{rule("request", "/items")})
	ch := r.fetch(t.Context(), "/items")
	held := pending(t, e)
	if held.ScriptRuns[0].Result != "手动断点优先，已跳过" {
		t.Fatal(held)
	}
	if err := r.resolve(held.Ticket, decision{Action: pass}); err != nil {
		t.Fatal(err)
	}
	if (<-ch).code != 201 || <-r.origin != "/items" {
		t.Fatal("breakpoint")
	}
	r.rules(nil)
	c.Action = "events"
	if log := pluginCall(t, e, c); !strings.Contains(log, "已修改") || strings.Contains(log, "oak") {
		t.Fatal(log)
	}
	cfg, _, _ := e.config()
	req, _ := http.NewRequest("GET", "https://api.test/items", nil)
	hook := cfg.matchScript(flow{Host: "api.test"}, req, 0, "request")
	c.Action = "disable"
	pluginCall(t, e, c)
	if _, _, err := x.runScript(t.Context(), *hook, false); err == nil {
		t.Fatal("obsolete invocation committed")
	}
	fetch("/items", "/items", 200, `["oak"]`)
	c.Action = "enable"
	pluginCall(t, e, c)
	fetch("/items", "/items?page=2", 201, `["oak"]1`)
	old := c
	next := installTestPlugin(t, e, pluginZip(t, "manifest.json", strings.Replace(testManifest, "1.0.0", "2.0.0", 1), "main.js", testPluginJS))
	fetch("/items", "/items", 200, `["oak"]`)
	if _, err := e.pluginCommand(old); err == nil {
		t.Fatal("stale grant accepted")
	}
	next.Action = "rollback"
	if list := pluginCall(t, e, next); !strings.Contains(list, `"version":"1.0.0"`) || e.plugins.list[0].saved.Enabled {
		t.Fatal(list)
	}
	c.Action = "remove"
	pluginCall(t, e, c)
	files, _ := os.ReadDir(e.plugins.dir)
	if len(e.plugins.list) != 0 || len(files) != 1 {
		t.Fatal(files)
	}
}

func TestBusinessPluginExplainsMissingTags(t *testing.T) {
	e := newEngine()
	c := installTestPlugin(t, e, bundled(t, "business"))
	c.Action = "settings"
	c.Plugin.Values = map[string]any{"field": "status", "success": "200", "showOK": false}
	pluginCall(t, e, c)
	c.Action, c.Plugin.Values = "enable", nil
	pluginCall(t, e, c)
	c.Action, c.Session, c.Token = "run", "session", "id"
	c.Plugin.Activation = e.plugins.list[0].activation
	for _, tc := range []struct {
		response    *Message
		tag, detail string
	}{
		{nil, "", "没有原始响应"},
		{&Message{Partial: true}, "", "原始响应不完整"},
		{&Message{Body: []byte{0xff}}, "", "读取为文本"},
		{&Message{}, "", "正文为空"},
		{&Message{Body: []byte("ok")}, "", "不是有效的 JSON"},
		{&Message{Body: []byte(`[]`)}, "", "JSON 对象"},
		{&Message{Body: []byte(`{"code":0,"data":{"status":200}}`)}, "", "顶层没有「status」"},
		{&Message{Body: []byte(`{"status":false}`)}, "", "数字或字符串"},
		{&Message{Body: []byte(`{"status":200}`)}, "", "已关闭「标记成功响应」"},
		{&Message{Body: []byte(`{"status":"E1","msg":"sold out"}`)}, "业务异常 E1", "sold out"},
	} {
		e.put(Exchange{Summary: Summary{ID: c.Token, Session: c.Session}, Response: tc.response})
		c.Plugin.Kind, c.Plugin.Key = "annotations", "status"
		var tag struct{ Text string }
		if raw := pluginCall(t, e, c); json.Unmarshal([]byte(raw), &tag) != nil || tag.Text != tc.tag {
			t.Errorf("%s: unexpected tag %s", tc.detail, raw)
		}
		c.Plugin.Kind, c.Plugin.Key = "inspectors", "detail"
		if panel := pluginCall(t, e, c); !strings.Contains(panel, tc.detail) {
			t.Errorf("expected %s in %s", tc.detail, panel)
		}
	}
}

func TestPluginReadScopesAndPersistence(t *testing.T) {
	manifest := `{"id":"test.analysis","name":"Analyzer","version":"1.0.0","apiVersion":1,
	"permissions":["session.read","response.body.read","request.headers.read","storage"],
	"scope":{"host":"shop.example.test"},
	"contributes":{"inspectors":[{"id":"i"}],"annotations":[{"id":"a"}],
	"decoders":[{"id":"d"}],"encoders":[{"id":"e"}],"tools":[{"id":"t","fields":[{"id":"input","title":"Input","type":"text"}]}],
	"analyzers":[{"id":"s"}],"exporters":[{"id":"x"}]}}`
	js := `const tag=require("lib/tag.js");
	axiom.registerInspector("i",ctx=>({sections:[{json:ctx}]}));
	axiom.registerAnnotation("a",ctx=>({text:tag(ctx.response.body),color:"green"}));
	axiom.registerDecoder("d",(text,ctx)=>({base64:ctx.base64}));
	axiom.registerEncoder("e",text=>text.toUpperCase());
	axiom.registerTool("t",ctx=>{
		const old=axiom.storage.get("last");
		axiom.storage.set("last",ctx.params.input);
		return {sections:[{text:old || axiom.settings.get("initial")}]};
	});
	axiom.registerAnalyzer("s",ctx=>({sections:[{json:ctx.rows}]}));
	axiom.registerExporter("x",ctx=>JSON.stringify(ctx.rows));`
	e := newEngine()
	c := installTestPlugin(t, e, pluginZip(t, "manifest.json", manifest, "main.js", js, "lib/tag.js", `module.exports = text=>JSON.parse(text).items[0].name`,
		"settings.json", `[{"id":"initial","title":"Initial","type":"text","default":"bar"}]`))
	x, _ := e.scriptExchange("")
	x.ID, x.Session, x.Path, x.Method = "id", "session", "/v2/items?page=1", "GET"
	x.Request.Headers.Set("Cookie", "SECRET")
	x.Request.Headers.Set("Authorization", "SECRET")
	x.Request.Body = []byte("SECRET")
	x.Response.Headers.Set("X-Debug", "SECRET")
	x.Comment = "SECRET"
	e.put(x)
	y := x
	y.Host, y.ID = "outside.test", "other"
	e.put(y)
	c.Session, c.Token = x.Session, x.ID
	run := func(kind, key string) string {
		t.Helper()
		c.Action = "run"
		c.Plugin.Activation = e.plugins.list[0].activation
		c.Plugin.Kind, c.Plugin.Key = kind, key
		return pluginCall(t, e, c)
	}
	c.Plugin.Kind, c.Plugin.Key = "inspectors", "i"
	c.Action = "run"
	if _, err := e.pluginCommand(c); err == nil {
		t.Fatal("ran disabled")
	}
	c.Action = "enable"
	pluginCall(t, e, c)
	for _, kind := range []string{"inspectors", "analyzers", "exporters"} {
		s := run(kind, map[string]string{"inspectors": "i", "analyzers": "s", "exporters": "x"}[kind])
		if strings.Contains(s, "SECRET") || strings.Contains(s, "?page") || strings.Contains(s, "outside") || !strings.Contains(s, "/v2/items") ||
			(strings.Contains(s, "Pine") != (kind == "inspectors")) || (kind == "inspectors" && !strings.Contains(s, "accept")) {
			t.Fatal(s)
		}
	}
	if s := run("annotations", "a"); !strings.Contains(s, "Pine") {
		t.Fatal(s)
	}
	c.Token = "other"
	if _, err := e.pluginCommand(c); err == nil {
		t.Fatal("scope bypass")
	}
	c.Data = []byte{255, 0, 127}
	if s := run("decoders", "d"); !strings.Contains(s, "/wB/") {
		t.Fatal(s)
	}
	c.Data = []byte("json")
	if s := run("encoders", "e"); !strings.Contains(s, "SlNPTg==") {
		t.Fatal(s)
	}
	c.Data = nil
	c.Action = "settings"
	c.Plugin.Values = map[string]any{"initial": "first"}
	c.Plugin.Scope = pluginScope{Host: x.Host}
	if list := pluginCall(t, e, c); e.plugins.list[0].saved.Enabled {
		t.Fatal(list)
	}
	c.Action = "enable"
	pluginCall(t, e, c)
	c.Plugin.Values = map[string]any{"input": "private"}
	if s := run("tools", "t"); !strings.Contains(s, "first") {
		t.Fatal(s)
	}
	dir := e.plugins.dir
	e = newEngine()
	if list := pluginCall(t, e, command{Action: "open", Path: dir}); strings.Contains(list, "private") {
		t.Fatal(list)
	}
	if s := run("tools", "t"); !strings.Contains(s, "private") {
		t.Fatal(s)
	}
	c.Action = "clear"
	pluginCall(t, e, c)
	if len(e.plugins.list[0].saved.Storage) > 0 {
		t.Fatal("private storage retained")
	}
}

func TestPluginInvalidEditsFailOpen(t *testing.T) {
	r := setup(t)
	for _, code := range []string{
		"ctx.request.url='https://other.example.test/'",
		"ctx.request.headers={cookie:'secret'}",
		"ctx.request.body='ungranted'",
		"throw Error('secret')",
		"while(true){}",
		"return Promise.resolve(1)",
		"axiom.session.set('id','x'.repeat(20000))",
	} {
		c := installTestPlugin(t, r.Engine, pluginZip(t, "manifest.json", testManifest, "main.js",
			"axiom.registerRequest('q',ctx=>{"+code+"});axiom.registerResponse('r',ctx=>{});"))
		pluginCall(t, r.Engine, c)
		if got := <-r.fetch(t.Context(), "/items"); got.code != 200 || <-r.origin != "/items" || got.body != "[\"oak\"]" {
			t.Fatal(got)
		}
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, x := range r.rows {
		if x.Sent != nil || x.Delivered != nil || len(x.ScriptRuns) != 2 || !strings.Contains(x.ScriptRuns[0].Result, "保留原文") {
			t.Fatal(x)
		}
	}
}

func TestPluginConcurrentRevocation(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug"})
	c := installTestPlugin(t, e, pluginZip(t, "manifest.json", testManifest, "main.js", testPluginJS))
	pluginCall(t, e, c)
	cfg, session, _ := e.config()
	req, _ := http.NewRequest("GET", "https://api.test/items", nil)
	var group sync.WaitGroup
	for range 2 {
		group.Go(func() {
			for range 15 {
				s := cfg.matchScript(flow{Host: "api.test"}, req, 0, "request")
				if s != nil {
					x, _ := e.scriptExchange("")
					x.Session = session
					x.applyScript(t.Context(), s, "")
				}
			}
		})
	}
	for range 3 {
		c.Action = "disable"
		pluginCall(t, e, c)
		c.Action = "enable"
		pluginCall(t, e, c)
	}
	group.Wait()
	for _, mode := range []Config{{Mode: "debug", Backend: "ecapture"}, {Mode: "off"}} {
		e.switchMode(mode)
		cfg, _, _ = e.config()
		if cfg.matchScript(flow{Host: "api.test"}, req, 0, "request") != nil {
			t.Fatal(mode)
		}
	}
}

func TestPluginOrderAndLimitedWrite(t *testing.T) {
	r := setup(t)
	var last command
	for _, id := range []string{"first", "second"} {
		m := strings.Replace(testManifest, "test.axiom.example", "test."+id, 1)
		m = strings.Replace(m, "request.url.read", "request.headers.read", 1)
		code := "axiom.registerRequest('q',ctx=>{if('url' in ctx.request || 'body' in ctx.request) throw Error(); ctx.request.headers['x-owner']='" + id + "'});" +
			"axiom.registerResponse('r',ctx=>{ctx.response.body='" + id + "'});"
		last = installTestPlugin(t, r.Engine, pluginZip(t, "manifest.json", m, "main.js", code))
		pluginCall(t, r.Engine, last)
	}
	for _, id := range []string{"first", "second"} {
		path := "/items?private=" + id
		if got := <-r.fetch(t.Context(), path); got.body != id || <-r.origin != path {
			t.Fatal(got)
		}
		x := waitFor(t, r.Engine, func(x Exchange) bool { return x.Path == path && x.Delivered != nil })
		if x.Sent == nil || x.Sent.Headers.Get("X-Owner") != id || x.Request.Headers.Get("X-Owner") != "" || x.Sent.URL != x.Request.URL {
			t.Fatal(x)
		}
		last.Action = "up"
		pluginCall(t, r.Engine, last)
	}
	e := newEngine()
	pluginCall(t, e, command{Action: "open", Path: r.plugins.dir})
	if e.plugins.list[0].pkg.Manifest.ID != last.ID || !e.plugins.list[0].saved.Enabled {
		t.Fatal("plugin order or grant lost")
	}
}

func TestPluginPrivateStateIsolationAndStaleWrites(t *testing.T) {
	e := newEngine()
	var old *installedPlugin
	for _, id := range []string{"one", "two"} {
		m := "{\"id\":\"test." + id + "\",\"name\":\"Test\",\"version\":\"1.0.0\",\"apiVersion\":1,\"permissions\":[\"storage\"],\"contributes\":{\"tools\":[{\"id\":\"count\"}]}}"
		c := installTestPlugin(t, e, pluginZip(t, "manifest.json", m, "main.js",
			"axiom.registerTool('count',()=>{const n=(axiom.storage.get('count')||0)+1;axiom.storage.set('count',n);return {sections:[{text:String(n)}]}})"))
		pluginCall(t, e, c)
		c.Action = "run"
		c.Plugin.Kind, c.Plugin.Key = "tools", "count"
		current, _ := e.plugins.find(c.ID)
		c.Plugin.Activation = current.activation
		for _, want := range []string{"1", "2"} {
			old, _ = e.plugins.find(c.ID)
			if got := pluginCall(t, e, c); !strings.Contains(got, "\"text\":\""+want+"\"") {
				t.Fatal(got)
			}
			b := pluginBinding{host: &e.plugins, p: old, kind: "tools"}
			if err := b.commit(pluginOutput{Storage: json.RawMessage("{}")}, "", 0); err != errPluginChanged {
				t.Fatal("overwrote a concurrent commit", err)
			}
		}
	}
}

func TestPluginOutputLimits(t *testing.T) {
	for _, tc := range []struct{ kind, raw string }{
		{"annotations", "{\"text\":\"a\\nb\"}"},
		{"annotations", "{\"text\":\"tag\",\"color\":\"invalid\"}"},
		{"decoders", "{\"base64\":\"--not-a-base64-string\"}"},
		{"exporters", "42"},
		{"inspectors", `{"sections":[{"rows":[null]}]}`},
		{"inspectors", `{"sections":[{"rows":[[]]}]}`},
		{"tools", `{"sections":null}`},
		{"inspectors", "{\"sections\":[{\"rows\":[[1]]}]}"},
		{"inspectors", "{\"sections\":[{\"rows\":[[\"" + strings.Repeat("x", 4097) + "\"]]}]}"},
		{"tools", "{\"sections\":[{\"json\":true,\"code\":\"false\"}]}"},
		{"tools", "{\"type\":\"html\",\"sections\":[]}"},
	} {
		if _, err := pluginResult(tc.kind, []byte(tc.raw)); err == nil {
			t.Errorf("%s accepted invalid output: %.100s", tc.kind, tc.raw)
		}
	}
	var result pluginOutput
	if err := strictJSON([]byte("{\"value\":"+strings.Repeat("[", 40)+strings.Repeat("]", 40)+"}"), &result); err == nil {
		t.Fatal("excessive nesting")
	}
}

func TestMixedRewriteOrder(t *testing.T) {
	r := setup(t)
	c := installTestPlugin(t, r.Engine, pluginZip(t, "manifest.json", testManifest, "main.js", testPluginJS))
	pluginCall(t, r.Engine, c)
	req := script("request", "/items", `request.url += "?script"`)
	resp := script("response", "/items", `response.status = 202`)
	// Namespaces must stay independent even with identical IDs.
	req.ID, resp.ID = c.ID, c.ID
	s, p := "script:"+c.ID, "plugin:"+c.ID
	cfg := Config{Mode: "debug", Scripts: []Script{req, resp}, RewriteOrder: map[string][]string{
		"request":  {"plugin:removed", p, s},
		"response": {s, p},
	}}
	check := func(path string, status int, body string) {
		t.Helper()
		r.updateRules(cfg)
		got := <-r.fetch(t.Context(), "/items")
		if origin := <-r.origin; origin != path || got.code != status || got.body != body {
			t.Fatalf("origin %q, response %+v", origin, got)
		}
	}
	check("/items?page=2", 202, `["oak"]`)
	cfg.RewriteOrder["request"], cfg.RewriteOrder["response"] = []string{s, p}, []string{p, s}
	check("/items?script", 201, `["oak"]1`)
	// A no-op or failure is final for its stage.
	cfg.Scripts[0].Source = "return"
	check("/items", 201, `["oak"]1`)
	cfg.Scripts[0].Source = "throw Error()"
	check("/items", 201, `["oak"]1`)
	cfg.Scripts[0].Enabled = false
	check("/items?page=2", 201, `["oak"]2`)
	c.Action = "disable"
	pluginCall(t, r.Engine, c)
	check("/items", 202, `["oak"]`)
}

func TestPackageScript(t *testing.T) {
	r := setup(t)
	for _, s := range []Script{
		script("request", "/items", `if (response !== null || context.stage !== "request") throw Error()
			request.url += "?page=2"; console.log(request.url); return 1 //`),
		script("response", "/items", `if (context.app !== "probe" || !Object.isFrozen(request.headers) ||
			'partial' in request || request.url.endsWith("?page=2")) throw Error()
			response.headers["x-array"] = ["one", "two"]
			response.status = 201; response.body += "!"`),
	} {
		data, err := packageScript(s)
		if err != nil {
			t.Fatal(err)
		}
		second, err := packageScript(s)
		if err != nil || !bytes.Equal(data, second) {
			t.Fatal("same script produced a different package", err)
		}
		p, err := parsePlugin(data)
		if err != nil || len(p.Files) != 2 || p.Manifest.Scope.Path != s.Path ||
			p.Manifest.allows("storage") || p.Manifest.allows("request.write") != (s.Action == "request") ||
			p.Manifest.allows("response.write") != (s.Action == "response") {
			t.Fatal(p, err)
		}
		c := installTestPlugin(t, r.Engine, data)
		pluginCall(t, r.Engine, c)
	}
	if got := <-r.fetch(t.Context(), "/items"); got.code != 201 || got.body != `["oak"]!` || <-r.origin != "/items?page=2" {
		t.Fatal(got)
	}
	if got := <-r.fetch(t.Context(), "/other"); got.code != 200 || got.body != `["oak"]` || <-r.origin != "/other" {
		t.Fatal(got)
	}
	if _, err := packageScript(script("request", "", "const =")); err == nil {
		t.Fatal("packaged invalid script")
	}
}

func TestPluginIntegerFields(t *testing.T) {
	for _, spec := range []string{
		`"type":"integer"`, `"type":"integer","max":-1`, `"type":"integer","max":2147483648`,
		`"type":"integer","max":100,"default":1.5`, `"type":"integer","max":100,"default":101`,
		`"type":"text","max":5`,
	} {
		raw := pluginZip(t, "manifest.json", testManifest, "main.js", testPluginJS,
			"settings.json", `[{"id":"value","title":"N",`+spec+`}]`)
		if _, err := parsePlugin(raw); err == nil {
			t.Error("invalid field", spec)
		}
	}
}

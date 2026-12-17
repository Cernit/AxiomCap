package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
)

func bundled(t *testing.T, name string) []byte {
	t.Helper()
	var parts []string
	for _, file := range []string{"manifest.json", "main.js"} {
		b, err := os.ReadFile(filepath.Join("..", "plugins", name, file))
		if err != nil {
			t.Fatal(err)
		}
		parts = append(parts, file, string(b))
	}
	return pluginZip(t, parts...)
}

func fieldIDs(x Exchange) []string {
	var ids []string
	for _, f := range x.Findings {
		ids = append(ids, f.ID)
	}
	slices.Sort(ids)
	return ids
}

func TestPassiveAutomaticScopeAndArchive(t *testing.T) {
	r := setup(t)
	c := installTestPlugin(t, r.Engine, bundled(t, "passive"))
	c.Action = "settings"
	c.Plugin.Scope = pluginScope{Host: "api.test", Path: "/items"}
	pluginCall(t, r.Engine, c)
	c.Action = "enable"
	pluginCall(t, r.Engine, c)
	<-r.fetch(t.Context(), "/other")
	<-r.fetch(t.Context(), "/items?password=do-not-store&phone=1234")
	x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已完成" && x.Scan == "done" && x.scanPhase == 3 })
	if got := strings.Join(fieldIDs(x), ","); got != "clearHttp,queryPrivate,querySecret" || r.count.Load() != 2 {
		t.Fatal(got, r.count.Load())
	}
	if x.Findings[0].Severity != "medium" {
		t.Fatal(x.Findings)
	}
	b, _ := json.Marshal(x.Findings)
	if !strings.Contains(string(b), "被动安全检查") || strings.Contains(string(b), "do-not-store") || strings.Contains(string(b), "1234") {
		t.Fatal(string(b))
	}
	if other := waitFor(t, r.Engine, func(x Exchange) bool { return x.Path == "/other" }); other.Scan != "" {
		t.Fatal(other.Scan)
	}
	file := filepath.Join(t.TempDir(), "saved.json")
	if _, err := r.execute(command{Op: "archive", Session: x.Session, Out: file}, nil); err != nil {
		t.Fatal(err)
	}
	e := newEngine()
	if _, err := e.execute(command{Op: "open", Path: file}, nil); err != nil {
		t.Fatal(err)
	}
	if z, _ := e.lookup(x.ID); !slices.Equal(x.Findings, z.Findings) {
		t.Fatal(z)
	}
	c.Action = "disable"
	pluginCall(t, r.Engine, c)
	<-r.fetch(t.Context(), "/items?password=disabled")
	z := waitFor(t, r.Engine, func(x Exchange) bool { return strings.Contains(x.Path, "disabled") && x.State == "已完成" })
	if z.Scan != "" || z.Findings != nil {
		t.Fatal(z)
	}
}

func TestPassiveCookiesBodiesAndBatch(t *testing.T) {
	e := newEngine()
	c := installTestPlugin(t, e, bundled(t, "passive"))
	pluginCall(t, e, c)
	e.switchMode(Config{Mode: "debug", Backend: "ecapture"})
	type tc struct {
		scheme, path, body, resp string
		cookies                  []string
		want                     string
	}
	cases := []tc{
		{"http", "/a", `{"nested":[{"password":"x","device_id":"example"}]}`, `{"password":"b"}`, nil, "clearAuth,clearResponse,clearSecrets,device,password,publicCache"},
		{"https", "/b?token=&pwd=****", `{"password":"***"}`, `{"pwd":null}`, []string{"session=opaque; Secure; HttpOnly; SameSite=Strict", "gone=x; Max-Age=0"}, ""},
		{"https", "/c?%61ccess_token=abc", "", "", []string{"test=opaque; SameSite=None; HttpOnly", "theme=x; Secure"}, "cookieScript,querySecret,sameSite"},
		{"https", "/d", "", "", []string{"session=opaque; HttpOnly"}, "cookiePlain"},
		{"https", "/e?mail=x", "", "Traceback (most recent call last)\n File \"app.py\", line 15", nil, "stackTrace"},
	}
	e.mu.Lock()
	for i, v := range cases {
		x := e.record(flow{Host: "api.test"}, e.session)
		x.Method, x.Path, x.State, x.Code, x.ReadOnly = "POST", v.path, "已完成", 200, true
		x.Request = &Message{Method: x.Method, URL: v.scheme + "://api.test" + v.path, Body: []byte(v.body), Headers: http.Header{"Authorization": {"Bearer hidden"}}}
		x.Response = &Message{Code: 200, Headers: http.Header{"Set-Cookie": v.cookies, "Cache-Control": {"public, max-age=20"}}, Body: []byte(v.resp)}
		if i == 1 {
			x.Response.Partial = true
		}
		e.putLocked(x)
	}
	e.mu.Unlock()
	for _, v := range cases {
		x := waitFor(t, e, func(x Exchange) bool { return x.Path == v.path && x.Scan != "pending" })
		if got := strings.Join(fieldIDs(x), ","); got != v.want || x.Scan != "done" {
			t.Errorf("%s: %s status %s want %s", x.Path, got, x.Scan, v.want)
		}
	}
	e.plugins.mu.RLock()
	defer e.plugins.mu.RUnlock()
	if len(e.plugins.list[0].mem.events) != 1 {
		t.Fatal("expected one VM batch")
	}
}

func TestPassiveIsolatedAndBounded(t *testing.T) {
	raw := bundled(t, "passive")
	p, err := parsePlugin(raw)
	if err != nil {
		t.Fatal(err)
	}
	manifest := p.Files["manifest.json"]
	for _, s := range []string{strings.Replace(manifest, `"passive.run",`, "", 1), strings.Replace(manifest, `"high"`, `"unknown"`, 1)} {
		if _, err := parsePlugin(pluginZip(t, "manifest.json", s, "main.js", p.Files["main.js"])); err == nil {
			t.Fatal("accepted invalid manifest")
		}
	}
	for _, js := range []string{`return ["request-value"]`, `return { secret:ctx.request.url }`, `throw Error("user-data")`, `while(true){}`} {
		r := setup(t)
		c := installTestPlugin(t, r.Engine, pluginZip(t, "manifest.json", manifest, "main.js", `axiom.registerPassive("traffic",ctx=>{`+js+`})`))
		pluginCall(t, r.Engine, c)
		res := <-r.fetch(t.Context(), "/items")
		if res.code != 200 || r.count.Load() != 1 {
			t.Fatal(res)
		}
		x := waitFor(t, r.Engine, func(x Exchange) bool { return x.Scan == "failed" && x.scanPhase == 3 })
		if len(x.Findings) != 0 {
			t.Fatal(x.Findings)
		}
	}
}

func TestPassiveBurstAndEviction(t *testing.T) {
	e := newEngine()
	pluginCall(t, e, installTestPlugin(t, e, bundled(t, "passive")))
	e.switchMode(Config{Mode: "debug"})
	start := time.Now()
	e.mu.Lock()
	for i := 0; i < rowLimit+2; i++ {
		x := e.record(flow{Host: "api.test"}, e.session)
		x.Method, x.Path, x.State = "GET", fmt.Sprint("/a?token=", i), "已完成"
		x.Request = &Message{Method: "GET", URL: "https://api.test" + x.Path}
		e.putLocked(x)
	}
	e.mu.Unlock()
	for time.Since(start) < 8*time.Second {
		e.mu.Lock()
		s := e.passive.running
		e.mu.Unlock()
		if !s {
			break
		}
		time.Sleep(time.Millisecond)
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if len(e.rows) != rowLimit || e.dropped != 2 || e.passive.running {
		t.Fatal(len(e.rows), e.dropped)
	}
	for _, x := range e.rows {
		if x.Scan != "done" || len(x.Findings) != 1 {
			t.Fatal(x.Scan, x.Path, x.Findings)
		}
	}
	t.Logf("checked %d rows in %s", rowLimit, time.Since(start))
}

func TestPassiveRevocationAndSessionIsolation(t *testing.T) {
	e := newEngine()
	plugin := installTestPlugin(t, e, bundled(t, "passive"))
	pluginCall(t, e, plugin)
	e.switchMode(Config{Mode: "debug"})
	row := func(path string) Exchange {
		x := e.record(flow{Host: "api.test"}, e.session)
		x.Method, x.Path, x.State = "GET", path, "已完成"
		x.Request = &Message{Method: x.Method, URL: "https://api.test" + x.Path}
		return x
	}
	old := row("/previous?token=fixture")
	// Revoke after enqueue but before the worker can fetch the batch. Even
	// re-enabling the same package must not revive an older grant.
	e.mu.Lock()
	e.putLocked(old)
	plugin.Action = "disable"
	_, err := e.pluginCommand(plugin)
	if err == nil {
		plugin.Action = "enable"
		_, err = e.pluginCommand(plugin)
	}
	e.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	e.switchMode(Config{Mode: "debug"})
	fresh := row("/new")
	e.put(fresh)
	x := waitFor(t, e, func(x Exchange) bool { return x.ID == old.ID && x.Scan != "pending" })
	if x.Scan != "cancelled" || len(x.Findings) != 0 {
		t.Fatal(x.Scan, x.Findings)
	}
	x = waitFor(t, e, func(x Exchange) bool { return x.ID == fresh.ID && x.Scan == "done" })
	if len(x.Findings) != 0 || x.Session == old.Session {
		t.Fatal(x)
	}
}

func TestPassiveCookieMetadataUsesCaptureTime(t *testing.T) {
	m := &Message{Headers: http.Header{"Set-Cookie": {
		"first=sensitive; Expires=Thu, 01 Jan 1970 00:00:02 GMT; Secure; HttpOnly",
		"second=also-private; Max-Age=100; Expires=Thu, 01 Jan 1970 00:00:01 GMT",
		"erase=deleted; Max-Age=0",
	}}}
	for at, want := range map[int64]int{1500: 2, 2000: 1, 3500: 1} {
		meta := headerMetadata(m, at)
		if n := len(meta["cookies"].([]map[string]bool)); n != want {
			t.Fatal(at, n, meta)
		}
		b, _ := json.Marshal(meta)
		if strings.Contains(string(b), "sensitive") || strings.Contains(string(b), "private") || strings.Contains(string(b), "first") {
			t.Fatal("leaked cookie")
		}
	}
}

func TestPassiveCompressedBatchStaysWithinVMInput(t *testing.T) {
	e := newEngine()
	pluginCall(t, e, installTestPlugin(t, e, bundled(t, "passive")))
	e.switchMode(Config{Mode: "debug"})
	// These JSON bodies compress well, but expand sixfold again in an
	// HTML-safe JSON encoding. One small wire batch can exceed VM input.
	body := compressed(t, "gzip", []byte(`{"password":"test","html":"`+strings.Repeat("<", 60000)+`"}`))
	var ids []string
	e.mu.Lock()
	for range scanBatchSize {
		x := e.record(flow{Host: "api.test"}, e.session)
		x.Method, x.Path, x.State, x.Code = "GET", "/items", "已完成", 200
		x.Request = &Message{Method: "GET", URL: "https://api.test/items"}
		x.Response = &Message{Code: 200, Headers: http.Header{"Content-Encoding": {"gzip"}}, Body: body}
		e.putLocked(x)
		ids = append(ids, x.ID)
	}
	e.mu.Unlock()
	for _, id := range ids {
		x := waitFor(t, e, func(x Exchange) bool { return x.ID == id && x.Scan != "pending" })
		if x.Scan != "done" || !slices.Equal(fieldIDs(x), []string{"password"}) {
			t.Fatal(x.Scan, fieldIDs(x))
		}
	}
}

func TestPassiveSettingsAndRedirects(t *testing.T) {
	e := newEngine()
	c := installTestPlugin(t, e, bundled(t, "passive"))
	c.Action = "settings"
	c.Plugin.Values = map[string]any{"plain": false, "privacy": false, "diagnostics": false, "cookies": false}
	pluginCall(t, e, c)
	c.Action = "enable"
	pluginCall(t, e, c)
	e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	for _, tc := range []struct {
		scheme   string
		code     int
		to, want string
	}{
		{"https", 302, "http://other.test", "downgrade"},
		{"https", 308, "HTTP://other.test", "downgrade"},
		{"https", 200, "http://other.test", ""},
		{"https", 302, "https://other.test", ""},
		{"https", 302, "/relative", ""},
		{"http", 302, "http://other.test", ""},
	} {
		x := e.record(flow{Host: "api.test"}, e.session)
		x.Method, x.Path, x.State, x.Code = "POST", "/meta?mobile=123", "已完成", tc.code
		x.Request = &Message{Method: x.Method, URL: tc.scheme + "://api.test" + x.Path, Body: []byte(`{"device_id":"test"}`)}
		x.Response = &Message{Code: tc.code, Headers: http.Header{"Location": {tc.to}, "Set-Cookie": {"id=fixture"}},
			Body: []byte("Traceback (most recent call last)\n File \"app.py\", line 15")}
		e.put(x)
		got := waitFor(t, e, func(r Exchange) bool { return x.ID == r.ID && r.Scan != "pending" })
		if got.Scan != "done" || strings.Join(fieldIDs(got), ",") != tc.want {
			t.Fatal(tc, got.Scan, fieldIDs(got))
		}
	}
}

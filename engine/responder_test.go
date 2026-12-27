package main

import (
	"net/http"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

func localTestProvider(t *testing.T, e *Engine, mode string) command {
	c := installTestPlugin(t, e, bundled(t, "local-mock"))
	c.Plugin.Scope = pluginScope{Host: "api.test", Path: "/items", Method: "GET"}
	c.Action = "settings"
	c.Plugin.Values = map[string]any{"mode": mode, "steps": `[{"status":503,"body":"busy"},{"status":200,"body":{"ok":true}}]`}
	pluginCall(t, e, c)
	c.Action = "enable"
	pluginCall(t, e, c)
	return c
}

func TestLocalResponderWithoutOrigin(t *testing.T) {
	r := setup(t, rule("request", "/items"), rule("response", "/items"))
	c := localTestProvider(t, r.Engine, "按顺序，最后一项重复")
	for _, want := range []result{{503, "busy"}, {200, `{"ok":true}`}, {200, `{"ok":true}`}} {
		got := <-r.fetch(t.Context(), "/items")
		if got != want {
			t.Fatalf("got %v, want %v", got, want)
		}
	}
	x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "本地应答" && x.DeliveredCode == 503 })
	if r.count.Load() != 0 || x.Code != 0 || x.Response != nil || x.Sent != nil || x.Delivered == nil || x.CanReplay || len(x.ScriptRuns) != 1 || x.ScriptRuns[0].PluginID != c.ID {
		t.Fatal(x, r.count.Load())
	}
	if got := <-r.fetch(t.Context(), "/other"); got.code != 200 || r.count.Load() != 1 {
		t.Fatal(got, r.count.Load())
	}
	r.rules([]Rule{rule("block", "/items")})
	if got := <-r.fetch(t.Context(), "/items"); got.code != 403 || r.count.Load() != 1 {
		t.Fatal(got, r.count.Load())
	}
	c.Action = "disable"
	pluginCall(t, r.Engine, c)
	r.rules(nil)
	if got := <-r.fetch(t.Context(), "/items"); got.code != 200 || r.count.Load() != 2 {
		t.Fatal(got, r.count.Load())
	}
}

func TestLocalResponderValidationAndQuery(t *testing.T) {
	r := setup(t)
	c := localTestProvider(t, r.Engine, "按查询参数")
	for _, i := range []struct {
		path   string
		status int
	}{{"?page=2", 404}, {"?page=3", 200}, {"?page=%32", 404}} {
		if got := <-r.fetch(t.Context(), "/items"+i.path); got.code != i.status {
			t.Fatal(got)
		}
	}
	for _, headers := range []string{`{"Set-Cookie":"cookie"}`, `{"Content-Length":"1"}`, `{"X-A":"bad\r\nX-B: bad"}`, `{"X-Value":"two","x-value":"one"}`} {
		c.Plugin.Values = map[string]any{"headers": headers}
		c.Action = "settings"
		pluginCall(t, r.Engine, c)
		c.Action = "enable"
		pluginCall(t, r.Engine, c)
		if got := <-r.fetch(t.Context(), "/items"); got.code != 502 || r.count.Load() != 0 {
			t.Fatal(got, r.count.Load())
		}
	}
	c.Action = "settings"
	c.Plugin.Scope = pluginScope{}
	pluginCall(t, r.Engine, c)
	c.Action = "enable"
	if _, err := r.pluginCommand(c); err == nil {
		t.Fatal("permitted unrestricted local replies")
	}
}

func TestResponderLargeUploadAndErrorStayLocal(t *testing.T) {
	r := setup(t)
	c := localTestProvider(t, r.Engine, "固定响应")
	c.Action = "settings"
	c.Plugin.Scope.Method = ""
	c.Plugin.Values = map[string]any{"headers": `{"X-Source":"device"}`, "delay": "25", "status": "201", "body": "hello"}
	pluginCall(t, r.Engine, c)
	c.Action = "enable"
	pluginCall(t, r.Engine, c)
	for _, method := range []string{"POST", "HEAD"} {
		body := ""
		if method == "POST" {
			body = strings.Repeat("a", bodyLimit+50)
		}
		req, _ := http.NewRequest(method, r.front.URL+"/items", strings.NewReader(body))
		req.Host = "api.test"
		start := time.Now()
		res, err := r.front.Client().Do(req)
		if err != nil {
			t.Fatal(err)
		}
		res.Body.Close()
		if time.Since(start) < 25*time.Millisecond || res.StatusCode != 201 || res.Header.Get("X-Source") != "device" {
			t.Fatal(res)
		}
	}
	if r.count.Load() != 0 {
		t.Fatal(r.count.Load())
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, x := range r.rows {
		if x.CanReplay || x.Response != nil {
			t.Fatal(x)
		}
	}
}

func TestResponderAndPassiveOnMultiplexedStreams(t *testing.T) {
	for _, protocol := range []string{"HTTP/2", "HTTPS/2", "HTTPS/3"} {
		t.Run(protocol, func(t *testing.T) {
			var upstream atomic.Int32
			r := multiplex(t, protocol, http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				upstream.Add(1)
				w.Header().Set("Set-Cookie", "fixture=value")
				w.Write([]byte("from origin"))
			}), rule("request", "/items"))
			localTestProvider(t, r.Engine, "按顺序，最后一项重复")
			pluginCall(t, r.Engine, installTestPlugin(t, r.Engine, examplePlugin(t, "passive")))
			if got := <-r.fetch(t.Context(), "/items"); got != (result{503, "busy"}) {
				t.Fatal(got)
			}
			live := r.fetch(t.Context(), "/real?pwd=test")
			test := r.fetch(t.Context(), "/items")
			if got := <-test; got != (result{200, `{"ok":true}`}) {
				t.Fatal(got)
			}
			if got := <-live; got != (result{200, "from origin"}) {
				t.Fatal(got)
			}
			origin := waitFor(t, r.Engine, func(x Exchange) bool {
				return x.Path == "/real?pwd=test" && x.scanPhase == 3 && x.Scan == "done"
			})
			local := waitFor(t, r.Engine, func(x Exchange) bool {
				return x.State == "本地应答" && x.DeliveredCode == 200
			})
			if upstream.Load() != 1 || origin.Protocol != protocol || local.Connection != origin.Connection ||
				local.Scan != "" || local.Response != nil || local.CanReplay {
				t.Fatalf("upstream=%d protocol=%s local=%+v", upstream.Load(), protocol, local.Summary)
			}
			if ids := strings.Join(fieldIDs(origin), ","); !strings.Contains(ids, "cookiePlain,cookieScript,querySecret") {
				t.Fatal(ids)
			}
		})
	}
}

func TestResponderBusyAndRevokedNeverForward(t *testing.T) {
	r := setup(t)
	c := localTestProvider(t, r.Engine, "固定响应")
	// A saturated live VM pool cannot turn a local test into a real request.
	func() {
		for i := 0; i < cap(scriptSlots); i++ {
			scriptSlots <- struct{}{}
			defer func() { <-scriptSlots }()
		}
		if got := <-r.fetch(t.Context(), "/items"); got.code != 502 || r.count.Load() != 0 {
			t.Fatal(got, r.count.Load())
		}
	}()
	c.Action = "settings"
	c.Plugin.Values = map[string]any{"delay": "350"}
	pluginCall(t, r.Engine, c)
	c.Action = "enable"
	pluginCall(t, r.Engine, c)
	p, seq, _ := r.plugins.requestHooks(flow{Host: "api.test"}, requestForProvider(t), r.session)
	if p == nil || seq < 1 {
		t.Fatal("no matching responder")
	}
	c.Action = "disable"
	pluginCall(t, r.Engine, c)
	x := r.record(flow{Host: "api.test"}, r.session)
	x.Request = &Message{Method: "GET", URL: "http://api.test/items"}
	if m, err := p.respond(requestForProvider(t), &x, seq); err == nil || m != nil || r.count.Load() != 0 {
		t.Fatal("revoked provider produced a response", err, r.count.Load())
	}
}

func requestForProvider(t *testing.T) *http.Request {
	t.Helper()
	req, err := http.NewRequestWithContext(t.Context(), "GET", "http://api.test/items", http.NoBody)
	if err != nil {
		t.Fatal(err)
	}
	return req
}

func TestPluginConditionalFormValidation(t *testing.T) {
	selector := pluginField{ID: "mode", Type: "select", Title: "mode", Options: []string{"one", "two"}}
	for i, condition := range []*fieldVisibility{
		{Field: "mode", Values: []string{"two"}},
		{Field: "unknown", Values: []string{"two"}},
		{Field: "mode", Values: []string{"two", "two"}},
		{Field: "mode", Values: []string{"three"}},
		{Field: "mode"},
		{Field: "body", Values: []string{"one"}},
	} {
		body := pluginField{ID: "body", Type: "multiline", Title: "body", VisibleWhen: condition, Sample: "response.body"}
		if err := validateFields([]pluginField{selector, body}); (err == nil) != (i == 0) {
			t.Fatal(i, err)
		}
	}
}

func TestLocalResponderCycleAndReset(t *testing.T) {
	r := setup(t)
	localTestProvider(t, r.Engine, "按顺序，循环")
	for _, code := range []int{503, 200, 503} {
		if res := <-r.fetch(t.Context(), "/items"); res.code != code {
			t.Fatal(res, code)
		}
	}
	if r.count.Load() != 0 {
		t.Fatal(r.count.Load())
	}
	// A sibling URL must not consume a step.
	if got := <-r.fetch(t.Context(), "/items/sibling"); got.code != 200 || r.count.Load() != 1 {
		t.Fatal(got)
	}
	for _, code := range []int{200, 503} {
		if got := <-r.fetch(t.Context(), "/items"); got.code != code || r.count.Load() != 1 {
			t.Fatal(got, code)
		}
	}
	cfg, old, _ := r.config()
	r.switchMode(cfg)
	req := requestForProvider(t)
	f := flow{Host: "api.test"}
	if p, _, _ := r.plugins.requestHooks(f, req, old); p != nil {
		t.Fatal("accepted a stale session")
	}
	p, seq, _ := r.plugins.requestHooks(f, req, r.session)
	if p == nil || seq != 1 {
		t.Fatal("session did not restart at step 1", seq)
	}
	x := r.record(f, r.session)
	x.Request = &Message{Method: "GET", URL: req.URL.String()}
	m, err := p.respond(req, &x, seq)
	if err != nil || m.Code != 503 || string(m.Body) != "busy" {
		t.Fatal(m, err)
	}
}

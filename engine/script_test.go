package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"
)

func script(stage, path, source string) Script {
	return Script{Rule: rule(stage, path), Source: source}
}

func TestScriptPreview(t *testing.T) {
	e := newEngine()
	s := Script{Rule: Rule{Action: "response", Host: "SHOP.example.test.", Path: "/v2/items"}, Source: `
		const data = JSON.parse(response.body);
		console.log(context.stage, request.method, data.items[1].stock);
		data.items[1].stock -= 3;
		response.body = JSON.stringify(data);
		response.headers["x-run"] = ["one", "two"];
		response.status = 201;
		return "试跑成功";`}
	if err := checkScript(s); err != nil {
		t.Fatal(err)
	}
	run, err := e.testScript(s, "")
	if err != nil || !run.Changed || !run.Matches || run.After.Status != 201 ||
		!strings.Contains(*run.Before.Body, `"stock":12`) || !strings.Contains(*run.After.Body, `"stock":9`) ||
		run.Log != "response GET 12\n试跑成功" || run.After.Headers["x-run"][1] != "two" || len(e.rows) != 0 {
		t.Fatal(run, err)
	}
	// Payloads must remain data even with quotes, backticks and script-like text.
	text := `"; throw new Error('fail'); // ` + "`\n你好🌳"
	x := Exchange{Summary: Summary{ID: "id", Session: "s"}, Request: &Message{
		Method: "POST", URL: "https://demo.test/abc", Body: []byte(text),
		Headers: http.Header{"Authorization": {"secret"}, "Cookie": {"x=secret"}, "X-Test": {"ok"}},
	}}
	e.putLocked(x)
	rev := e.rev
	s = script("request", "/other", `
		if (response !== null || request.headers.cookie || request.headers.authorization ||
		    request.headers["x-test"] !== "ok") throw Error("headers");
		for (const name of ["fetch", "require", "process", "os", "std", "scriptArgs", "XMLHttpRequest", "setTimeout"])
		    if (name in globalThis) throw Error(name);
		if (globalThis.seen) throw Error("reused");
		globalThis.seen = true;
		request.body += "!";
		console.log(request.body);`)
	for range 2 {
		run, err = e.testScript(s, "id")
		if err != nil || !run.Changed || run.Matches || run.Log != text+"!" || *run.Before.Body != text {
			t.Fatal(run, err)
		}
	}
	if string(x.Request.Body) != text || e.rev != rev || len(e.rows) != 1 {
		t.Fatal("preview modified exchange")
	}
	if _, err = e.testScript(s, "missing"); err == nil {
		t.Fatal("test silently fell back to demo after eviction")
	}
}

func TestScriptBoundsAndFailures(t *testing.T) {
	e := newEngine()
	for _, code := range []string{"const =", " ", "//\x00", "//\xff", strings.Repeat("字", scriptSourceLimit/3+1)} {
		if checkScript(script("request", "", code)) == nil {
			t.Fatal("accepted invalid source")
		}
	}
	if err := checkScript(script("request", "", "throw new Error('must not run')")); err != nil {
		t.Fatal(err)
	}
	for _, code := range []string{
		`response.status = 101`, `response.status = 204`, `response.status = 600`,
		`response.status = "202"`, `response.body = {}`, `response.body = "x".repeat(65537)`, `response.body = "\x00"`,
		`request.url = "https://other.test/"`, `request.headers.accept = "x"`,
		`response.headers["Set-Cookie"] = "bad"`, `response.headers["x"] = "a\r\nb: c"`,
		`response.headers["Content-Length"] = "777"`, `response.headers["Transfer-Encoding"] = "gzip"`,
		`response.headers.x = [2]`, `response.headers = null`,
		`response.headers["x".repeat(1024)] = Array(65).fill("a")`,
		`return Promise.resolve("async")`, `throw new Error("no")`,
		`Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 5)`,
		`new ArrayBuffer(32 * 1024 * 1024)`, `function again(){ return 1 + again(); } again()`,
	} {
		if _, err := e.testScript(script("response", "", code), ""); err == nil {
			t.Errorf("accepted %q", code)
		}
	}
	for _, code := range []string{
		`request.url = "https://other.test/"`, `request.url += "#fragment"`,
		`request.url = "https://user@shop.example.test/"`, `request.method = "CONNECT"`,
		`request.method = "X".repeat(33)`, `request.method = 3`, `request.url = {}`,
		`request.headers["aUtHoRiZation"] = "bad"`, `request.headers.Host = "other.test"`,
	} {
		if _, err := e.testScript(script("request", "", code), ""); err == nil {
			t.Errorf("accepted %q", code)
		}
	}
	begin := time.Now()
	_, err := e.testScript(script("request", "", "while(true) {}"), "")
	if !errors.Is(err, errScriptTimeout) || time.Since(begin) > 2*time.Second {
		t.Fatalf("loop not interrupted: %s %v", time.Since(begin), err)
	}
	p, err := e.testScript(script("request", "", `console.log("a".repeat(20000))`), "")
	if err != nil || p.Changed || len(p.Log) != 4096 {
		t.Fatal("VM did not recover or failed to bound output", len(p.Log), err)
	}
}

func TestScriptLiveCapture(t *testing.T) {
	r := setup(t)
	req := script("request", "/items", `
		if (context.app !== "probe" || context.host !== "api.test") throw Error();
		request.url = request.url.replace("page=1", "page=2");
		request.headers["x-test"] = "yes";
		console.log("do-not-archive");`)
	resp := script("response", "/items", `
		const data = JSON.parse(response.body);
		data.push("tea");
		response.body = JSON.stringify(data);
		response.status = 201;`)
	r.rules(nil, req, script("request", "/items", `request.url += "wrong"`), resp)
	got := <-r.fetch(t.Context(), "/items?page=1")
	if got.code != 201 || got.body != `["oak","tea"]` || <-r.origin != "/items?page=2" {
		t.Fatal(got)
	}
	x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已修改" })
	if len(x.ScriptRuns) != 2 || len(x.Hits) != 0 || x.RequestAction != edit || x.ResponseAction != edit ||
		x.Request.URL != "http://api.test/items?page=1" || x.Sent.Headers.Get("X-Test") != "yes" ||
		x.Code != 200 || x.DeliveredCode != 201 || string(x.Response.Body) != `["oak"]` ||
		string(x.Delivered.Body) != got.body || len(r.pending) != 0 {
		t.Fatal(x)
	}
	buf, _ := json.Marshal(x)
	if bytes.Contains(buf, []byte("do-not-archive")) || bytes.Contains(buf, []byte("JSON.parse")) {
		t.Fatal("source or logs persisted")
	}
	if got = <-r.fetch(t.Context(), "/other"); got.code != 200 || <-r.origin != "/other" {
		t.Fatal(got)
	}
	req.Source = `request.url += "broken"; throw new Error("private data")`
	resp.Source = `response.status = 418; response.body = "a".repeat(65537)`
	r.rules(nil, req, resp)
	got = <-r.fetch(t.Context(), "/items?page=3")
	if got.code != 200 || got.body != `["oak"]` || <-r.origin != "/items?page=3" {
		t.Fatal(got)
	}
	x = waitFor(t, r.Engine, func(x Exchange) bool { return x.Path == "/items?page=3" && x.State == "已完成" })
	buf, _ = json.Marshal(x)
	if len(x.ScriptRuns) != 2 || x.Sent != nil || x.Delivered != nil || bytes.Contains(buf, []byte("private data")) {
		t.Fatal(x)
	}
}

func TestScriptPrecedenceAndIsolation(t *testing.T) {
	r := setup(t)
	s := script("request", "/items", `request.url += "?js=1"`)
	r.rules([]Rule{rule("block", "/items")}, s)
	if got := <-r.fetch(t.Context(), "/items"); got.code != 403 || r.count.Load() != 0 {
		t.Fatal(got)
	}
	r.rules([]Rule{rule("request", "/items"), rule("response", "/items")}, s, script("response", "/items", "response.status = 202"))
	ch := r.fetch(t.Context(), "/items")
	for range 2 {
		x := pending(t, r.Engine)
		if !strings.Contains(x.ScriptRuns[len(x.ScriptRuns)-1].Result, "断点") {
			t.Fatal(x)
		}
		if err := r.resolve(x.Ticket, decision{Action: pass}); err != nil {
			t.Fatal(err)
		}
	}
	if got := <-ch; got.code != 200 || <-r.origin != "/items" {
		t.Fatal(got)
	}
	for _, cfg := range []Config{{Mode: "guard"}, {Mode: "off"}, {Mode: "debug", Backend: "ecapture"}} {
		cfg.Scripts = []Script{{Rule: Rule{Enabled: true, Action: "request"}}}
		if cfg.matchScript(flow{}, &http.Request{}, 0, "request") != nil {
			t.Fatal(cfg)
		}
	}
}

func TestScriptReplayIsIndependent(t *testing.T) {
	r := setup(t)
	// Match every URL and app, including the destination of the replay.
	r.rules(nil,
		Script{Rule: Rule{Action: "request", Enabled: true}, Source: "request.url += '?script'"},
		Script{Rule: Rule{Action: "response", Enabled: true}, Source: "response.status = 201"})
	if got := <-r.fetch(t.Context(), "/items"); got.code != 201 || <-r.origin != "/items?script" {
		t.Fatal(got)
	}
	parent := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已修改" })
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if req.RequestURI != "/items" {
			t.Error(req.RequestURI)
		}
		w.WriteHeader(202)
	}))
	defer server.Close()
	m := *parent.Request
	m.URL = server.URL + "/items"
	id, err := r.replay(parent, &m)
	if err != nil {
		t.Fatal(err)
	}
	x := waitFor(t, r.Engine, func(x Exchange) bool { return x.ID == id && x.State != "发送中" })
	if x.Code != 202 || len(x.ScriptRuns) != 0 || x.Sent != nil || x.Delivered != nil || x.Parent != parent.ID {
		t.Fatal(x)
	}
}

func TestScriptBusyAndConcurrentRuns(t *testing.T) {
	r := setup(t)
	r.rules(nil, script("request", "/items", "request.url += '?script'"))
	func() {
		for range cap(scriptSlots) {
			if err := reserveScript(t.Context()); err != nil {
				t.Fatal(err)
			}
			defer func() { <-scriptSlots }()
		}
		if got := <-r.fetch(t.Context(), "/items"); got.code != 200 || <-r.origin != "/items" {
			t.Fatal(got)
		}
		x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已完成" })
		if len(x.ScriptRuns) != 1 || !strings.Contains(x.ScriptRuns[0].Result, "繁忙") || x.Sent != nil {
			t.Fatal(x)
		}
	}()

	var group sync.WaitGroup
	for i := range cap(scriptSlots) {
		group.Go(func() {
			tag := strconv.Itoa(i)
			s := script("request", "", "if (globalThis.tag) throw Error(); globalThis.tag = '"+tag+"'; return tag")
			for range 10 {
				run, err := r.testScript(s, "")
				if err != nil || run.Log != tag || run.Changed {
					t.Errorf("preview %s: %q %v", tag, run.Log, err)
					return
				}
			}
		})
	}
	group.Wait()
	if got := <-r.fetch(t.Context(), "/items"); got.code != 200 || <-r.origin != "/items?script" {
		t.Fatal(got)
	}
}

func TestScriptMultiplexed(t *testing.T) {
	for _, protocol := range []string{"HTTP/2", "HTTPS/2", "HTTPS/3"} {
		t.Run(protocol, func(t *testing.T) {
			origin := http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				body, _ := io.ReadAll(req.Body)
				if req.URL.RawQuery != "via=js" || string(body) != "sent" || req.Header.Get("X-Test") != "yes" ||
					req.Header.Get("Authorization") != "secret" || req.Header.Get("Cookie") != "id=test" {
					t.Errorf("unexpected upstream: %s %q %v", req.URL, body, req.Header)
				}
				w.Header().Set("Set-Cookie", "key=value")
				w.Header().Set("Content-Encoding", "gzip")
				w.Header().Set("ETag", "stale")
				compressed, _ := transform("gzip.encode", []byte("origin"))
				w.Write(compressed)
			})
			r := multiplex(t, protocol, origin)
			r.rules(nil, script("request", "/items", `
				request.body = "sent";
				request.headers["x-test"] = "yes";
				request.url += "?via=js";`), script("response", "/items", `
				if (request.body !== "original" || response.body !== "origin" || response.headers["set-cookie"]) throw Error();
				response.body += " edited";`))
			req, _ := http.NewRequestWithContext(t.Context(), "POST", r.url+"/items", io.NopCloser(strings.NewReader("original")))
			req.Header.Set("Cookie", "id=test")
			req.Header.Set("Authorization", "secret")
			resp, err := r.client.Do(req)
			if err != nil {
				t.Fatal(err)
			}
			defer resp.Body.Close()
			body, err := io.ReadAll(resp.Body)
			if err != nil || string(body) != "origin edited" || resp.Header.Get("Set-Cookie") != "key=value" ||
				resp.Header.Get("Content-Encoding") != "" || resp.Header.Get("ETag") != "" || resp.ContentLength != int64(len(body)) {
				t.Fatal(err, string(body), resp.Header)
			}
		})
	}
}

func TestScriptOpaqueBodyAndCancellation(t *testing.T) {
	x := Exchange{Request: &Message{Method: "POST", URL: "https://api.test/", Body: []byte{0, 255}, Trailers: http.Header{"X-End": {"yes"}}}}
	s := script("request", "", `if (request.body !== null) throw Error(); request.headers.extra = "yes"`)
	edited, _, err := x.runScript(t.Context(), s, false)
	if err != nil || !bytes.Equal(edited.Body, x.Request.Body) || edited.Trailers.Get("X-End") != "yes" {
		t.Fatal(edited, err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, _, err = x.runScript(ctx, s, false); err == nil {
		t.Fatal("cancelled context still edited request")
	}
}

func TestScriptErrorsAndScope(t *testing.T) {
	for _, invalid := range []Rule{
		{Action: "block"},
		{Action: "request", Host: "*.test"},
		{Action: "request", Host: "api.test:8080"},
		{Action: "response", Path: "/a?b"},
		{Action: "response", Method: "POST\n"},
	} {
		if checkScript(Script{Rule: invalid, Source: "return 1"}) == nil {
			t.Fatalf("accepted invalid filter %+v", invalid)
		}
	}
	err := checkScript(script("request", "", "const x = 1;\nconst y = %;"))
	if err == nil || !strings.Contains(err.Error(), "第 2 行") {
		t.Fatal("syntax error location", err)
	}
	_, err = newEngine().testScript(script("response", "", "const x = 1;\nconsole.log(x);\nmissing();"), "")
	if err == nil || !strings.Contains(err.Error(), "第 3 行") {
		t.Fatal("runtime error location", err)
	}

	r := setup(t)
	misfit := script("request", "/items", "request.url += '?wrong'")
	misfit.Method = "POST"
	disabled := script("request", "/items", "request.url += '?disabled'")
	disabled.Enabled = false
	other := script("request", "/items", "request.url += '?other'")
	other.App = "other"
	s := script("request", "/items", "request.url += '&js'")
	r.rules(nil, disabled, misfit, other, s)
	if got := <-r.fetch(t.Context(), "/items?id=3"); got.code != 200 || <-r.origin != "/items?id=3&js" {
		t.Fatal(got)
	}
	r.rules(nil)
	if got := <-r.fetch(t.Context(), "/items?id=4"); got.code != 200 || <-r.origin != "/items?id=4" {
		t.Fatal(got)
	}
}

func TestScriptRetainsOpaqueFieldsAndTrailers(t *testing.T) {
	body, _ := transform("gzip.encode", []byte("initial"))
	x := Exchange{
		Request: &Message{Method: "GET", URL: "https://api.test/"},
		Response: &Message{Code: 200, Body: body, Headers: http.Header{
			"Content-Encoding": {"gzip"}, "Etag": {"old"}, "X-Bytes": {"\xff"},
			"Set-Cookie": {"a=b", "b=c"}, "X-List": {"one", "two"},
		}, Trailers: http.Header{"X-Tail": {"ok"}}},
	}
	m, preview, err := x.runScript(t.Context(), script("response", "", `
		if (response.headers["x-bytes"] || response.headers["set-cookie"]) throw Error();
		response.headers["x-list"].push("three");`), true)
	if err != nil || !bytes.Equal(m.Body, body) || m.Headers.Get("Content-Encoding") != "gzip" ||
		m.Headers.Get("X-Bytes") != "\xff" || len(m.Headers.Values("Set-Cookie")) != 2 ||
		m.Trailers.Get("X-Tail") != "ok" || len(preview.After.Headers["x-list"]) != 3 {
		t.Fatal(m, preview, err)
	}
	m, preview, err = x.runScript(t.Context(), script("response", "", "response.body += '!'"), true)
	if err != nil || string(m.Body) != "initial!" || m.Headers.Get("Etag") != "" ||
		m.Headers.Get("Content-Encoding") != "" || preview.After.Headers["etag"] != nil ||
		len(x.Response.Headers.Values("X-List")) != 2 || !bytes.Equal(x.Response.Body, body) {
		t.Fatal(m, preview, err)
	}
}

func TestScriptSkipsLargeAndStreamingMessages(t *testing.T) {
	r := setup(t)
	r.rules(nil, script("response", "/large", "response.body = 'truncated'"))
	got := <-r.fetch(t.Context(), "/large")
	if len(got.body) != bodyLimit+1 || got.code != 200 {
		t.Fatal("large response changed", len(got.body))
	}
	x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已完成" })
	if !x.Response.Partial || x.Delivered != nil || len(x.ScriptRuns) != 1 || !strings.Contains(x.ScriptRuns[0].Result, "跳过") {
		t.Fatal(x)
	}

	for _, protocol := range []string{"HTTP/2", "HTTPS/3"} {
		t.Run(protocol, func(t *testing.T) {
			r := multiplex(t, protocol, http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				if req.URL.Path == "/events" {
					w.Header().Set("Content-Type", "text/event-stream")
					w.Write([]byte("data: real\n\n"))
					return
				}
				w.Header().Set("Trailer", "X-Tail")
				w.Write([]byte("before"))
				w.Header().Set("X-Tail", "intact")
			}))
			r.rules(nil, script("response", "", "response.body = 'after'"))
			if got := <-r.fetch(t.Context(), "/events"); got.body != "data: real\n\n" {
				t.Fatal(got)
			}
			if got := <-r.fetch(t.Context(), "/trailers"); got.body != "after" {
				t.Fatal(got)
			}
			x := waitFor(t, r.Engine, func(x Exchange) bool { return x.Path == "/trailers" && x.State == "已修改" })
			if x.Delivered.Trailers.Get("X-Tail") != "intact" || x.Response.Trailers.Get("X-Tail") != "intact" {
				t.Fatal("response trailer lost", x)
			}
		})
	}
}

func TestScriptHTTP1Chunked(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Scripts: []Script{
		script("request", "/items", "request.body += '-sent'"),
		script("response", "", "response.body += '-delivered'"),
	}})
	defer e.switchMode(Config{Mode: "off"})
	finish := make(chan struct{})
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		body, err := io.ReadAll(req.Body)
		if err != nil {
			t.Error(err)
		}
		w.Header().Set("Trailer", "X-End")
		w.(http.Flusher).Flush()
		if req.URL.Path == "/items" {
			if req.Trailer.Get("X-Request") != "ok" {
				t.Error(req.Trailer)
			}
			w.Write(body)
		} else {
			io.WriteString(w, "first")
			w.(http.Flusher).Flush()
			select {
			case <-finish:
			case <-req.Context().Done():
				return
			}
			io.WriteString(w, "-last")
		}
		w.Header().Set("X-End", "ok")
	}))
	defer origin.Close()
	front := httptest.NewServer(e.handler(flow{App: "probe"}, origin.Listener.Addr().String(), false, e.session))
	defer front.Close()
	client := front.Client()
	client.Timeout = 3 * time.Second
	req, _ := http.NewRequestWithContext(t.Context(), "POST", front.URL+"/items", io.NopCloser(strings.NewReader("short")))
	req.Host = "api.test"
	req.Trailer = http.Header{"X-Request": {"ok"}}
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	b, err := io.ReadAll(resp.Body)
	resp.Body.Close()
	if err != nil || string(b) != "short-sent-delivered" || resp.Trailer.Get("X-End") != "ok" {
		t.Fatal(err, string(b), resp.Trailer)
	}

	// The origin waits for the client to see the prefix before sending EOF.
	req, _ = http.NewRequestWithContext(t.Context(), "GET", front.URL+"/stream", nil)
	req.Host = "api.test"
	resp, err = client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	prefix := make([]byte, len("first"))
	_, err = io.ReadFull(resp.Body, prefix)
	close(finish)
	if err != nil || string(prefix) != "first" {
		t.Fatal(err, string(prefix))
	}
	b, err = io.ReadAll(resp.Body)
	if err != nil || string(b) != "-last" || resp.Trailer.Get("X-End") != "ok" {
		t.Fatal(err, string(b), resp.Trailer)
	}
}

func TestScriptExamples(t *testing.T) {
	for name, stage := range map[string]string{"page": "request", "items": "response"} {
		source, err := os.ReadFile("../tools/scripts/" + name + ".js")
		if err != nil {
			t.Fatal(err)
		}
		result, err := newEngine().testScript(script(stage, "", string(source)), "")
		if err != nil || !result.Changed {
			t.Fatal(name, result, err)
		}
		if stage == "request" && !strings.HasSuffix(result.After.URL, "?page=2") ||
			stage == "response" && *result.After.Body != `{"items":[{"name":"Pine","stock":4}]}` {
			t.Fatal(name, result)
		}
	}
}

// Measure a complete live invocation, including runtime creation, data
// conversion, validation and teardown, without network or UI latency.
func BenchmarkScriptResponse(b *testing.B) {
	const editJSON = `const data = JSON.parse(response.body);
		data.items[1].stock = 9; response.body = JSON.stringify(data)`
	for _, tc := range []struct {
		name, source string
		size         int
	}{
		{"headers", `response.headers["x-debug"] = "yes"`, 16},
		{"json", editJSON, 32},
		{"json-60KiB", editJSON, 60 << 10},
	} {
		b.Run(tc.name, func(b *testing.B) {
			s := script("response", "", tc.source)
			body := `{"items":[{"name":"` + strings.Repeat("a", tc.size) + `"},{"name":"Lime","stock":12}]}`
			x := Exchange{
				Request:  &Message{Method: "GET", URL: "https://shop.example.test/v2/items?page=1"},
				Response: &Message{Code: 200, Body: []byte(body)},
			}
			b.ReportAllocs()
			for b.Loop() {
				if m, _, err := x.runScript(b.Context(), s, false); err != nil || m == nil {
					b.Fatal("script did not produce an edit", err)
				}
			}
		})
	}
}

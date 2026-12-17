package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync/atomic"
	"testing"
	"time"
)

type result struct {
	code int
	body string
}
type rig struct {
	*Engine
	front  *httptest.Server
	count  atomic.Int32
	origin chan string
}

func (e *Engine) rules(r []Rule, scripts ...Script) {
	e.updateRules(Config{Rules: r, Scripts: scripts})
}

func setup(t *testing.T, rules ...Rule) *rig {
	t.Helper()
	r := &rig{Engine: newEngine(), origin: make(chan string, 20)}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		r.count.Add(1)
		r.origin <- req.URL.RequestURI()
		w.Header().Set("X-Original", "yes")
		if req.URL.Path == "/large" {
			w.Write(bytes.Repeat([]byte("a"), bodyLimit+1))
			return
		}
		if req.URL.Path == "/upload" {
			io.Copy(io.Discard, req.Body)
		}
		w.Write([]byte(`["oak"]`))
	}))
	t.Cleanup(server.Close)
	r.switchMode(Config{Mode: "debug", Backend: "vpn", Rules: rules})
	r.front = httptest.NewServer(r.handler(flow{App: "probe", IP: "127.0.0.1", Source: "test"}, server.Listener.Addr().String(), false, r.session))
	t.Cleanup(r.front.Close)
	t.Cleanup(func() { r.switchMode(Config{Mode: "off"}) })
	return r
}
func (r *rig) fetch(ctx context.Context, path string) <-chan result {
	ch := make(chan result, 1)
	go func() {
		req, _ := http.NewRequestWithContext(ctx, "GET", r.front.URL+path, nil)
		req.Host = "api.test"
		resp, err := r.front.Client().Do(req)
		if err != nil {
			ch <- result{0, err.Error()}
			return
		}
		defer resp.Body.Close()
		b, _ := io.ReadAll(resp.Body)
		ch <- result{resp.StatusCode, string(b)}
	}()
	return ch
}
func waitFor(t *testing.T, e *Engine, match func(Exchange) bool) Exchange {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		e.mu.Lock()
		for _, x := range e.rows {
			if match(x) {
				e.mu.Unlock()
				return x
			}
		}
		e.mu.Unlock()
		time.Sleep(time.Millisecond)
	}
	t.Fatalf("state never reached: %+v", e.snapshot(0))
	return Exchange{}
}
func pending(t *testing.T, e *Engine) Exchange {
	t.Helper()
	return waitFor(t, e, func(x Exchange) bool { return x.Ticket != "" })
}
func rule(action, path string) Rule {
	return Rule{ID: action + path, Name: "test", Action: action, App: "probe", Host: "api.test", Path: path, Enabled: true}
}

func TestBreakpointsAndIndependentReplay(t *testing.T) {
	r := setup(t, rule("request", "/items"), rule("response", "/items"))
	client := r.fetch(t.Context(), "/items?page=1")
	first := pending(t, r.Engine)
	if r.count.Load() != 0 {
		t.Fatal("upstream contacted before decision")
	}
	m := *first.Request
	m.URL = "http://api.test/items?page=2"
	if err := r.resolve(first.Ticket, decision{edit, &m}); err != nil {
		t.Fatal(err)
	}
	if err := r.resolve(first.Ticket, decision{Action: pass}); err == nil {
		t.Fatal("double submit")
	}
	second := pending(t, r.Engine)
	if second.ID != first.ID || second.Ticket == first.Ticket || <-r.origin != "/items?page=2" {
		t.Fatal("phase correlation or edit failed")
	}
	select {
	case <-client:
		t.Fatal("client received response before decision")
	default:
	}
	if err := r.resolve(second.Ticket, decision{edit, &Message{Code: 201, Body: []byte("[]")}}); err != nil {
		t.Fatal(err)
	}
	if got := <-client; got != (result{201, "[]"}) || r.count.Load() != 1 {
		t.Fatal(got)
	}
	x, _ := r.lookup(second.ID)
	if x.Request.URL != "http://api.test/items?page=1" || x.Sent.URL != m.URL || string(x.Response.Body) != `["oak"]` || x.Delivered.Code != 201 {
		t.Fatalf("%+v", x)
	}
	r.switchMode(Config{Mode: "off"})
	m2 := *x.Request

	// Replay uses a separate outbound request, independent of the stopped proxy.
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		if req.URL.RawQuery != "page=3" {
			t.Error(req.URL)
		}
		w.WriteHeader(202)
	}))
	defer origin.Close()
	m2.URL = origin.URL + "/items?page=3"
	id, err := r.replay(x, &m2)
	if err != nil {
		t.Fatal(err)
	}
	replayed := waitFor(t, r.Engine, func(y Exchange) bool { return y.ID == id && y.Code == 202 })
	if replayed.Parent != first.ID || r.count.Load() != 1 {
		t.Fatal("replay contaminated original")
	}
}

func TestTrafficContinuesAndAbort(t *testing.T) {
	r := setup(t, rule("request", "/a"))
	a := r.fetch(t.Context(), "/a")
	p := pending(t, r.Engine)
	if (<-r.fetch(t.Context(), "/b")).code != 200 {
		t.Fatal("independent request stalled")
	}
	if err := r.resolve(p.Ticket, decision{Action: abort}); err != nil {
		t.Fatal(err)
	}
	if (<-a).code != 502 || r.count.Load() != 1 || <-r.origin != "/b" {
		t.Fatal("aborted request forwarded")
	}
}
func TestCancelTimeoutSwitch(t *testing.T) {
	for _, mode := range []string{"timeout", "switch", "cancel"} {
		t.Run(mode, func(t *testing.T) {
			r := setup(t, rule("request", "/a"))
			if mode == "timeout" {
				r.timeout = 150 * time.Millisecond
			}
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			res := r.fetch(ctx, "/a")
			p := pending(t, r.Engine)
			switch mode {
			case "cancel":
				cancel()
			case "switch":
				r.switchMode(Config{Mode: "guard"})
			}
			<-res
			x := waitFor(t, r.Engine, func(x Exchange) bool { return x.ID == p.ID && x.RequestAction != "" })
			if r.resolve(p.Ticket, decision{Action: pass}) == nil || r.count.Load() != 0 || x.Ticket != "" {
				t.Fatal("expired action accepted")
			}
		})
	}
}

func TestGuardScope(t *testing.T) {
	path := rule("block", "/ads")
	r := setup(t, path)
	if (<-r.fetch(t.Context(), "/ads?x=1")).code != 403 {
		t.Fatal("missed path")
	}
	if (<-r.fetch(t.Context(), "/feed")).code != 200 {
		t.Fatal("broadened rule")
	}
	r.switchMode(Config{Mode: "guard", Rules: []Rule{path}})

	f := flow{Host: "api.test", IP: "127.0.0.1", App: "probe"}
	in, _ := http.NewRequest("GET", "http://api.test/ads", nil)
	if r.cfg.match(f, in, 0, "block") != nil {
		t.Fatal("path matched in guard")
	}
	full := rule("block", "")
	allow := rule("allow", "")
	r.rules([]Rule{allow, full})
	if r.cfg.match(f, nil, 0, "block", "allow").ID != full.ID {
		t.Fatal("wrong priority")
	}
	handler := r.handler(f, "", false, r.session)
	w := httptest.NewRecorder()
	handler.ServeHTTP(w, in)
	if w.Code != 403 {
		t.Fatal(w.Code)
	}
	x := r.guardSnapshot(0).(map[string]any)["Hits"].([]guardEvent)[0]
	if x.RuleName == "" || x.Host != "api.test" || x.State != "已阻断" {
		t.Fatal("protection persisted HTTP content or lost reason")
	}
	f.Host = ""
	if r.cfg.match(f, nil, 0, "block") != nil {
		t.Fatal("matched invisible hostname")
	}
	full.Enabled = false
	r.rules([]Rule{full})
	f.Host = "api.test"
	if r.cfg.match(f, nil, 0, "block") != nil {
		t.Fatal("disabled rule executed")
	}
}
func TestLargeTransfers(t *testing.T) {
	r := setup(t, rule("response", "/large"))
	got := <-r.fetch(t.Context(), "/large")
	if len(got.body) != bodyLimit+1 {
		t.Fatal("truncated real response")
	}
	x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已完成" })
	if !x.Response.Partial || len(x.Response.Body) != bodyLimit || !x.CanReplay {
		t.Fatal("bad partial state")
	}
	b := bytes.Repeat([]byte("b"), bodyLimit+10)
	resp, err := r.front.Client().Post(r.front.URL+"/upload", "text/plain", bytes.NewReader(b))
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	upload := waitFor(t, r.Engine, func(x Exchange) bool { return x.Path == "/upload" && x.State == "已完成" })
	if upload.CanReplay || !upload.Request.Partial {
		t.Fatal("partial request marked replayable")
	}
}
func TestBoundedHistory(t *testing.T) {
	e := newEngine()
	for i := 0; i < rowLimit+2; i++ {
		e.put(e.record(flow{}, "test"))
	}
	if len(e.rows) != rowLimit || e.dropped != 2 {
		t.Fatal(len(e.rows), e.dropped)
	}
}

func TestOfflineObservation(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Rules: []Rule{{Action: "request", Enabled: true}}})
	for _, test := range []struct {
		data   string
		replay bool
		code   int
	}{
		{"GET /items?page=1 HTTP/1.1\r\nHost: api.test\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n[]", true, 200},
		{"GET /feed HTTP/1.1\r\nHost: api.test\r\n\r\n", true, 0},
		{"POST /items HTTP/1.1\r\nHost: api.test\r\nContent-Length: 20\r\n\r\nabc", false, 0},
		{"partial plaintext", false, 0},
		{"GET /feed HTTP/1.1\r\nHost: api.test\r\n\r\nunrelated", false, 0},
	} {
		out, err := e.importHTTP([]byte(test.data), "https")
		if err != nil {
			t.Fatal(err)
		}
		x, _ := e.lookup(out.(map[string]string)["ID"])
		if x.CanReplay != test.replay || x.Code != test.code || x.Ticket != "" || x.App != "" || x.Session == e.session {
			t.Fatalf("%+v", x)
		}
	}
}

func TestGuardDebugGuardAndRestore(t *testing.T) {
	e := newEngine()
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) { w.Write([]byte("ok")) }))
	defer upstream.Close()
	guard := rule("block", "")
	path := rule("block", "/ads")
	run := func(mode string, rules []Rule, path string) int {
		e.switchMode(Config{Mode: mode, Rules: rules})
		h := e.handler(flow{App: "probe"}, upstream.Listener.Addr().String(), false, e.session)
		in := httptest.NewRequest("GET", "http://api.test"+path, nil)
		w := httptest.NewRecorder()
		h.ServeHTTP(w, in)
		return w.Code
	}
	for _, mode := range []string{"guard", "debug", "guard"} {
		if run(mode, []Rule{guard, path}, "/feed") != 403 {
			t.Fatalf("rule lost in %s", mode)
		}
	}
	guard.Enabled = false
	if run("guard", []Rule{guard, path}, "/ads") != 200 || run("guard", []Rule{guard, path}, "/feed") != 200 {
		t.Fatal("blocked in guard mode")
	}
	if run("debug", []Rule{guard, path}, "/ads") != 403 {
		t.Fatal("path missed")
	}
	e.switchMode(Config{Mode: "off"})
	if e.cfg.match(flow{Host: "api.test", App: "probe"}, nil, 0, "block") != nil {
		t.Fatal("still blocking")
	}
}

func TestStreamingSSEOrderAndCancel(t *testing.T) {
	for _, mode := range []string{"debug", "guard"} {
		t.Run(mode, func(t *testing.T) {
			sentFirst := make(chan struct{})
			sendSecond := make(chan struct{})
			originDone := make(chan struct{})
			origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				defer close(originDone)
				w.Header().Set("Content-Type", "text/event-stream; charset=utf-8")
				fmt.Fprint(w, "data: 1\n\n")
				w.(http.Flusher).Flush()
				close(sentFirst)
				select {
				case <-sendSecond:
					fmt.Fprint(w, "data: 2\n\n")
					w.(http.Flusher).Flush()
					fmt.Fprint(w, "data: 3\n\n")
					w.(http.Flusher).Flush()
				case <-req.Context().Done():
					return
				}
				<-req.Context().Done()
			}))
			defer origin.Close()

			e := newEngine()
			e.switchMode(Config{Mode: mode, Backend: "vpn", Rules: []Rule{{Action: "block", Enabled: true, Host: "other.test"}}})
			defer e.switchMode(Config{Mode: "off"})

			handlerDone := make(chan struct{})
			h := e.handler(flow{App: "probe", IP: "127.0.0.1", Source: "test"}, origin.Listener.Addr().String(), false, e.session)
			front := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				defer close(handlerDone)
				h(w, r)
			}))
			defer front.Close()

			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			req, _ := http.NewRequestWithContext(ctx, "GET", front.URL+"/events", nil)
			resp, err := front.Client().Do(req)
			if err != nil {
				t.Fatal(err)
			}
			defer resp.Body.Close()

			<-sentFirst
			reader := bufio.NewReader(resp.Body)
			readLine := func() string {
				t.Helper()
				ch := make(chan string, 1)
				go func() {
					line, _ := reader.ReadString('\n')
					ch <- line
				}()
				select {
				case line := <-ch:
					return line
				case <-time.After(1 * time.Second):
					t.Fatal("timed out waiting for streamed SSE line")
					return ""
				}
			}

			if got := readLine(); got != "data: 1\n" {
				t.Fatalf("first event = %q", got)
			}
			_ = readLine() // blank separator line
			close(sendSecond)
			if got := readLine(); got != "data: 2\n" {
				t.Fatalf("second event = %q", got)
			}
			_ = readLine()
			if got := readLine(); got != "data: 3\n" {
				t.Fatalf("third event = %q", got)
			}

			// Cancel client and ensure proxy forwarding and upstream finish promptly.
			cancel()
			resp.Body.Close()
			select {
			case <-handlerDone:
			case <-time.After(2 * time.Second):
				t.Fatal("proxy handler did not finish after client cancel")
			}
			select {
			case <-originDone:
			case <-time.After(2 * time.Second):
				t.Fatal("origin request was not cancelled after client disconnect")
			}
		})
	}
}

func TestHostHeaderRuleMatching(t *testing.T) {
	r := setup(t, Rule{ID: "h", Name: "host-hdr", Action: "block", Enabled: true, Header: "Host: api.test"})
	blocked := <-r.fetch(t.Context(), "/ads")
	if blocked.code != 403 || r.count.Load() != 0 {
		t.Fatalf("expected 403 with 0 upstream calls, got code=%d count=%d", blocked.code, r.count.Load())
	}
	req, _ := http.NewRequestWithContext(t.Context(), "GET", r.front.URL+"/ads", nil)
	req.Host = "other.test"
	resp, err := r.front.Client().Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != 200 || r.count.Load() != 1 {
		t.Fatalf("expected non-matching host to pass, got code=%d count=%d", resp.StatusCode, r.count.Load())
	}
	// Case-insensitive host header name and value.
	r.rules([]Rule{{ID: "h2", Name: "host-ci", Action: "block", Enabled: true, Header: "host: API.TEST"}})
	blockedCI := <-r.fetch(t.Context(), "/ads")
	if blockedCI.code != 403 || r.count.Load() != 1 {
		t.Fatalf("expected case-insensitive Host header match, got code=%d count=%d", blockedCI.code, r.count.Load())
	}
}

func TestLocalBlockedDeliveredStatus(t *testing.T) {
	r := setup(t, rule("block", "/ads"))
	blocked := <-r.fetch(t.Context(), "/ads")
	if blocked.code != 403 || r.count.Load() != 0 {
		t.Fatalf("blocked=%+v count=%d", blocked, r.count.Load())
	}
	bx := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已阻断" && x.Path == "/ads" })
	if bx.Code != 0 || bx.Response != nil {
		t.Fatalf("blocked exchange must not claim upstream response: Code=%d Response=%v", bx.Code, bx.Response)
	}
	if bx.DeliveredCode != 403 || bx.Delivered == nil || bx.Delivered.Code != 403 {
		t.Fatalf("expected local delivered 403: DeliveredCode=%d Delivered=%+v", bx.DeliveredCode, bx.Delivered)
	}

	ok := <-r.fetch(t.Context(), "/feed")
	if ok.code != 200 || r.count.Load() != 1 {
		t.Fatalf("feed=%+v count=%d", ok, r.count.Load())
	}
	fx := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已完成" && x.Path == "/feed" })
	if fx.Code != 200 || fx.DeliveredCode != 0 || fx.Delivered != nil || fx.Response == nil {
		t.Fatalf("normal response mismatch: %+v", fx)
	}

	// Guard mode block records metadata DeliveredCode=403 without persisting bodies.
	r.switchMode(Config{Mode: "guard", Rules: []Rule{rule("block", "")}})
	in := httptest.NewRequest("GET", "http://api.test/ads", nil)
	w := httptest.NewRecorder()
	r.handler(flow{App: "probe", Host: "api.test", IP: "127.0.0.1"}, "", false, r.session).ServeHTTP(w, in)
	if w.Code != 403 {
		t.Fatalf("guard block code=%d", w.Code)
	}
	gx := r.guardSnapshot(0).(map[string]any)["Hits"].([]guardEvent)[0]
	if gx.DeliveredCode != 403 || gx.State != "已阻断" {
		t.Fatalf("guard block mismatch: %+v", gx)
	}
}

func TestGuardLogDoesNotEvictCaptures(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug"})
	capture := e.session
	e.put(Exchange{Summary: Summary{Session: capture, ID: "keep", Path: "/items"}})
	e.switchMode(Config{Mode: "guard"})
	rev := e.rev
	for i := 0; i < 620; i++ {
		x := e.record(flow{Host: "api.test"}, e.session)
		x.At = int64(i)
		x.Path = "/private"
		x.Request = &Message{Body: []byte("private")}
		block := rule("block", "")
		x.hit(&block)
		e.put(x)
	}
	if e.snapshot(rev) != nil || e.dropped != 0 || len(e.rows) != 1 || e.rows["keep"].Path != "/items" {
		t.Fatal("guard changed the capture buffer")
	}
	log := e.guardSnapshot(0).(map[string]any)
	hits := log["Hits"].([]guardEvent)
	data, _ := json.Marshal(hits)
	if len(hits) != 500 || hits[0].At != 619 || bytes.Contains(data, []byte("private")) || bytes.Contains(data, []byte("Request")) {
		t.Fatal("invalid guard metadata")
	}
	e.put(Exchange{Summary: Summary{Session: capture, ID: "child", Parent: "keep"}})
	if len(e.rows) != 2 || e.guardSnapshot(log["Rev"].(int64)) != nil {
		t.Fatal("replay leaked into guard")
	}
}

func TestArchiveMergeRowLimitByteLimitAndMeta(t *testing.T) {
	dir := t.TempDir()
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	sess := e.session
	base := time.Now().UnixMilli()

	// 1. Fill to rowLimit (500) and archive to disk.
	var firstIDs []string
	for i := 0; i < rowLimit; i++ {
		x := e.record(flow{App: "dev.axiomcap.probe", IP: "10.0.2.2", Host: "api.example.test", Source: "本地 VPN", Protocol: "HTTP/1.1"}, sess)
		x.At = base + int64(i)
		x.State = "已完成"
		x.Code = 200
		x.Method = "GET"
		x.Path = fmt.Sprintf("/items?page=%d", i)
		e.put(x)
		firstIDs = append(firstIDs, x.ID)
	}
	archivePath := filepath.Join(dir, "session.json")
	out, err := e.execute(command{Op: "archive", Session: sess, Out: archivePath}, nil)
	if err != nil {
		t.Fatal(err)
	}
	meta := out.(archiveMeta)
	if meta.Count != rowLimit || meta.StartAt != base || meta.App != "dev.axiomcap.probe" || len(meta.Hosts) != 1 || meta.Hosts[0] != "api.example.test" || len(meta.IPs) != 1 || meta.IPs[0] != "10.0.2.2" {
		t.Fatalf("unexpected meta: %+v", meta)
	}

	// Add a replay that evicts firstIDs[0] from memory.
	replay := e.record(flow{App: "AxiomCap", IP: "10.0.2.2", Host: "api.test", Source: "独立重放", Protocol: "HTTP/1.1"}, sess)
	replay.At = base + int64(rowLimit)
	replay.Parent = firstIDs[len(firstIDs)-1]
	replay.State = "已完成"
	replay.Code = 200
	e.put(replay)
	if _, ok := e.lookup(firstIDs[0]); ok {
		t.Fatal("expected oldest row to be evicted from memory")
	}

	updatedPath := filepath.Join(dir, "session_updated.json")
	out2, err := e.execute(command{Op: "archive", Session: sess, Path: archivePath, Out: updatedPath}, nil)
	if err != nil {
		t.Fatal(err)
	}
	meta2 := out2.(archiveMeta)
	if meta2.Count != rowLimit+1 || meta2.StartAt != base || meta2.Replays != 1 {
		t.Fatalf("unexpected merged meta: %+v", meta2)
	}
	data, err := os.ReadFile(updatedPath)
	if err != nil {
		t.Fatal(err)
	}
	var saved struct{ Rows []Exchange }
	if err := json.Unmarshal(data, &saved); err != nil {
		t.Fatal(err)
	}
	gotIDs := map[string]bool{}
	for _, x := range saved.Rows {
		gotIDs[x.ID] = true
	}
	for _, id := range firstIDs {
		if !gotIDs[id] {
			t.Fatalf("lost original ID %s after rowLimit merge", id)
		}
	}
	if !gotIDs[replay.ID] {
		t.Fatal("missing replay ID after rowLimit merge")
	}

	// Verify meta op matches on cold read.
	coldMeta, err := e.execute(command{Op: "meta", Path: updatedPath}, nil)
	if err != nil {
		t.Fatal(err)
	}
	cm := coldMeta.(archiveMeta)
	if cm.Count != rowLimit+1 || cm.Replays != 1 || cm.App != "dev.axiomcap.probe" {
		t.Fatalf("cold meta mismatch: %+v", cm)
	}

	// 2. Test 16 MiB byteLimit eviction + merge archive.
	e2 := newEngine()
	e2.switchMode(Config{Mode: "debug", Backend: "vpn"})
	sess2 := e2.session
	chunk := bytes.Repeat([]byte("x"), bodyLimit)
	var bigIDs []string
	// Each row weighs ~128 KiB (req+resp), so 128 rows = ~16 MiB (well below rowLimit 500).
	for i := 0; i < 128; i++ {
		x := e2.record(flow{App: "dev.axiomcap.probe", IP: "10.0.2.2", Host: "10.0.2.2", Source: "本地 VPN", Protocol: "HTTP/1.1"}, sess2)
		x.At = base + int64(i)
		x.State = "已完成"
		x.Code = 200
		x.Request = &Message{Method: "POST", URL: "http://10.0.2.2:8888/upload", Body: chunk, Size: bodyLimit}
		x.Response = &Message{Code: 200, Body: chunk, Size: bodyLimit}
		e2.put(x)
		bigIDs = append(bigIDs, x.ID)
	}
	// Record what actually fit before first save.
	bigPath := filepath.Join(dir, "big.json")
	if _, err := e2.execute(command{Op: "archive", Session: sess2, Out: bigPath}, nil); err != nil {
		t.Fatal(err)
	}
	rawBig, _ := os.ReadFile(bigPath)
	var beforeBig struct{ Rows []Exchange }
	_ = json.Unmarshal(rawBig, &beforeBig)
	if len(beforeBig.Rows) >= rowLimit || len(beforeBig.Rows) < 100 {
		t.Fatalf("expected byteLimit-bounded count < rowLimit, got %d", len(beforeBig.Rows))
	}
	// Add 2 more heavy replay rows to force byteLimit eviction (not rowLimit!).
	var newBigIDs []string
	for i := 0; i < 2; i++ {
		rx := e2.record(flow{App: "AxiomCap", IP: "10.0.2.2", Host: "10.0.2.2", Source: "独立重放", Protocol: "HTTP/1.1"}, sess2)
		rx.At = base + 1000 + int64(i)
		rx.Parent = beforeBig.Rows[len(beforeBig.Rows)-1].ID
		rx.State = "已完成"
		rx.Code = 200
		rx.Request = &Message{Method: "POST", URL: "http://10.0.2.2:8888/upload", Body: chunk, Size: bodyLimit}
		rx.Response = &Message{Code: 200, Body: chunk, Size: bodyLimit}
		e2.put(rx)
		newBigIDs = append(newBigIDs, rx.ID)
	}
	if _, ok := e2.lookup(beforeBig.Rows[0].ID); ok {
		t.Fatal("expected byteLimit to evict oldest big row from memory")
	}
	bigUpdated := filepath.Join(dir, "big_updated.json")
	if _, err := e2.execute(command{Op: "archive", Session: sess2, Path: bigPath, Out: bigUpdated}, nil); err != nil {
		t.Fatal(err)
	}
	rawBigAfter, _ := os.ReadFile(bigUpdated)
	var afterBig struct{ Rows []Exchange }
	_ = json.Unmarshal(rawBigAfter, &afterBig)
	if len(afterBig.Rows) != len(beforeBig.Rows)+2 {
		t.Fatalf("expected %d rows after byteLimit merge, got %d", len(beforeBig.Rows)+2, len(afterBig.Rows))
	}
	afterSet := map[string]bool{}
	for _, x := range afterBig.Rows {
		afterSet[x.ID] = true
	}
	for _, x := range beforeBig.Rows {
		if !afterSet[x.ID] {
			t.Fatalf("lost big row %s after 16 MiB merge", x.ID)
		}
	}
	for _, id := range newBigIDs {
		if !afterSet[id] {
			t.Fatalf("missing new replay %s after 16 MiB merge", id)
		}
	}

	// 3. Corrupt existing archive must fail cleanly without overwriting.
	corrupt := filepath.Join(dir, "corrupt.json")
	_ = os.WriteFile(corrupt, []byte("{broken"), 0o600)
	if _, err := e2.execute(command{Op: "archive", Session: sess2, Path: corrupt, Out: filepath.Join(dir, "nope.json")}, nil); err == nil {
		t.Fatal("expected error when existing archive is corrupt")
	}
}

func TestBuiltInLabBackendRemoved(t *testing.T) {
	e := newEngine()
	if _, err := e.execute(command{Op: "switch", Config: Config{Mode: "debug", Backend: "lab"}}, nil); err == nil {
		t.Fatal("expected lab backend switch to fail")
	}
	if _, err := e.execute(command{Op: "sample", Path: "/items"}, nil); err == nil {
		t.Fatal("expected sample op to fail")
	}
	if _, err := e.execute(command{Op: "switch", Config: Config{Mode: "debug", Backend: "vpn"}}, nil); err == nil {
		t.Fatal("expected vpn switch without valid FD to fail")
	}
}

func TestSnapshotChangesAndCurrentOrder(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug"})
	session := e.session
	for i := 0; i < rowLimit; i++ {
		e.put(Exchange{Summary: Summary{ID: fmt.Sprintf("id-%03d", i), Session: session, State: "已完成"}})
	}
	full := e.snapshot(0).(map[string]any)
	rev := full["Rev"].(int64)
	if len(full["Rows"].([]Summary)) != rowLimit || e.snapshot(rev) != nil {
		t.Fatal("initial or unchanged snapshot is incorrect")
	}

	x, _ := e.lookup("id-010")
	x.State = "传输中"
	e.put(x)
	e.put(Exchange{Summary: Summary{ID: "newest", Session: session, State: "已完成"}})
	delta := e.snapshot(rev).(map[string]any)
	changed := delta["Rows"].([]Summary)
	order := delta["Order"].([]string)
	if len(changed) != 2 || changed[0].ID != "newest" || changed[1].ID != x.ID || changed[1].State != x.State {
		t.Fatal("expected only new and changed rows", changed)
	}
	if len(order) != rowLimit || order[0] != "newest" || order[len(order)-1] != "id-001" || delta["Dropped"] != 1 {
		t.Fatal("eviction not reflected in current order", order)
	}

	rev = e.rev
	e.switchMode(Config{Mode: "off"})
	changed = e.snapshot(rev).(map[string]any)["Rows"].([]Summary)
	if len(changed) != 1 || changed[0].ID != x.ID || changed[0].State != "切换模式，已中断" {
		t.Fatal("expected interrupted row", changed)
	}
	rev = e.rev
	if _, err := e.execute(command{Op: "delete", Session: session}, nil); err != nil {
		t.Fatal(err)
	}
	deleted := e.snapshot(rev).(map[string]any)
	if len(deleted["Rows"].([]Summary)) != 0 || len(deleted["Order"].([]string)) != 0 {
		t.Fatal("deleted rows are still present")
	}
}

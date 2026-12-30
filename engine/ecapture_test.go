package main

import (
	"bytes"
	"encoding/base64"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	"google.golang.org/protobuf/encoding/protowire"
)

func observerFixture(t *testing.T) [][]byte {
	t.Helper()
	// Shared with ObserverTest.kt, encoded using v2.12.0's generated LogEntry.
	file, err := os.ReadFile("../app/src/androidTest/assets/ecapture-v2.frames")
	if err != nil {
		t.Fatal(err)
	}
	var frames [][]byte
	for _, line := range strings.Fields(string(file)) {
		b, err := base64.StdEncoding.DecodeString(line)
		if err != nil {
			t.Fatal(err)
		}
		frames = append(frames, b)
	}
	return frames
}

func runFeed(t *testing.T, frames [][]byte) (int, <-chan struct{}) {
	t.Helper()
	return runFeedAt(t, "/", frames)
}

func runFeedAt(t *testing.T, path string, frames [][]byte) (int, <-chan struct{}) {
	t.Helper()
	closed := make(chan struct{})
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer close(closed)
		if r.URL.Path != path || r.URL.RawQuery != "" {
			t.Errorf("unexpected subscription path: %s", r.URL)
		}
		up := websocket.Upgrader{Subprotocols: []string{observerProtocol}, CheckOrigin: func(r *http.Request) bool { return r.Header.Get("Origin") == "http://localhost" }}
		ws, err := up.Upgrade(w, r, nil)
		if err != nil {
			t.Error(err)
			return
		}
		defer ws.Close()
		for _, f := range frames {
			if err := ws.WriteMessage(websocket.BinaryMessage, f); err != nil {
				return
			}
		}
		ws.SetReadDeadline(time.Now().Add(5 * time.Second))
		ws.ReadMessage()
	}))
	t.Cleanup(server.Close)
	return server.Listener.Addr().(*net.TCPAddr).Port, closed
}

func TestObserverSubscription(t *testing.T) {
	port, closed := runFeed(t, observerFixture(t))
	e := newEngine()
	call := func(cmd command) any {
		t.Helper()
		out, err := e.execute(cmd, nil)
		if err != nil {
			t.Fatal(err)
		}
		return out
	}
	result := call(command{Op: "switch", Config: Config{Mode: "debug", Backend: "ecapture", ObserverPort: port, Target: "dev.sample"}})
	session := result.(map[string]string)["Session"]
	call(command{Op: "workspaceLoad", Read: []byte("{}")})
	saveDomain(t, e, "rules", `{"rules":[{"ID":"rule","Name":"rule","Action":"request","Enabled":true}]}`, true)
	x := waitFor(t, e, func(x Exchange) bool { return x.Code == 200 })
	if !x.ReadOnly || x.Ticket != "" || !x.CanReplay || x.App != "dev.sample" || x.Session != session || x.Duration != 54 ||
		x.Request.URL != "https://example.test/observed?page=1" || string(x.Response.Body) != "pong" || x.IP != "192.0.2.2" || x.Port != 443 {
		t.Fatalf("unexpected exchange: %+v", x)
	}
	if cfg, _, _ := e.config(); len(cfg.Rules) != 0 {
		t.Fatal("observer accepted rules")
	}
	if s := e.snapshot(0).(map[string]any); len(s["Rows"].([]Summary)) != 1 || s["Pending"].(int) != 0 {
		t.Fatal(s)
	}
	call(command{Op: "switch", Config: Config{Mode: "off"}})
	select {
	case <-closed:
	case <-time.After(2 * time.Second):
		t.Fatal("leaked subscription")
	}
	root := persistWorkingSession(t, e, session)
	call(command{Op: "delete", Session: session})
	call(command{Op: "recordOpen", Path: root, Session: session})
	parent := call(command{Op: "detail", ID: x.ID}).(Exchange)
	if !parent.ReadOnly || parent.Source != x.Source || !parent.CanReplay {
		t.Fatal(parent)
	}
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/copy" {
			t.Error(r.URL.Path)
		}
		w.WriteHeader(204)
	}))
	defer server.Close()
	send := command{Op: "replayPreview", Session: parent.Session, ID: parent.ID, Rev: parent.changedAt, Edit: &Message{URL: server.URL + "/copy", Method: "GET"}}
	send.Token = call(send).(localReplayReport).Operation
	send.Op = "replay"
	reply := call(send)
	copy := waitFor(t, e, func(y Exchange) bool { return y.Code == 204 })
	if err := e.waitChanges(session); err != nil {
		t.Fatal(err)
	}
	if copy.Parent != parent.ID || copy.ID != reply.(map[string]string)["ID"] || copy.Session != session {
		t.Fatal(copy)
	}
}

func TestObserverRejectsBadFeedAndControls(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	_, old, _ := e.config()
	port, _ := runFeed(t, [][]byte{{0xff}})
	for _, cfg := range []Config{
		{Mode: "debug", Backend: "ecapture", ObserverPort: port, HTTPS: true},
		{Mode: "debug", Backend: "ecapture", ObserverPort: port, Rules: []Rule{rule("block", "")}},
		{Mode: "debug", Backend: "ecapture", ObserverPort: -1},
		{Mode: "debug", Backend: "ecapture", Target: "dev.axiomcap", ObserverPort: port},
		{Mode: "debug", Backend: "ecapture", AutoObserver: true, Target: "dev.sample", ObserverPort: port},
		{Mode: "debug", Backend: "ecapture", AutoObserver: false, ObserverToken: strings.Repeat("a", 32), ObserverPort: port},
		{Mode: "debug", Backend: "ecapture", AutoObserver: true, UIDFiltered: true, ObserverToken: strings.Repeat("a", 32), ObserverPort: port},
		{Mode: "debug", Backend: "ecapture", UIDFiltered: true, Target: "dev.sample", ObserverPort: port},
		{Mode: "debug", Backend: "ecapture", ObserverPort: port},
	} {
		if _, err := e.execute(command{Op: "switch", Config: cfg}, nil); err == nil {
			t.Fatal("accepted", cfg)
		}
		if _, s, ctx := e.config(); s != old || ctx.Err() != nil {
			t.Fatal("failed start replaced the active session")
		}
	}
	frames := observerFixture(t)
	native := []byte{8, 2, 18, 6, 8, 2, 26, 2, 10, 0}
	for _, bad := range [][]byte{nil, frames[1][:len(frames[1])-1], native, {8, 2, 26, 0}, {8, 2, 18, 6, 8, 1, 18, 2, 80, 1}} {
		if _, _, err := readObserverEntry(bad); err == nil {
			t.Fatal("invalid event")
		}
	}
	log := protowire.AppendString([]byte{8, 1, 34}, `{"event":"collector_info","collector":{"mode":"keylog"}}`)
	if _, _, err := readObserverEntry(log); err != errObserverMode {
		t.Fatal("accepted unsupported mode")
	}
	port, closed := runFeed(t, [][]byte{frames[0], native})
	if _, err := e.execute(command{Op: "switch", Config: Config{Mode: "debug", Backend: "ecapture", ObserverPort: port}}, nil); err != nil {
		t.Fatal(err)
	}
	select {
	case <-closed:
	case <-time.After(2 * time.Second):
		t.Fatal("native feed was not closed")
	}
	h, _ := e.execute(command{Op: "health"}, nil)
	if h.(map[string]any)["Healthy"] != false || h.(map[string]any)["Issue"] != errObserverMode.Error() {
		t.Fatal(h)
	}
}

func observeTestEvent(direction, stream, raw string) *observerText {
	proto := "http/1.1"
	if stream != "" {
		proto = "http/2"
	}
	line := fmt.Sprintf("[2026-12-01T01:02:03.123456789Z] %s %s 192.0.2.1:12345 -> 192.0.2.2:443 host=\"example.test\" domain_source=\":authority\" connection=\"flow\"\n", proto, direction)
	data := line + raw
	if !strings.HasSuffix(data, "\n") {
		data += "\n"
	}
	return &observerText{connection: "flow", process: "dev.sample:worker", direction: direction, stream: stream,
		payload: []byte(data + "\n"), original: len(raw)}
}

func TestObserverManagedAllApps(t *testing.T) {
	token := strings.Repeat("b1", 16)
	port, closed := runFeedAt(t, "/"+token, observerFixture(t))
	e := newEngine()
	result, err := e.execute(command{
		Op:     "switch",
		Config: Config{Mode: "debug", Backend: "ecapture", AutoObserver: true, ObserverPort: port, ObserverToken: token},
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	session := result.(map[string]string)["Session"]
	x := waitFor(t, e, func(x Exchange) bool { return x.Code == 200 })
	if x.Session != session || x.App != "dev.sample" || !x.ReadOnly || !x.CanReplay {
		t.Fatalf("unexpected all-apps exchange: %+v", x)
	}
	if _, err := e.execute(command{Op: "switch", Config: Config{Mode: "off"}}, nil); err != nil {
		t.Fatal(err)
	}
	select {
	case <-closed:
	case <-time.After(2 * time.Second):
		t.Fatal("leaked all-apps subscription")
	}

	// All-apps mode accepts unknown process names and excludes AxiomCap itself.
	e.switchMode(Config{Mode: "debug", Backend: "ecapture", AutoObserver: true})
	o := observer{engine: e, session: e.session}
	unknownReq := observeTestEvent("request", "", "GET /open HTTP/1.1\r\nHost: example.test\r\n\r\n")
	unknownReq.process = ""
	unknownResp := observeTestEvent("response", "", "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
	unknownResp.process = "dev.discovered"
	if !o.observe(unknownReq) || !o.observe(unknownResp) {
		t.Fatal("all-apps mode dropped unnamed request")
	}
	got, _ := e.lookup(e.order[len(e.order)-1])
	if got.App != "dev.discovered" || got.Code != 200 {
		t.Fatalf("expected app backfill on response, got: %+v", got)
	}
	selfReq := observeTestEvent("request", "", "GET /self HTTP/1.1\r\nHost: example.test\r\n\r\n")
	selfReq.process = "dev.axiomcap:worker"
	if o.observe(selfReq) {
		t.Fatal("all-apps mode accepted dev.axiomcap")
	}
}

func TestObserverManagedUIDWithoutProcessName(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Backend: "ecapture"})
	o := observer{engine: e, session: e.session, target: "com.example.verylongapp", uidFiltered: true}
	for _, proc := range []string{"", "OkHttp Dispatch", "ple.verylongapp", ".verylongapp"} {
		req := observeTestEvent("request", "", "GET /items HTTP/1.1\r\nHost: test\r\n\r\n")
		resp := observeTestEvent("response", "", "HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
		req.process, resp.process = proc, proc
		if !o.observe(req) || !o.observe(resp) {
			t.Fatalf("UID-filtered stream dropped exchange for process %q", proc)
		}
		x, _ := e.lookup(e.order[len(e.order)-1])
		if x.App != o.target || x.Code != 200 || x.Path != "/items" {
			t.Fatalf("unexpected row for %q: %+v", proc, x)
		}
	}
	for _, name := range []string{"dev.other", "dev.axiomcap", "dev.axiomcap:service"} {
		req := observeTestEvent("request", "", "GET /items HTTP/1.1\r\nHost: test\r\n\r\n")
		req.process = name
		if o.observe(req) {
			t.Fatal("unexpected name accepted", name)
		}
	}
}

func TestObserverStreamsAndLimits(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Backend: "ecapture"})
	o := observer{engine: e, session: e.session, target: "dev.sample"}
	const req = "POST /one HTTP/2.0\r\n\r\nhello"
	for _, stream := range []string{"1", "3"} {
		if !o.observe(observeTestEvent("request", stream, strings.Replace(req, "one", stream, 1))) {
			t.Fatal("request", stream)
		}
	}
	for _, stream := range []string{"3", "1"} {
		if !o.observe(observeTestEvent("response", stream, "HTTP/2 200 OK\r\n\r\n"+stream+"\n")) {
			t.Fatal("response", stream)
		}
	}
	for _, x := range e.rows {
		if x.Protocol != "HTTPS/2" || x.StreamID != x.Path[1:] || x.Transport != "TCP" || !x.CanReplay || x.Request.URL != "https://example.test"+x.Path ||
			string(x.Request.Body) != "hello" || string(x.Response.Body) != x.Path[1:]+"\n" {
			t.Fatal(x)
		}
	}
	if len(e.rows) != 2 || len(o.waiting) != 0 {
		t.Fatal("stream association")
	}
	for _, name := range []string{"", "dev.other", "dev.axiomcap", "dev.sample.extra"} {
		m := observeTestEvent("request", "", "GET /private HTTP/1.1\r\nHost: test\r\n\r\n")
		m.process = name
		if o.observe(m) {
			t.Fatal("out of scope", name)
		}
	}
	if len(e.rows) != 2 {
		t.Fatal("out of scope row")
	}
	for i := 0; i < 4; i++ {
		if o.observe(observeTestEvent("response", "", "HTTP/1.1 204 OK\r\n\r\n")) {
			t.Fatal("unpaired response")
		}
	}
	for _, body := range []string{"short", strings.Repeat("x", bodyLimit+1)} {
		raw := fmt.Sprintf("POST /q HTTP/1.1\r\nHost: example.test\r\nContent-Length: %d\r\n\r\n%s", bodyLimit+1, body)
		if !o.observe(observeTestEvent("request", "", raw)) {
			t.Fatal("rejected partial request")
		}
		x, _ := e.lookup(e.order[len(e.order)-1])
		if x.CanReplay || !x.Partial || len(x.Request.Body) > bodyLimit {
			t.Fatal("unsafe replay or oversized preview")
		}
	}
	if !o.observe(observeTestEvent("response", "", "HTTP/1.1 100 Continue\r\n\r\n")) || len(o.waiting) != 2 {
		t.Fatal("lost request on 100")
	}
	for i := 0; i < 2; i++ {
		body := []byte{byte(i), 0, 255, '\n'}
		if !o.observe(observeTestEvent("response", "", "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\n"+string(body))) {
			t.Fatal("HTTP/1 FIFO")
		}
		x, _ := e.lookup(e.order[2+i])
		if x.Response == nil || !bytes.Equal(body, x.Response.Body) {
			t.Fatal("mispaired or altered body")
		}
	}
}

func TestObserverEvictionKeepsResponseOrder(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Backend: "ecapture"})
	o := observer{engine: e, session: e.session}
	for i := 0; i <= rowLimit; i++ {
		if !o.observe(observeTestEvent("request", "", fmt.Sprintf("GET /%d HTTP/1.1\r\nHost: test\r\n\r\n", i))) {
			t.Fatal(i)
		}
	}
	if len(o.waiting) != rowLimit || len(e.rows) != rowLimit {
		t.Fatal("unbounded queue")
	}
	if o.observe(observeTestEvent("response", "", "HTTP/1.1 404 Missing\r\nContent-Length: 0\r\n\r\n")) {
		t.Fatal("assigned stale response")
	}
	if !o.observe(observeTestEvent("response", "", "HTTP/1.1 204 OK\r\n\r\n")) {
		t.Fatal("missing response")
	}
	x, _ := e.lookup(e.order[0])
	if x.Path != "/1" || x.Code != 204 {
		t.Fatal(x)
	}
	e.switchMode(Config{Mode: "off"})
	o.observe(observeTestEvent("request", "", "GET /late HTTP/1.1\r\nHost: test\r\n\r\n"))
	if e.order[0] != x.ID {
		t.Fatal("late request evicted a retained exchange")
	}
}

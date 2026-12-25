package main

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"reflect"
	"slices"
	"strings"
	"testing"
	"time"
)

type remoteTest struct {
	t          *testing.T
	e          *Engine
	root, base string
	http       http.Client
}

func (d *remoteTest) host(cmd command) remoteStatus {
	d.t.Helper()
	v, err := d.e.execute(cmd, nil)
	if err != nil {
		d.t.Fatal(cmd.Op, err)
	}
	return v.(remoteStatus)
}

func startRemoteTest(t *testing.T) *remoteTest {
	t.Helper()
	d := &remoteTest{t: t, e: newEngine(), root: t.TempDir(), http: http.Client{Timeout: 4 * time.Second}}
	if d.host(command{Op: "remoteStatus"}).Port != 0 {
		t.Fatal("listener enabled by default")
	}
	start := command{Op: "remoteStart", Path: d.root}
	port := d.host(start).Port
	t.Cleanup(func() { d.host(command{Op: "remoteStop"}) })
	d.base = fmt.Sprintf("http://127.0.0.1:%d", port)
	if d.host(start).Port != port || d.e.remote.current.host != strings.TrimPrefix(d.base, "http://") {
		t.Fatal("listener is not an idempotent loopback bind")
	}
	return d
}

type testPeer struct {
	role, token, id string
}

func (d *remoteTest) post(p testPeer, op string, input any, status int, result any) string {
	d.t.Helper()
	body, ok := input.(string)
	if !ok {
		data, err := json.Marshal(input)
		if err != nil {
			d.t.Fatal(err)
		}
		body = string(data)
	}
	req, err := http.NewRequest("POST", d.base+"/v1/"+op, strings.NewReader(body))
	if err != nil {
		d.t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	if p.role == "web" {
		req.Header.Set("Origin", d.base)
	}
	if p.token != "" {
		req.Header.Set("Authorization", "Bearer "+p.token)
	}
	resp, err := d.http.Do(req)
	if err != nil {
		d.t.Fatal(op, err)
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil || resp.StatusCode != status || resp.Header.Get("Cache-Control") != "no-store" {
		d.t.Fatalf("%s: status %d want %d, err %v", op, resp.StatusCode, status, err)
	}
	for _, forbidden := range []string{d.root, p.token, "shop.example", "example=demo", "Ticket", "Authorization", "Path", "Offset", "Header"} {
		if forbidden != "" && bytes.Contains(raw, []byte(forbidden)) {
			d.t.Fatalf("%s leaked private data", op)
		}
	}
	if result != nil {
		if err := json.Unmarshal(raw, result); err != nil {
			d.t.Fatal(op, err)
		}
	}
	return string(raw)
}

func (d *remoteTest) pair(role string) testPeer {
	d.t.Helper()
	p := testPeer{role: role}
	var response pairResponse
	d.post(p, "pair", map[string]string{"client": role}, 200, &response)
	state := d.host(command{Op: "remoteStatus"})
	raw, _ := json.Marshal(state)
	if len(response.Code) != 6 || len(response.Token) < 24 || bytes.Contains(raw, []byte(response.Token)) {
		d.t.Fatal("bad pair response or exposed credential")
	}
	for _, peer := range state.Peers {
		if peer.Client == role && peer.Code == response.Code && peer.ExpiresMs == response.ExpiresMs {
			p.token, p.id = response.Token, peer.ID
			if !strings.Contains(d.post(p, "sessions_list", "{}", 403, nil), "needs_device_action") {
				d.t.Fatal("pairing did not require approval")
			}
			return p
		}
	}
	d.t.Fatal("missing pending request")
	return testPeer{}
}

func TestRemoteReadAndIndependentRevocation(t *testing.T) {
	d := startRemoteTest(t)
	e := d.e
	id, other := importShop(t, e, d.root), importShop(t, e, d.root)
	e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	before := e.snapshot(0)
	capture, _ := e.localReader(d.root).captureStatus()
	web, ai := d.pair("web"), d.pair("mcp")
	d.post(testPeer{}, "capabilities", "{}", 401, nil)
	d.post(testPeer{}, "pair", `{"client":"mcp"}`, 429, nil)
	d.host(command{Op: "remoteApprove", ID: web.id, IDs: []string{id}, Action: "capture_status"})
	d.host(command{Op: "remoteApprove", ID: ai.id, IDs: []string{id, other}})
	d.post(testPeer{role: "web", token: ai.token}, "sessions_list", "{}", 401, nil)
	var list sessionPage
	raw := d.post(web, "sessions_list", "{}", 200, &list)
	if list.Total != 1 || len(list.Items) != 1 || list.Items[0].SessionID != id || strings.Contains(raw, other) {
		t.Fatal("session scope")
	}
	d.post(ai, "sessions_list", "{}", 200, &list)
	if list.Total != 2 {
		t.Fatal(list.Total)
	}
	var caps remoteCapabilities
	d.post(ai, "capabilities", "{}", 200, &caps)
	if caps.APIVersion != "v1" || caps.ExpiresMs <= time.Now().UnixMilli() || slices.Contains(caps.Operations, "capture_status") {
		t.Fatal("incorrect capabilities", caps)
	}
	d.post(ai, "capture_status", "{}", 403, nil)
	var status captureStatus
	d.post(web, "capture_status", "{}", 200, &status)
	if !status.Running || status.Mode != "debug" || status.SessionID != "" {
		t.Fatal("device status exposed another session")
	}

	var ref recordRef
	for _, source := range []string{workingSet, closedHistory} {
		q := recordsQuery{Source: source, SessionID: id, Filter: recordFilter{UpstreamCode: new(503)}}
		var page recordsPage
		d.post(web, "records_list", q, 200, &page)
		if len(page.Items) != 1 || page.Matched != 1 || page.Total != 6 || !page.ScanComplete || page.Incomplete {
			t.Fatal(page)
		}
		if ref.RecordID != "" && page.Items[0].Ref != ref {
			t.Fatal("source switched identity")
		}
		ref = page.Items[0].Ref
		for _, p := range []testPeer{web, ai} {
			var detail recordDetail
			d.post(p, "records_get", recordLookup{ref, source, page.Version}, 200, &detail)
			if detail.Ref != ref || detail.UpstreamCode != 503 || detail.DurationMs == nil || *detail.DurationMs != 910 || !detail.HasResponse {
				t.Fatal(detail)
			}
		}
		d.post(ai, "records_get", recordLookup{ref, source, "stale"}, 409, nil)
		q.SessionID = other
		d.post(web, "records_list", q, 404, nil)
		q.SessionID = id
		q.Filter = recordFilter{}
		q.Limit = 1
		d.post(ai, "records_list", q, 200, &page)
		q.Cursor = page.Next
		if q.Cursor == "" || !strings.Contains(d.post(web, "records_list", q, 409, nil), "cursor_expired") {
			t.Fatal("cross-grant cursor")
		}
	}
	var otherPage recordsPage
	d.post(ai, "records_list", recordsQuery{SessionID: other, Source: workingSet}, 200, &otherPage)
	d.post(web, "records_get", recordLookup{Ref: otherPage.Items[0].Ref, Source: workingSet}, 404, nil)
	q := recordsQuery{SessionID: id, Source: closedHistory, pageRequest: pageRequest{Limit: 1}}
	var page recordsPage
	d.post(ai, "records_list", q, 200, &page)
	q.Cursor = page.Next
	d.host(command{Op: "remoteRevoke", ID: ai.id})
	d.post(ai, "records_list", q, 401, nil)
	d.post(ai, "records_get", recordLookup{Ref: ref, Source: closedHistory}, 401, nil)
	d.post(web, "records_get", recordLookup{Ref: ref, Source: closedHistory}, 200, nil)
	next := d.pair("mcp")
	d.host(command{Op: "remoteApprove", ID: next.id, IDs: []string{id, other}})
	d.post(next, "records_list", q, 409, nil)
	d.post(ai, "capabilities", "{}", 401, nil)
	d.host(command{Op: "remoteStop"})
	if conn, err := net.DialTimeout("tcp", strings.TrimPrefix(d.base, "http://"), time.Second); err == nil {
		conn.Close()
		t.Fatal("listener survived stop")
	}
	after, _ := e.localReader(d.root).captureStatus()
	if after != capture || !reflect.DeepEqual(before, e.snapshot(0)) {
		t.Fatal("remote changed capture or working set")
	}
}

func TestRemoteHTTPBoundary(t *testing.T) {
	d := startRemoteTest(t)
	for _, path := range []string{"/", "/app.js", "/config.js", "/capture.js", "/messages.js", "/extensions.js", "/mutations.js", "/tools.js", "/app.css"} {
		resp, err := d.http.Get(d.base + path)
		if err != nil {
			t.Fatal(err)
		}
		data, err := io.ReadAll(resp.Body)
		resp.Body.Close()
		if err != nil || resp.StatusCode != 200 || len(data) == 0 || !strings.Contains(resp.Header.Get("Content-Security-Policy"), "frame-ancestors 'none'") {
			t.Fatal(path, err)
		}
	}
	for _, change := range []func(*http.Request){
		func(r *http.Request) { r.Host = "untrusted.example" },
		func(r *http.Request) { r.Header.Set("Origin", "https://untrusted.example") },
		func(r *http.Request) { r.Header.Add("Origin", d.base); r.Header.Add("Origin", "null") },
		func(r *http.Request) { r.URL.RawQuery = "id=x" },
		func(r *http.Request) { r.Method = "OPTIONS" },
		func(r *http.Request) { r.Header.Set("Content-Type", "text/plain") },
	} {
		r, _ := http.NewRequest("POST", d.base+"/v1/pair", strings.NewReader(`{"client":"mcp"}`))
		r.Header.Set("Content-Type", "application/json")
		change(r)
		resp, err := d.http.Do(r)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode < 400 || resp.Header.Get("Access-Control-Allow-Origin") != "" {
			t.Fatal("unsafe request allowed")
		}
	}
	d.post(testPeer{}, "pair", `{"client":"web"}`, 400, nil)
	p := d.pair("mcp")
	for _, ids := range [][]string{nil, {"../"}, {"*"}, {p.id, p.id}, make([]string, 17)} {
		if _, err := d.e.remoteCommand(command{Op: "remoteApprove", ID: p.id, IDs: ids}); err != errReadInvalid {
			t.Fatal("invalid grant", err)
		}
	}
	d.host(command{Op: "remoteApprove", ID: p.id, IDs: []string{uid()}})
	for _, op := range []string{"remoteApprove", "remoteStart", "remoteStop", "remoteStandby", "switch", "command", "recordOpen", "recordDelete", "rules", "replay"} {
		d.post(p, op, "{}", 404, nil)
	}
	for _, body := range []string{`{"Path":"/"}`, `{"Op":"switch"}`, `{"FD":0}`, `{"limit":81}`, "{}{}", "null", "[]", strings.Repeat(" ", 4096) + "{}"} {
		d.post(p, "sessions_list", body, 400, nil)
	}
	d.post(p, "capabilities", `{"local":true}`, 400, nil)
	d.post(p, "records_list", `{"filter":{"url":"secret"}}`, 400, nil)
}

func TestRemoteConfirmationDeadline(t *testing.T) {
	d := startRemoteTest(t)
	web, ai := d.pair("web"), d.pair("mcp")
	d.host(command{Op: "remoteApprove", ID: ai.id, IDs: []string{uid()}})
	// Both displayed deadlines are still in the future, but two minutes
	// have elapsed. Only the already approved grant can outlive confirmation.
	control := &d.e.remote
	control.mu.Lock()
	for _, p := range control.current.peers {
		p.confirmUntil = time.Now().Add(-time.Second)
	}
	control.mu.Unlock()
	if _, err := d.e.remoteCommand(command{Op: "remoteApprove", ID: web.id, IDs: []string{uid()}}); err != errReadMissing {
		t.Fatal("accepted a late confirmation", err)
	}
	d.post(web, "capabilities", "{}", 401, nil)
	d.post(ai, "capabilities", "{}", 200, nil)
	d.pair("web")
}

func TestRemoteExpirationSlowClientAndRestart(t *testing.T) {
	d := startRemoteTest(t)
	old := d.pair("web")
	control := &d.e.remote
	control.mu.Lock()
	s := control.current
	s.peers["web"].info.ExpiresMs = time.Now().Add(-time.Second).UnixMilli()
	control.mu.Unlock()
	d.post(old, "sessions_list", "{}", 401, nil)
	web := d.pair("web")
	if _, err := d.e.remoteCommand(command{Op: "remoteApprove", ID: old.id, IDs: []string{uid()}}); err != errReadMissing {
		t.Fatal("stale approval")
	}
	d.host(command{Op: "remoteApprove", ID: web.id, IDs: []string{uid()}})
	slow, err := net.DialTimeout("tcp", s.host, time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer slow.Close()
	fmt.Fprintf(slow, "POST /v1/sessions_list HTTP/1.1\r\nHost: %s\r\nOrigin: %s\r\nAuthorization: Bearer %s\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{", s.host, d.base, web.token)
	deadline := time.Now().Add(2 * time.Second)
	for {
		control.mu.Lock()
		active := len(s.active)
		control.mu.Unlock()
		if active > 0 {
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("slow request never registered")
		}
		time.Sleep(time.Millisecond)
	}
	d.host(command{Op: "remoteRevoke", ID: web.id})
	slow.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := slow.Read(make([]byte, 1)); err != io.EOF {
		t.Fatal("slow connection still open", err)
	}
	d.host(command{Op: "remoteStop"})
	port := d.host(command{Op: "remoteStart", Path: d.root}).Port
	d.base = fmt.Sprintf("http://127.0.0.1:%d", port)
	d.post(web, "capabilities", "{}", 401, nil)
}

// Stall an archive operation at the cold-index wait. Both a disappearing
// client and a phone-side revoke must free its slot without waiting for I/O.
func TestRemoteCancelsArchiveRead(t *testing.T) {
	for _, how := range []string{"disconnect", "revoke", "stop"} {
		t.Run(how, func(t *testing.T) {
			d := startRemoteTest(t)
			id := importShop(t, d.e, d.root)
			p := d.pair("mcp")
			d.host(command{Op: "remoteApprove", ID: p.id, IDs: []string{id}})
			cache := &d.e.recordingIndex
			cache.mu.Lock()
			blocked := make(chan struct{})
			cache.building = blocked
			cache.mu.Unlock()
			defer close(blocked)
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			body, _ := json.Marshal(recordsQuery{SessionID: id, Source: closedHistory})
			r, _ := http.NewRequestWithContext(ctx, "POST", d.base+"/v1/records_list", bytes.NewReader(body))
			r.Header.Set("Content-Type", "application/json")
			r.Header.Set("Authorization", "Bearer "+p.token)
			done := make(chan *http.Response, 1)
			go func() {
				resp, _ := d.http.Do(r)
				done <- resp
			}()
			await := func(n int) {
				t.Helper()
				deadline := time.Now().Add(2 * time.Second)
				for len(d.e.reads.slots) != n {
					if time.Now().After(deadline) {
						t.Fatalf("wanted %d occupied slots", n)
					}
					time.Sleep(time.Millisecond)
				}
			}
			await(1)
			switch how {
			case "disconnect":
				cancel()
			case "revoke":
				d.host(command{Op: "remoteRevoke", ID: p.id})
			case "stop":
				d.host(command{Op: "remoteStop"})
			}
			await(0)
			// Cancellation can reach the handler before the socket is closed.
			// The only permitted response in that race is an explicit denial.
			if resp := <-done; resp != nil {
				defer resp.Body.Close()
				raw, err := io.ReadAll(resp.Body)
				if how == "disconnect" || resp.StatusCode != http.StatusUnauthorized ||
					err != nil || strings.TrimSpace(string(raw)) != `{"error":"unauthorized"}` {
					t.Fatalf("unexpected canceled response: %d %q %v", resp.StatusCode, raw, err)
				}
			}
			if how == "disconnect" {
				d.post(p, "capabilities", "{}", 200, nil)
			}
		})
	}
}

func TestRemoteListenerExpires(t *testing.T) {
	d := startRemoteTest(t)
	p := d.pair("mcp")
	status := d.host(command{Op: "remoteApprove", ID: p.id, IDs: []string{uid()}})
	d.host(command{Op: "remoteStandby", ID: status.Window, Device: captureDevice{Standby: true, BackgroundStart: true}})
	d.e.remote.mu.Lock()
	s := d.e.remote.current
	peer := s.peers["mcp"]
	s.timer.Reset(time.Millisecond)
	d.e.remote.mu.Unlock()
	select {
	case <-peer.ctx.Done():
	case <-time.After(2 * time.Second):
		t.Fatal("remote timer did not revoke the grant")
	}
	if state := d.host(command{Op: "remoteStatus"}); state.Port != 0 || len(state.Peers) > 0 {
		t.Fatal("remote still active after timer")
	}
	if d.e.control.standby || !d.e.control.requiresWorkspace() {
		t.Fatal("standby survived expiration")
	}
}

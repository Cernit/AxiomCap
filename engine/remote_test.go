package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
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

	"dev.axiomcap/remote"
)

type remoteTest struct {
	t          *testing.T
	e          *Engine
	root, base string
	start      command
	pin        string
	guest      testPeer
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
	d := &remoteTest{t: t, e: newEngine(), root: t.TempDir()}
	if d.host(command{Op: "remoteStatus"}).Port != 0 {
		t.Fatal("listener enabled by default")
	}
	d.start = command{Op: "remoteStart", Path: d.root, Out: t.TempDir()}
	d.setIdentity()
	d.open()
	t.Cleanup(func() { d.host(command{Op: "remoteStop"}) })
	return d
}

func (d *remoteTest) setIdentity() {
	d.t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		d.t.Fatal(err)
	}
	d.start.Data, err = x509.MarshalPKIXPublicKey(&key.PublicKey)
	if err != nil {
		d.t.Fatal(err)
	}
	d.e.remote.sign = func(_, digest []byte) ([]byte, error) { return ecdsa.SignASN1(rand.Reader, key, digest) }
}

func (d *remoteTest) open() {
	d.t.Helper()
	port := d.host(d.start).Port
	d.base = fmt.Sprintf("https://127.0.0.1:%d", port)
	d.pin = d.e.remote.trust.Phone
	d.guest = d.computer()
	if d.host(d.start).Port != port || d.e.remote.current.host != strings.TrimPrefix(d.base, "https://") {
		d.t.Fatal("listener is not idempotent")
	}
}

// A restarted listener may bind the same address immediately. Force a new
// handshake so the assertion tests the saved identity, not an idle socket
// whose close notification is still in the client's TCP receive queue.
func (d *remoteTest) reopen(peers ...testPeer) {
	d.t.Helper()
	for _, peer := range peers {
		peer.http.CloseIdleConnections()
	}
	d.open()
}

type testPeer struct {
	id, key string
	http    *http.Client
	config  *tls.Config
}

func (d *remoteTest) computer() testPeer {
	d.t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		d.t.Fatal(err)
	}
	cert, err := remote.Certificate(key, x509.ExtKeyUsageClientAuth)
	if err != nil {
		d.t.Fatal(err)
	}
	pin := d.pin
	config := &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{cert}, InsecureSkipVerify: true,
		VerifyConnection: func(cs tls.ConnectionState) error { return remote.Verify(cs, x509.ExtKeyUsageServerAuth, pin) }}
	httpClient := &http.Client{Transport: &http.Transport{TLSClientConfig: config}, Timeout: 5 * time.Second}
	d.t.Cleanup(httpClient.CloseIdleConnections)
	return testPeer{key: remote.ID(cert.Leaf), http: httpClient, config: config}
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
	if p.http == nil {
		p = d.guest
	}
	resp, err := p.http.Do(req)
	if err != nil {
		d.t.Fatal(op, err)
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil || resp.StatusCode != status || resp.Header.Get("Cache-Control") != "no-store" {
		d.t.Fatalf("%s: status %d want %d, err %v", op, resp.StatusCode, status, err)
	}
	for _, forbidden := range []string{d.root, p.key, "Ticket", "Authorization"} {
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

func (d *remoteTest) request(name string) testPeer {
	d.t.Helper()
	p := d.computer()
	nonce := remote.Nonce()
	raw, _ := json.Marshal(remote.PairRequest{Name: name, Commitment: remote.Commit(p.key, nonce)})
	resp, err := p.http.Post(d.base+"/v1/pair", "application/json", bytes.NewReader(raw))
	if err != nil {
		d.t.Fatal(err)
	}
	defer resp.Body.Close()
	var offer remote.PairResponse
	if json.NewDecoder(resp.Body).Decode(&offer) != nil || len(offer.Nonce) != 32 {
		d.t.Fatal("pairing offer", resp.Status)
	}
	binding, err := remote.Binding(resp.TLS)
	if err != nil {
		d.t.Fatal(err)
	}
	code := remote.Code(binding, p.key, d.pin, nonce, offer.Nonce)
	p.id = offer.Request
	var result remote.PairResponse
	earliest := time.Now().Add(5 * time.Minute).UnixMilli()
	body := d.post(p, "pair", remote.PairRequest{Request: p.id, Nonce: nonce}, 200, &result)
	if bytes.Contains([]byte(body), []byte(`"code"`)) || result.Paired ||
		result.ExpiresMs < earliest || result.ExpiresMs > time.Now().Add(5*time.Minute).UnixMilli() {
		d.t.Fatal("unexpected response", body)
	}
	state := d.host(command{Op: "remoteStatus"})
	if len(state.Peers) == 0 || state.Peers[0].ID != p.id || state.Peers[0].Code != code || len(code) != 6 || state.Peers[0].ExpiresMs != result.ExpiresMs {
		d.t.Fatal("pairing comparison failed", state)
	}
	if !strings.Contains(d.post(p, "sessions_list", "{}", 403, nil), "needs_device_action") {
		d.t.Fatal("missing phone approval")
	}
	return p
}

func (d *remoteTest) pair(name string) testPeer {
	d.t.Helper()
	p := d.request(name)
	d.host(command{Op: "remoteApprove", ID: p.id})
	return p
}

func (d *remoteTest) revoke(p testPeer) {
	d.t.Helper()
	d.host(command{Op: "remoteRevoke", ID: p.id})
	// The client can pool a connection before the server marks it idle.
	// Revocation may close it in that window, so check the revoked
	// identity on a fresh connection.
	p.http.CloseIdleConnections()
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
	d.post(d.guest, "pair", `{"client":"mcp"}`, 400, nil)
	var list sessionPage
	raw := d.post(web, "sessions_list", "{}", 200, &list)
	if list.Total != 3 || !strings.Contains(raw, other) || !strings.Contains(raw, id) {
		t.Fatal(list)
	}
	d.post(ai, "sessions_list", "{}", 200, &list)
	if list.Total != 3 {
		t.Fatal(list.Total)
	}
	var caps remoteCapabilities
	d.post(ai, "capabilities", "{}", 200, &caps)
	if caps.APIVersion != "v1" || !slices.Contains(caps.Operations, "capture_status") {
		t.Fatal("incorrect capabilities", caps)
	}
	d.post(ai, "capture_status", "{}", 200, nil)
	var status captureStatus
	d.post(web, "capture_status", "{}", 200, &status)
	if !status.Running || status.Mode != "debug" || status.SessionID != e.session {
		t.Fatal("missing active session")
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
		d.post(web, "records_list", q, 200, nil)
		q.SessionID = id
		q.Filter = recordFilter{}
		q.Limit = 1
		d.post(ai, "records_list", q, 200, &page)
		q.Cursor = page.Next
		if q.Cursor == "" || !strings.Contains(d.post(web, "records_list", q, 409, nil), "cursor_expired") {
			t.Fatal("cross-client cursor")
		}
	}
	var otherPage recordsPage
	d.post(ai, "records_list", recordsQuery{SessionID: other, Source: workingSet}, 200, &otherPage)
	d.post(web, "records_get", recordLookup{Ref: otherPage.Items[0].Ref, Source: workingSet}, 200, nil)
	q := recordsQuery{SessionID: id, Source: closedHistory, pageRequest: pageRequest{Limit: 1}}
	var page recordsPage
	d.post(ai, "records_list", q, 200, &page)
	q.Cursor = page.Next
	d.revoke(ai)
	d.post(ai, "records_list", q, 401, nil)
	d.post(ai, "records_get", recordLookup{Ref: ref, Source: closedHistory}, 401, nil)
	d.post(web, "records_get", recordLookup{Ref: ref, Source: closedHistory}, 200, nil)
	next := d.pair("mcp")

	d.post(next, "records_list", q, 409, nil)
	d.post(ai, "capabilities", "{}", 401, nil)
	d.host(command{Op: "remoteStop"})
	if conn, err := net.DialTimeout("tcp", strings.TrimPrefix(d.base, "https://"), time.Second); err == nil {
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
	p := d.pair("mcp")
	for _, path := range []string{"/", "/app.js", "/config.js", "/capture.js", "/messages.js", "/extensions.js", "/mutations.js", "/tools.js", "/repeater.js", "/workspace.js", "/app.css"} {
		resp, err := p.http.Get(d.base + path)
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
		resp, err := p.http.Do(r)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode < 400 || resp.Header.Get("Access-Control-Allow-Origin") != "" {
			t.Fatal("unsafe request allowed")
		}
	}
	d.post(testPeer{}, "pair", `{"client":"web"}`, 400, nil)
	if _, err := d.e.remoteCommand(command{Op: "remoteApprove", ID: p.id}); err != errReadMissing {
		t.Fatal("reused pairing request")
	}
	for _, op := range []string{"remoteApprove", "remoteStart", "remoteStop", "remoteStandby", "switch", "command", "recordOpen", "sessionDelete", "rules", "replay"} {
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
	ai := d.pair("mcp")
	web := d.request("web")
	control := &d.e.remote
	control.mu.Lock()
	control.current.pairing.deadline = time.Now().Add(-time.Second)
	control.mu.Unlock()
	if _, err := d.e.remoteCommand(command{Op: "remoteApprove", ID: web.id}); err != errReadMissing {
		t.Fatal("accepted a late confirmation", err)
	}
	d.post(web, "capabilities", "{}", 401, nil)
	d.post(ai, "capabilities", "{}", 200, nil)
	d.pair("web")
}

func TestRemoteExpirationSlowClientAndRestart(t *testing.T) {
	d := startRemoteTest(t)
	old := d.request("web")
	control := &d.e.remote
	control.mu.Lock()
	s := control.current
	s.pairing.info.ExpiresMs = time.Now().Add(-time.Second).UnixMilli()
	control.mu.Unlock()
	d.post(old, "sessions_list", "{}", 401, nil)
	web := d.pair("web")
	if _, err := d.e.remoteCommand(command{Op: "remoteApprove", ID: old.id}); err != errReadMissing {
		t.Fatal("stale approval")
	}
	slow, err := tls.Dial("tcp", s.host, web.config)
	if err != nil {
		t.Fatal(err)
	}
	defer slow.Close()
	fmt.Fprintf(slow, "POST /v1/sessions_list HTTP/1.1\r\nHost: %s\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{", s.host)
	deadline := time.Now().Add(2 * time.Second)
	for {
		control.mu.Lock()
		active := 0
		for conn := range s.active {
			if conn.RemoteAddr().String() == slow.LocalAddr().String() {
				active++
			}
		}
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
	d.reopen(web)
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

			done := make(chan *http.Response, 1)
			go func() {
				resp, _ := p.http.Do(r)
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

func TestRemoteShutdownPreservesTrustAndRevokesRuntime(t *testing.T) {
	d := startRemoteTest(t)
	p := d.pair("PC")
	status := d.host(command{Op: "remoteStatus"})
	d.host(command{Op: "remoteStandby", ID: status.Window, Device: captureDevice{Standby: true, BackgroundStart: true}})
	peer := d.e.remote.current.peers[p.key]
	stopped := d.host(command{Op: "remoteStop"})
	if peer.ctx.Err() == nil || stopped.Port != 0 || len(stopped.Peers) != 1 || d.e.control.standby || !d.e.control.requiresWorkspace() {
		t.Fatal(stopped)
	}
	d.reopen(p)
	d.post(p, "capabilities", "{}", 200, nil)
	d.host(command{Op: "remoteStop"})
	d.host(command{Op: "remoteRevoke", ID: p.id})
	d.reopen(p)
	d.post(p, "capabilities", "{}", 401, nil)
}

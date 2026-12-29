package main

import (
	"bytes"
	"context"
	"crypto"
	"crypto/x509"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"dev.axiomcap/remote"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestCLIConnectShareRediscoverAndForget(t *testing.T) {
	ctx := t.Context()
	d := &desktop{dir: t.TempDir()}
	client, err := (&desktop{dir: d.dir}).identity(true)
	if err != nil {
		t.Fatal(err)
	}
	cert := testCert(t, x509.ExtKeyUsageServerAuth)
	id := remote.ID(cert.Leaf)
	pc := remote.ID(client.Leaf)
	var mu sync.Mutex
	var paired bool
	var commitment, binding, nonce []byte
	displayed := make(chan string, 1)
	const request = "0123456789abcdef01234567"
	handler := func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		if r.Method != "POST" || r.Header.Get("Origin") != "" || r.Header.Get("Authorization") != "" || remote.ID(r.TLS.PeerCertificates[0]) != pc {
			t.Error("unexpected client")
			w.WriteHeader(401)
			return
		}
		switch r.URL.Path {
		case "/v1/pair":
			var q remote.PairRequest
			if err := json.NewDecoder(r.Body).Decode(&q); err != nil {
				t.Error(err)
				return
			}
			if paired {
				json.NewEncoder(w).Encode(remote.PairResponse{Paired: true})
				return
			}
			if q.Request == "" {
				if len(q.Commitment) != 32 || q.Name == "" || len(q.Nonce) != 0 {
					t.Error("invalid offer")
				}
				var err error
				binding, err = remote.Binding(r.TLS)
				if err != nil {
					t.Error(err)
				}
				commitment = q.Commitment
				nonce = remote.Nonce()
				json.NewEncoder(w).Encode(remote.PairResponse{Nonce: nonce, Request: request})
				return
			}
			if q.Request != request || !bytes.Equal(commitment, remote.Commit(pc, q.Nonce)) {
				t.Error("wrong commitment")
				return
			}
			code := remote.Code(binding, pc, id, q.Nonce, nonce)
			displayed <- code[:3] + " " + code[3:]
			paired = true // simulate confirming the matching code on Android
			json.NewEncoder(w).Encode(remote.PairResponse{Request: request, ExpiresMs: time.Now().Add(time.Minute).UnixMilli()})
		case "/v1/unpair":
			if !paired {
				t.Error("unexpected unpair")
			}
			paired = false
			io.WriteString(w, "{}")
		case "/v1/capabilities", "/v1/sessions_list":
			if !paired {
				t.Error("operation before confirmation")
			}
			io.WriteString(w, `{"apiVersion":"v1","items":[]}`)
		default:
			t.Error("unexpected operation", r.URL.Path)
		}
	}
	first := testServer(t, cert, handler)
	run := func(args ...string) string {
		t.Helper()
		var out bytes.Buffer
		if err := d.run(ctx, args, strings.NewReader("{}"), &out); err != nil {
			t.Fatal(args, err)
		}
		return out.String()
	}
	// Start stdio before pairing. A CLI invocation changes what the already
	// running server sees without giving MCP a way to select a destination.
	session := connectTestClient(t, d.phone(""))
	mcpRead := func(expectError bool) {
		t.Helper()
		reply, err := session.CallTool(ctx, &mcp.CallToolParams{Name: "sessions_list", Arguments: map[string]any{}})
		if err != nil || reply.IsError != expectError {
			t.Fatal(reply, err)
		}
	}
	mcpRead(true)
	shown := run("connect", first.Listener.Addr().String())
	select {
	case expected := <-displayed:
		if !strings.Contains(shown, expected) {
			t.Fatal(shown, expected)
		}
	default:
		t.Fatal("no comparison on phone")
	}
	mcpRead(false)
	var caps toolJSON
	if err := json.Unmarshal([]byte(run("call", "capabilities")), &caps); err != nil || caps["serverVersion"] != executableVersion || caps["restartRequired"] != false || caps["apiVersion"] != "v1" {
		t.Fatal(err, caps)
	}
	for _, arg := range []string{"identity", "devices.json"} {
		raw, _ := os.ReadFile(filepath.Join(d.dir, arg))
		if bytes.Contains(raw, []byte(request)) || bytes.Contains(raw, client.Certificate[0]) || bytes.Contains(raw, []byte("nonce")) {
			t.Fatal("pair material stored")
		}
	}
	if got := run("devices"); got != "* "+id[:12]+"  "+first.Listener.Addr().String()+"  可连接  [已选中]\n" {
		t.Fatal(got)
	}
	if !strings.Contains(run("call", "sessions_list", "-"), "items") {
		t.Fatal("missing CLI result")
	}
	run("disconnect")
	if got := run("devices"); got != "  "+id[:12]+"  "+first.Listener.Addr().String()+"  可连接\n" {
		t.Fatal(got)
	}
	mcpRead(true)
	if s := run("connect", id[:12]); strings.Contains(s, "配对码") {
		t.Fatal("unnecessary pairing")
	}
	renewed, err := remote.Certificate(cert.PrivateKey.(crypto.Signer), x509.ExtKeyUsageServerAuth)
	if err != nil {
		t.Fatal(err)
	}
	moved := testServer(t, renewed, handler)
	address := moved.Listener.Addr().String()
	if s := run("connect", address); strings.Contains(s, "配对码") {
		t.Fatal("new address required pairing")
	}
	first.Close()
	var spoofed atomic.Int32
	imposter := testServer(t, testCert(t, x509.ExtKeyUsageServerAuth), func(http.ResponseWriter, *http.Request) { spoofed.Add(1) })
	old := device{ID: id, Address: "192.168.1.101:9527"}
	if err := d.update(func(s *devices) error { s.Phones = []device{old}; return nil }); err != nil {
		t.Fatal(err)
	}
	// Redirect the stale address to an unrelated TLS identity on loopback.
	d.current, d.cached = old, target(imposter.Listener.Addr().String(), id, client)
	d.discover = func(ctx context.Context, visit func(string) bool) {
		if visit(imposter.Listener.Addr().String()) || !visit(address) {
			t.Error("discovery trusted the wrong phone")
		}
	}
	mcpRead(false)
	if dev, err := d.selected(""); err != nil || dev.ID != id || dev.Address != address || spoofed.Load() != 0 {
		t.Fatal(dev, err)
	}
	if _, err := d.selected(strings.Repeat("0", 64)); err != errIdentity {
		t.Fatal("web changed target")
	}
	// Forget can find a moved phone even after disconnect. It may never
	// target the device that took the old IP or require another pairing.
	run("disconnect")
	if err := d.update(func(s *devices) error { s.Phones = []device{old}; return nil }); err != nil {
		t.Fatal(err)
	}
	d.current, d.cached = old, target(imposter.Listener.Addr().String(), id, client)
	run("forget", id[:12])
	if spoofed.Load() != 0 {
		t.Fatal("sent unpair to the wrong device")
	}
	mcpRead(true)
	if got := run("devices"); !strings.Contains(got, "尚未配对") {
		t.Fatal(got)
	}
	if s, err := d.load(); err != nil || len(s.Phones) != 0 || s.Active != "" {
		t.Fatal(s, err)
	}
	mu.Lock()
	defer mu.Unlock()
	if paired {
		t.Fatal("phone still trusts connector")
	}
}

func TestDevicesChecksSavedAddressesWithoutChangingSelection(t *testing.T) {
	d := &desktop{dir: t.TempDir(), cert: testCert(t, x509.ExtKeyUsageClientAuth)}
	offlineCert := testCert(t, x509.ExtKeyUsageServerAuth)
	offline := testServer(t, offlineCert, nil)
	selected := device{ID: remote.ID(offlineCert.Leaf), Address: offline.Listener.Addr().String()}

	cert := testCert(t, x509.ExtKeyUsageServerAuth)
	var requests atomic.Int32
	server := testServer(t, cert, func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.Method != http.MethodPost || r.URL.Path != "/v1/capabilities" {
			t.Error("unexpected request", r.Method, r.URL.Path)
		}
		w.WriteHeader(http.StatusUnauthorized)
		io.WriteString(w, `{"error":"unauthorized"}`)
	})
	revoked := device{ID: remote.ID(cert.Leaf), Address: server.Listener.Addr().String()}
	wrong := device{ID: remote.ID(testCert(t, x509.ExtKeyUsageServerAuth).Leaf), Address: revoked.Address}
	if err := d.update(func(s *devices) error {
		s.Active, s.Phones = selected.ID, []device{selected, revoked, wrong}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	offline.Close() // Turning off remote access keeps the pairing on disk.
	var out bytes.Buffer
	if err := d.run(t.Context(), []string{"devices"}, nil, &out); err != nil {
		t.Fatal(err)
	}
	want := "* " + selected.ID[:12] + "  " + selected.Address + "  无法连接此地址  [已选中]\n" +
		"  " + revoked.ID[:12] + "  " + revoked.Address + "  未授权，请重新配对\n" +
		"  " + wrong.ID[:12] + "  " + wrong.Address + "  手机身份不匹配\n"
	if out.String() != want || requests.Load() != 1 {
		t.Fatal(out.String(), requests.Load())
	}
	if got, err := d.selected(""); err != nil || got != selected {
		t.Fatal(got, err)
	}
}

func TestDevicesMissingIdentityKeepsLocalRecordsVisible(t *testing.T) {
	d := &desktop{dir: t.TempDir()}
	cert := testCert(t, x509.ExtKeyUsageServerAuth)
	server := testServer(t, cert, func(http.ResponseWriter, *http.Request) { t.Error("unexpected request") })
	dev := device{ID: remote.ID(cert.Leaf), Address: server.Listener.Addr().String()}
	if err := d.update(func(s *devices) error { s.Phones = []device{dev}; return nil }); err != nil {
		t.Fatal(err)
	}
	var out bytes.Buffer
	if err := d.run(t.Context(), []string{"devices"}, nil, &out); err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(out.String(), dev.ID[:12]+"  "+dev.Address+"  在线（请运行 axiomcap-mcp connect 手机IP 重新配对）") {
		t.Fatal(out.String())
	}
	server.Close()
	out.Reset()
	if err := d.run(t.Context(), []string{"devices"}, nil, &out); err != nil || !strings.Contains(out.String(), "无法连接此地址") {
		t.Fatal(out.String(), err)
	}
	if _, err := os.Stat(filepath.Join(d.dir, "identity")); !os.IsNotExist(err) {
		t.Fatal("listing devices must not create a replacement identity")
	}
}

func TestDevicesSlowAddressDoesNotBlockOtherPhones(t *testing.T) {
	t.Parallel()
	// Leave the first connection waiting for a TLS handshake.
	slow, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer slow.Close()
	cert := testCert(t, x509.ExtKeyUsageServerAuth)
	online := testServer(t, cert, func(w http.ResponseWriter, r *http.Request) {
		io.WriteString(w, `{"apiVersion":"v1"}`)
	})
	d := &desktop{dir: t.TempDir(), cert: testCert(t, x509.ExtKeyUsageClientAuth)}
	got := d.deviceStatuses(t.Context(), []device{
		{ID: strings.Repeat("a", 64), Address: slow.Addr().String()},
		{ID: remote.ID(cert.Leaf), Address: online.Listener.Addr().String()},
	})
	if got[0] != "检测超时" || got[1] != "可连接" {
		t.Fatal(got)
	}
}

func TestDeviceSelectionAmbiguity(t *testing.T) {
	s := devices{Phones: []device{{ID: strings.Repeat("a", 64)}, {ID: strings.Repeat("a", 63) + "b"}}}
	for _, id := range []string{"", "a", "aaaaaaaa"} {
		if _, err := s.find(id); err == nil {
			t.Fatal("ambiguous selection", id)
		}
	}
	s.Active = s.Phones[1].ID
	if got, err := s.find(""); err != nil || got != s.Phones[1] {
		t.Fatal("selected", got, err)
	}
}

func TestForgetOfflineRequiresExplicitIDAndKeepsOtherDevices(t *testing.T) {
	d := &desktop{dir: t.TempDir()}
	current := device{ID: strings.Repeat("a", 64), Address: "192.168.1.100:9527"}
	old := device{ID: strings.Repeat("b", 64), Address: current.Address}
	if err := d.update(func(s *devices) error { s.Active = current.ID; s.Phones = []device{current, old}; return nil }); err != nil {
		t.Fatal(err)
	}
	for _, id := range []string{"", "b", old.ID[:12]} {
		var output bytes.Buffer
		err := d.run(t.Context(), []string{"forget", "--local", id}, nil, &output)
		if (id == old.ID[:12]) != (err == nil) {
			t.Fatal(id, err)
		}
		if err == nil && !strings.Contains(output.String(), "原手机仍可能信任本机") {
			t.Fatal(output.String())
		}
	}
	got, err := d.load()
	if err != nil || got.Active != current.ID || len(got.Phones) != 1 || got.Phones[0] != current {
		t.Fatal(got, err)
	}
	if _, err := os.Stat(filepath.Join(d.dir, "identity")); !os.IsNotExist(err) {
		t.Fatal("offline removal must not access signing keys")
	}
}

func TestDesktopProfileSurvivesRename(t *testing.T) {
	legacy, current := t.TempDir(), t.TempDir()
	t.Setenv("AXIOM_MCP_HOME", legacy)
	t.Setenv("AXIOMCAP_MCP_HOME", current)
	d, err := openDesktop()
	if err != nil || d.dir != current {
		t.Fatal("new profile", err)
	}
	t.Setenv("AXIOMCAP_MCP_HOME", "relative")
	if _, err := openDesktop(); err == nil || !strings.Contains(err.Error(), "AXIOMCAP_MCP_HOME") {
		t.Fatal("new directory validation", err)
	}
	if err := os.Unsetenv("AXIOMCAP_MCP_HOME"); err != nil {
		t.Fatal(err)
	}
	d, err = openDesktop()
	if err != nil || d.dir != legacy {
		t.Fatal("legacy profile", err)
	}
}

package main

import (
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func TestLANLaunchValidation(t *testing.T) {
	pin := strings.Repeat("01", 32)
	for _, address := range []string{"example.org:80", "127.0.0.1:8080", "192.168.0.1", "10.0.0.2:0", "10.0.0.2:70/",
		"192.168.1.1:123@10.0.0.2:123", "203.0.113.2:443", "[::1]:443", "https://10.0.0.2:44"} {
		if _, err := lanPhone(address, pin); err == nil {
			t.Errorf("accepted endpoint %s", address)
		}
	}
	for _, invalid := range []string{"", pin[2:], pin + "11", strings.Repeat("GG", 32)} {
		if _, err := lanPhone("10.0.0.2:54", invalid); err == nil {
			t.Fatal("accepted invalid fingerprint")
		}
	}
	p, err := lanPhone("192.168.1.2:123", pin)
	if err != nil || p.origin != "https://192.168.1.2:123" || p.client.Transport.(*http.Transport).Proxy != nil {
		t.Fatal("LAN destination", err)
	}
}

func pinnedTestPhone(t *testing.T, h http.HandlerFunc) *phone {
	t.Helper()
	s := httptest.NewUnstartedServer(h)
	s.Config.ErrorLog = log.New(io.Discard, "", 0)
	s.StartTLS()
	t.Cleanup(s.Close)
	hash := sha256.Sum256(s.Certificate().Raw)
	p, err := lanPhone("192.168.1.2:123", hex.EncodeToString(hash[:]))
	if err != nil {
		t.Fatal(err)
	}
	p.origin = s.URL
	p.client = phoneClient(pinnedTLS("127.0.0.1", hash[:]))
	return p
}

func TestLANMCPPinnedBeforeRequest(t *testing.T) {
	var requests atomic.Int32
	p := pinnedTestPhone(t, func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.TLS.Version != tls.VersionTLS13 || r.Header.Get("Origin") != "" {
			t.Error("incorrect role or TLS")
		}
		if r.URL.Path == "/v1/pair" {
			io.WriteString(w, `{"token":"phone-grant","code":"012345","expiresMs":12345}`)
		} else if r.Method == "GET" || r.Header.Get("Authorization") == "Bearer phone-grant" {
			io.WriteString(w, `{"instanceId":"test-phone"}`)
		} else {
			t.Error("missing token")
		}
	})
	c := connectTestClient(t, p)
	for _, name := range []string{"pair", "capabilities"} {
		r, err := c.CallTool(t.Context(), &mcp.CallToolParams{Name: name, Arguments: map[string]any{}})
		if err != nil || r.IsError {
			t.Fatal("stdio tool", name, err)
		}
		raw, _ := json.Marshal(r)
		if strings.Contains(string(raw), "phone-grant") {
			t.Fatal("grant reached model")
		}
	}
	resp, err := p.client.Get(p.origin)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	sum := sha256.Sum256(resp.TLS.PeerCertificates[0].Raw)
	for _, config := range []*tls.Config{pinnedTLS("192.168.1.2", sum[:]), pinnedTLS("127.0.0.1", make([]byte, 32))} {
		bad := &phone{origin: p.origin, client: phoneClient(config)}
		if err := bad.post(t.Context(), "capabilities", "secret", struct{}{}, &struct{}{}); !errors.Is(err, errIdentity) {
			t.Fatal("wrong IP or fingerprint accepted", err)
		}
	}
	if requests.Load() != 3 {
		t.Fatal("sent HTTP before verifying phone")
	}
}

func TestLANBrowserBoundary(t *testing.T) {
	var requests atomic.Int32
	p := pinnedTestPhone(t, func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.Header.Get("Cookie") != "" || r.Header.Get("X-Forwarded-Host") != "" {
			t.Error("forwarded arbitrary headers")
		}
		w.Header().Set("Set-Cookie", "private=bad")
		if r.Method == "GET" {
			w.Header().Set("Content-Security-Policy", "frame-ancestors 'none'")
			io.WriteString(w, "<html>")
			return
		}
		if r.Header.Get("Origin") != "https://"+r.Host {
			t.Error("web became MCP")
		}
		switch r.URL.Path {
		case "/v1/pair":
			if r.Header.Get("Authorization") != "" {
				t.Error("credential on pair")
			}
			io.WriteString(w, `{"token":"phone-grant","code":"012345","expiresMs":12345}`)
		case "/v1/capabilities":
			if r.Header.Get("Authorization") != "Bearer phone-grant" {
				t.Error("wrong credential")
			}
			io.WriteString(w, "{}")
		case "/v1/records_get":
			http.Redirect(w, r, "/outside", 307)
		default:
			t.Error("unexpected path", r.URL.Path)
		}
	})
	b := &browser{host: "127.0.0.1:3456", phone: p}
	request := func(path, handle string, status int, change func(*http.Request)) []byte {
		t.Helper()
		r := httptest.NewRequest("POST", path, strings.NewReader(`{"client":"web"}`))
		r.Host = b.host
		r.Header.Set("Origin", "http://"+b.host)
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("Cookie", "unwanted=1")
		r.Header.Set("X-Forwarded-Host", "unwanted.test")
		if handle != "" {
			r.Header.Set("Authorization", "Bearer "+handle)
		}
		if change != nil {
			change(r)
		}
		w := httptest.NewRecorder()
		b.ServeHTTP(w, r)
		if w.Code != status || w.Header().Get("Cache-Control") != "no-store" || w.Header().Get("Set-Cookie") != "" ||
			w.Header().Get("Location") != "" || strings.Contains(w.Body.String(), "phone-grant") {
			t.Fatalf("bad status or leaked data %s %d want %d", path, w.Code, status)
		}
		if r.Method == "GET" && w.Code == 200 && w.Header().Get("Content-Security-Policy") == "" {
			t.Error("lost CSP")
		}
		return w.Body.Bytes()
	}
	for _, change := range []func(*http.Request){
		func(r *http.Request) { r.Host = "other.example" },
		func(r *http.Request) { r.Header.Del("Origin") },
		func(r *http.Request) { r.Header.Set("Origin", "null") },
		func(r *http.Request) { r.Header.Add("Origin", "http://"+b.host) },
		func(r *http.Request) { r.Header.Set("Content-Type", "text/plain") },
		func(r *http.Request) { r.Method = "OPTIONS" },
	} {
		request("/v1/pair", "", 403, change)
	}
	for _, path := range []string{"/v1/pair?query", "/v1/%70air", "/v1/../pair", "//example.org/v1/pair"} {
		request(path, "", 403, nil)
	}
	request("/v1/pair", "", 400, func(r *http.Request) { r.Body = io.NopCloser(strings.NewReader(strings.Repeat("x", 4097))) })
	request("/v1/capabilities", "phone-grant", 401, nil)
	if requests.Load() != 0 {
		t.Fatal("forwarded invalid requests")
	}
	request("/", "", 200, func(r *http.Request) { r.Method = "GET"; r.Header.Del("Origin") })
	var out struct{ Token string }
	if json.Unmarshal(request("/v1/pair", "", 200, nil), &out) != nil || len(out.Token) < 24 {
		t.Fatal("local handle missing")
	}
	request("/v1/capabilities", out.Token, 200, nil)
	request("/v1/records_get", out.Token, 502, nil)
	request("/v1/pair", "", 200, nil)
	request("/v1/capabilities", out.Token, 401, nil)
	if requests.Load() != 5 {
		t.Fatal("followed redirect or reused grant")
	}
}

package main

import (
	"bufio"
	"bytes"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestCaptureAppsValidation(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "guard", Backend: "vpn", Target: "dev.guard"})
	prev := e.session
	apps := &captureApps{"include", []string{"dev.a", "dev.b"}}
	for _, c := range []Config{
		{Apps: &captureApps{"include", nil}},
		{Apps: &captureApps{"exclude", nil}},
		{Apps: &captureApps{"all", []string{"dev.a"}}},
		{Apps: &captureApps{"include", []string{"dev.a", "dev.axiomcap"}}},
		{Apps: &captureApps{"exclude", []string{"dev.a", ""}}},
		{Apps: &captureApps{"include", []string{"dev.a", "dev.a"}}},
		{Apps: &captureApps{"exclude", []string{"dev.a,dev.b"}}},
		{Apps: apps, Target: "dev.a"},
		{Apps: apps, Mode: "guard"},
	} {
		c.Backend = "tproxy"
		if err := c.validateCapture(); err == nil {
			t.Fatal("accepted invalid application scope", c)
		}
		if _, err := e.execute(command{Op: "switch", Config: c}, nil); err == nil || prev != e.session {
			t.Fatal("invalid scope interrupted previous session")
		}
	}
	e.switchMode(Config{Mode: "off"})
}

func TestCaptureAppsProxyAndHistory(t *testing.T) {
	// Only in-scope apps should hit the block rule. Out-of-scope requests
	// arrive unmodified at the origin, with no records or plugin activity.
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		w.WriteHeader(204)
	}))
	defer origin.Close()
	port := origin.Listener.Addr().(*net.TCPAddr).Port
	for _, mode := range []string{"include", "exclude"} {
		t.Run(mode, func(t *testing.T) {
			e := newEngine()
			apps := &captureApps{mode, []string{"dev.a", "dev.b"}}
			o := diskTestOptions(t)
			c := Config{Mode: "debug", Backend: "vpn", Apps: apps, HTTPS: true, Recording: o,
				Rules: []Rule{{Enabled: true, Path: "/local", Action: "block"}}}
			if err := c.validateCapture(); err != nil {
				t.Fatal(err)
			}
			ctx := e.switchMode(c)
			expected := map[string]bool{}
			for _, name := range []string{"dev.a", "dev.b", "dev.c", "dev.a.extra", "", "dev.axiomcap"} {
				f := flow{App: name, Host: "api.test", IP: "127.0.0.1", Port: port}
				want := name == "dev.a" || name == "dev.b"
				if mode == "exclude" {
					want = name == "dev.c" || name == "dev.a.extra"
				}
				if c.debugHTTPS(f) != want {
					t.Fatalf("unexpected TLS scope for %q", name)
				}
				client, proxy := net.Pipe()
				client.SetDeadline(time.Now().Add(3 * time.Second))
				go e.tcp(ctx, f, proxy, nil)
				if _, err := fmt.Fprint(client, "GET /local HTTP/1.1\r\nHost: api.test\r\nConnection: close\r\n\r\n"); err != nil {
					t.Fatal(err)
				}
				reply, err := http.ReadResponse(bufio.NewReader(client), nil)
				if err != nil {
					t.Fatal(err)
				}
				io.Copy(io.Discard, reply.Body)
				reply.Body.Close()
				client.Close()
				status := 204
				if want {
					status = 403
					expected[name] = true
					waitFor(t, e, func(x Exchange) bool { return x.App == name && x.DeliveredCode == status })
				}
				if reply.StatusCode != status {
					t.Fatalf("app %q got %d want %d", name, reply.StatusCode, status)
				}
			}
			m := stopDisk(t, e)
			if m.Count != len(expected) || len(e.rows) != len(expected) {
				t.Fatalf("unexpected records %+v", m)
			}
			for _, x := range e.rows {
				if !expected[x.App] {
					t.Fatal("recorded a different application", x.App)
				}
			}
			list := diskCall(t, newEngine(), command{Op: "recordList", Path: o.Dir})["Items"].([]recordingStatus)
			if len(list) != 1 || !apps.equal(list[0].Apps) || list[0].Target != "" {
				t.Fatalf("lost target list after restart: %+v", list)
			}
		})
	}
}

func TestCaptureAppsUDPForwarding(t *testing.T) {
	for _, mode := range []string{"include", "exclude"} {
		e := newEngine()
		c := Config{Mode: "debug", Backend: "tproxy", Apps: &captureApps{mode, []string{"dev.a", "dev.b"}}}
		ctx := e.switchMode(c)
		origin := listenUDP(t)
		for _, name := range []string{"dev.c", "dev.a"} {
			client, front := listenUDP(t), listenUDP(t)
			f := flow{App: name, IP: "127.0.0.1", Port: origin.LocalAddr().(*net.UDPAddr).Port}
			go e.udp(ctx, f, &udpPeer{UDPConn: front}, nil)
			origin.SetDeadline(time.Now().Add(3 * time.Second))
			client.SetDeadline(time.Now().Add(3 * time.Second))
			if _, err := client.WriteToUDP([]byte(name), front.LocalAddr().(*net.UDPAddr)); err != nil {
				t.Fatal(err)
			}
			buffer := make([]byte, 128)
			n, peer, err := origin.ReadFromUDP(buffer)
			if err != nil || string(buffer[:n]) != name {
				t.Fatalf("datagram did not reach origin: %s %v", name, err)
			}
			if _, err = origin.WriteToUDP(buffer[:n], peer); err != nil {
				t.Fatal(err)
			}
			if n, err = client.Read(buffer); err != nil || string(buffer[:n]) != name {
				t.Fatalf("datagram response: %s %v", name, err)
			}
		}
		e.switchMode(Config{Mode: "off"})
		want := "dev.a"
		if mode == "exclude" {
			want = "dev.c"
		}
		rows := e.snapshot(0).(map[string]any)["Rows"].([]Summary)
		if len(rows) != 1 || rows[0].App != want {
			t.Fatal(mode, rows)
		}
	}
}

func TestObserverCaptureApps(t *testing.T) {
	for _, mode := range []string{"include", "exclude"} {
		e := newEngine()
		apps := &captureApps{mode, []string{"dev.a", "dev.b", "com.example.verylongapp"}}
		e.switchMode(Config{Mode: "debug", Backend: "ecapture", Apps: apps})
		o := observer{engine: e, session: e.session, apps: apps}
		names := []string{"", "dev.a:worker", "dev.c", "dev.axiomcap:worker", "dev.b", "ple.verylongapp",
			"OkHttp Dispatch", "e.verylongapp:x", "com.example.ver"}
		for _, direction := range []string{"request", "response"} {
			for i, name := range names {
				body := fmt.Sprintf("GET /%d HTTP/1.1\r\nHost: api.test\r\n\r\n", i)
				if direction == "response" {
					body = fmt.Sprintf("HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\n%d", i)
				}
				event := observeTestEvent(direction, "", body)
				event.process = name
				want := mode == "include" && (i == 1 || i == 4) || mode == "exclude" && i == 2
				if o.observe(event) != want {
					t.Fatalf("%s %s %q want %v", mode, direction, name, want)
				}
			}
		}
		for _, x := range e.rows {
			if x.Response == nil || !bytes.Equal(x.Response.Body, []byte(x.Path[1:])) {
				t.Fatal("filtered request shifted response", x)
			}
		}
		if len(o.waiting) != 0 {
			t.Fatal(o.waiting)
		}
		e.switchMode(Config{Mode: "off"})
	}
}

func TestCaptureAppsSubscription(t *testing.T) {
	golden := observerFixture(t)
	for _, mode := range []string{"include", "exclude"} {
		c := Config{Mode: "debug", Backend: "ecapture", Apps: &captureApps{mode, []string{"dev.sample", "dev.second"}}}
		names := []string{"dev.sample", "dev.second", "dev.thirdx"}
		count := 1
		if mode == "include" {
			c.AutoObserver, c.ObserverToken = true, "00112233445566778899aabbccddeeff"
			names[1], names[2] = names[2], names[1]
			count = 2
		}
		// Use equal-length substitutions in upstream v2.12 frames. Finish with
		// an in-scope response so the assertions run after all six events.
		frames := [][]byte{golden[0]}
		for _, name := range names {
			for _, frame := range golden[1:] {
				frames = append(frames, bytes.ReplaceAll(frame, []byte("dev.sample"), []byte(name)))
			}
		}
		port, closed := runFeedAt(t, "/"+c.ObserverToken, frames)
		c.ObserverPort = port
		e := newEngine()
		if _, err := e.execute(command{Op: "switch", Config: c}, nil); err != nil {
			t.Fatal(err)
		}
		waitFor(t, e, func(x Exchange) bool { return x.App == names[2] && x.Code == 200 })
		e.switchMode(Config{Mode: "off"})
		select {
		case <-closed:
		case <-time.After(2 * time.Second):
			t.Fatal("subscription did not close")
		}
		if len(e.rows) != count {
			t.Fatal(mode, len(e.rows))
		}
		for _, x := range e.rows {
			if !x.ReadOnly || !c.Apps.allows("", x.App) || x.Response == nil || string(x.Response.Body) != "pong" {
				t.Fatal(mode, x)
			}
		}
	}
}

func TestCaptureAppsNetworkGrant(t *testing.T) {
	apps := &captureApps{"include", []string{"dev.a", "dev.b"}}
	e := newEngine()
	c := installTestPlugin(t, e, bundled(t, "weak-network"))
	c.Config = Config{Mode: "debug", Backend: "vpn", Apps: apps}
	c.Action = "previewNetwork"
	if _, err := e.pluginCommand(c); err == nil {
		t.Fatal("multi-app selection granted an unrestricted profile")
	}
	c.Plugin.Scope = pluginScope{App: "dev.other"}
	c.Action = "settings"
	pluginCall(t, e, c)
	c.Action = "previewNetwork"
	if _, err := e.pluginCommand(c); err == nil {
		t.Fatal("granted a profile for an unrelated app")
	}
	setNetwork(t, e, c, pluginScope{Host: "api.test"}, map[string]any{"mode": "高延迟"})
	e.switchMode(c.Config)
	req, _ := http.NewRequest("GET", "https://api.test/items", nil)
	for _, id := range []string{"dev.a", "dev.b", "dev.other", ""} {
		s := e.plugins.simulate(flow{App: id, Host: "api.test"}, req, e.session)
		if (s != nil) != (id == "dev.a" || id == "dev.b") {
			t.Fatal(id, s)
		}
	}
	for _, next := range []*captureApps{nil, {"exclude", apps.Packages}, {"include", []string{"dev.a", "dev.c"}}} {
		e.switchMode(Config{Mode: "off"})
		pluginCall(t, e, prepareNetwork(t, e, c))
		e.switchMode(Config{Mode: "debug", Backend: "vpn", Apps: next})
		if e.plugins.network != nil {
			t.Fatal("grant survived a scope change", next)
		}
	}
	e.switchMode(Config{Mode: "off"})
}

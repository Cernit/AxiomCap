package main

import (
	"context"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

func (h *pluginHost) simulate(f flow, req *http.Request, session string) *simulation {
	_, _, sim := h.requestHooks(f, req, session)
	return sim
}

func prepareNetwork(t *testing.T, e *Engine, c command) command {
	t.Helper()
	c.Action = "previewNetwork"
	if e.cfg.Mode == "debug" {
		c.Session = e.session
	}
	result, err := e.pluginCommand(c)
	if err != nil {
		t.Fatal(err)
	}
	c.Action = "enable"
	c.Token = result.(map[string]any)["Token"].(string)
	return c
}

func setNetwork(t *testing.T, e *Engine, c command, scope pluginScope, values map[string]any) {
	t.Helper()
	c.Action = "settings"
	c.Plugin.Scope, c.Plugin.Values = scope, values
	pluginCall(t, e, c)
	pluginCall(t, e, prepareNetwork(t, e, c))
}

func TestNetworkProfileScope(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Backend: "vpn"})
	c := installTestPlugin(t, e, bundled(t, "weak-network"))
	setNetwork(t, e, c, pluginScope{Host: "api.test", Method: "GET", Path: "/items"}, map[string]any{
		"mode": "自定义", "delayMs": 40.0, "jitterMs": 10.0, "dropPercent": 100.0, "stallMs": 10.0,
	})
	req, _ := http.NewRequest("GET", "http://api.test/items?x=2", nil)
	f := flow{Host: "api.test"}
	for range 100 {
		s := e.plugins.simulate(f, req, e.session)
		if s == nil || !s.Disconnect || s.DelayMs < 40 || s.DelayMs > 60 {
			t.Fatal(s)
		}
	}
	if e.plugins.simulate(f, req, "stale") != nil || e.plugins.simulate(flow{Host: "other.test"}, req, e.session) != nil {
		t.Fatal("wrong session or host")
	}
	req.Method = "POST"
	if e.plugins.simulate(f, req, e.session) != nil {
		t.Fatal("wrong method")
	}
	req.Method = "GET"
	req.Header.Set("Upgrade", "websocket")
	if e.plugins.simulate(f, req, e.session) != nil {
		t.Fatal("protocol upgrade")
	}
}

func TestNetworkDelayAndDisconnect(t *testing.T) {
	r := setup(t)
	c := installTestPlugin(t, r.Engine, bundled(t, "weak-network"))
	setNetwork(t, r.Engine, c, pluginScope{App: "probe", Path: "/items"}, map[string]any{"mode": "自定义", "delayMs": 100.0})
	start := time.Now()
	pending := r.fetch(t.Context(), "/items")
	waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "模拟延迟" })
	other := <-r.fetch(t.Context(), "/other")
	if other.code != 200 || <-r.origin != "/other" {
		t.Fatal("blocked unrelated request")
	}
	if got := <-pending; got.code != 200 || time.Since(start) < 100*time.Millisecond {
		t.Fatal(got)
	}
	<-r.origin
	setNetwork(t, r.Engine, c, pluginScope{App: "probe"}, map[string]any{"mode": "自定义", "dropPercent": 100.0})
	if got := <-r.fetch(t.Context(), "/fails"); got.code != 0 || r.count.Load() != 2 {
		t.Fatal("upstream saw simulated interruption", got)
	}
	waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "模拟中断" && x.Delivered == nil && x.Code == 0 })
	c.Action = "disable"
	pluginCall(t, r.Engine, c)
	if got := <-r.fetch(t.Context(), "/fails"); got.code != 200 {
		t.Fatal(got)
	}
}

func TestNetworkDisableDuringDelay(t *testing.T) {
	r := setup(t)
	c := installTestPlugin(t, r.Engine, bundled(t, "weak-network"))
	setNetwork(t, r.Engine, c, pluginScope{App: "probe"}, map[string]any{"mode": "自定义", "delayMs": 30000.0})
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	first := r.fetch(ctx, "/items")
	waiting := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "模拟延迟" })
	pluginCall(t, r.Engine, command{Action: "clearNetwork"})
	// The next request bypasses shaping immediately, while the first keeps
	// its original profile until the client cancels.
	next, stop := context.WithTimeout(t.Context(), 3*time.Second)
	defer stop()
	if got := <-r.fetch(next, "/items"); got.code != 200 || r.count.Load() != 1 {
		t.Fatal("unexpected delivery after disabling", got)
	}
	cancel()
	if got := <-first; got.code != 0 {
		t.Fatal("delayed request reached origin", got)
	}
	x := waitFor(t, r.Engine, func(x Exchange) bool { return x.ID == waiting.ID && x.State == "模拟期间取消" })
	if x.Simulation == nil || x.Simulation.DelayMs != 30000 || r.count.Load() != 1 {
		t.Fatal("lost original simulation or forwarded cancelled request", x)
	}
}

func TestConditionedHTTP2And3(t *testing.T) {
	for _, proto := range []string{"HTTPS/2", "HTTPS/3"} {
		t.Run(proto, func(t *testing.T) {
			r := multiplex(t, proto, http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				b, _ := io.ReadAll(req.Body)
				w.Write(b)
			}))
			c := installTestPlugin(t, r.Engine, bundled(t, "weak-network"))
			setNetwork(t, r.Engine, c, pluginScope{Host: "api.test"}, map[string]any{"mode": "自定义", "upKiB": 20.0, "downKiB": 20.0})
			payload := strings.Repeat("x", 2048)
			start := time.Now()
			res, err := r.client.Post(r.url+"/a", "text/plain", strings.NewReader(payload))
			if err != nil {
				t.Fatal(err)
			}
			defer res.Body.Close()
			b, err := io.ReadAll(res.Body)
			if err != nil || string(b) != payload || time.Since(start) < 200*time.Millisecond {
				t.Fatal(err, len(b), time.Since(start))
			}
			waitFor(t, r.Engine, func(x Exchange) bool {
				return x.State == "已完成" && x.Simulation != nil && x.Simulation.UpKiB == 20
			})
		})
	}
}

func TestRateLimitCancellation(t *testing.T) {
	ctx, cancel := context.WithCancel(t.Context())
	done := make(chan error, 1)
	go func() {
		_, err := io.Copy(io.Discard, &pacedReader{ctx, strings.NewReader(strings.Repeat("z", 8192)), 1024})
		done <- err
	}()
	cancel()
	select {
	case err := <-done:
		if err != context.Canceled {
			t.Fatal(err)
		}
	case <-time.After(time.Second):
		t.Fatal("blocked")
	}
}

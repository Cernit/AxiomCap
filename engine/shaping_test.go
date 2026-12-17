package main

import (
	"context"
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

func TestNetworkProfileScope(t *testing.T) {
	p := networkProfile{Host: "api.test", Method: "GET", Path: "/items", DelayMs: 40, JitterMs: 10, DropPercent: 100, StallMs: 10}
	base := Config{Mode: "debug", Network: &p}
	req, _ := http.NewRequest("GET", "http://api.test/items?x=2", nil)
	f := flow{Host: "api.test"}
	for range 100 {
		s := base.simulate(f, req)
		if s == nil || !s.Disconnect || s.DelayMs < 40 || s.DelayMs > 60 {
			t.Fatal(s)
		}
	}
	for _, cfg := range []Config{{Mode: "guard", Network: &p}, {Mode: "debug", Backend: "ecapture", Network: &p}, {Mode: "debug"}} {
		if cfg.simulate(f, req) != nil {
			t.Fatal("outside debug proxy")
		}
	}
	for _, bad := range []networkProfile{{DelayMs: 1}, {App: "a", UpKiB: -100}, {Host: "api.test", DownKiB: 70000}, {App: "a", DropPercent: 101}, {App: "a", DelayMs: 30001}, {App: "a", JitterMs: -1}, {App: "a"}} {
		if bad.validate() == nil {
			t.Fatal("invalid profile", bad)
		}
	}
	if base.simulate(flow{Host: "other.test"}, req) != nil {
		t.Fatal("wrong host")
	}
	req.Method = "POST"
	if base.simulate(f, req) != nil {
		t.Fatal("wrong method")
	}
}

func TestNetworkDelayAndDisconnect(t *testing.T) {
	r := setup(t)
	r.updateRules(Config{Network: &networkProfile{App: "probe", Path: "/items", DelayMs: 100}})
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
	r.updateRules(Config{Network: &networkProfile{App: "probe", DropPercent: 100}})
	if got := <-r.fetch(t.Context(), "/fails"); got.code != 0 || r.count.Load() != 2 {
		t.Fatal("upstream saw simulated interruption", got)
	}
	waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "模拟中断" && x.Delivered == nil && x.Code == 0 })
	r.rules(nil)
	if got := <-r.fetch(t.Context(), "/fails"); got.code != 200 {
		t.Fatal(got)
	}
}

func TestConditionedHTTP2And3(t *testing.T) {
	for _, proto := range []string{"HTTPS/2", "HTTPS/3"} {
		t.Run(proto, func(t *testing.T) {
			r := multiplex(t, proto, http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
				b, _ := io.ReadAll(req.Body)
				w.Write(b)
			}))
			r.updateRules(Config{Network: &networkProfile{Host: "api.test", UpKiB: 20, DownKiB: 20}})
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

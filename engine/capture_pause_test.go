package main

import (
	"bytes"
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func setPause(t *testing.T, e *Engine, paused bool) {
	t.Helper()
	op := "resumeCapture"
	if paused {
		op = "pauseCapture"
	}
	_, session, _ := e.config()
	if _, err := e.execute(command{Op: op, Session: session}, nil); err != nil {
		t.Fatal(err)
	}
	health, err := e.execute(command{Op: "health"}, nil)
	if err != nil || health.(map[string]any)["CapturePaused"] != paused {
		t.Fatal(health, err)
	}
}

func TestCapturePausePreservesPendingAndSkipsNewRequests(t *testing.T) {
	r := setup(t, rule("request", "/wait"), rule("response", "/items"), rule("block", "/blocked"))
	session := r.session
	before := r.fetch(t.Context(), "/wait")
	first := pending(t, r.Engine)
	setPause(t, r.Engine, true)
	ctx, cancel := context.WithTimeout(t.Context(), 3*time.Second)
	defer cancel()
	for _, path := range []string{"/wait", "/items"} {
		if got := <-r.fetch(ctx, path); got.code != 200 {
			t.Fatal(path, got)
		}
	}
	if got := <-r.fetch(ctx, "/blocked"); got.code != 403 {
		t.Fatal("pause bypassed blocking rule", got)
	}
	if x, _ := r.lookup(first.ID); x.Ticket != first.Ticket {
		t.Fatal("lost pending breakpoint")
	}
	if err := r.resolve(first.Ticket, decision{Action: pass}); err != nil {
		t.Fatal(err)
	}
	if got := <-before; got.code != 200 {
		t.Fatal(got)
	}
	setPause(t, r.Engine, false)
	after := r.fetch(t.Context(), "/items")
	second := pending(t, r.Engine)
	if second.Session != session || second.State != "等待响应" {
		t.Fatal(second)
	}
	if err := r.resolve(second.Ticket, decision{Action: pass}); err != nil {
		t.Fatal(err)
	}
	if got := <-after; got.code != 200 || len(r.snapshot(0).(map[string]any)["Rows"].([]Summary)) != 2 {
		t.Fatal(got, r.snapshot(0))
	}
}

func TestCapturePauseDoesNotBackfillLargeBodies(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: diskTestOptions(t)})
	body := bytes.Repeat([]byte("x"), bodyLimit+1)
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, req *http.Request) {
		data, err := io.ReadAll(req.Body)
		if err != nil || !bytes.Equal(data, body) {
			t.Error("upload changed", err)
		}
		// Resume while the original request is still in flight.
		if _, err := e.execute(command{Op: "resumeCapture", Session: e.session}, nil); err != nil {
			t.Error(err)
		}
		w.Write(body)
	}))
	defer origin.Close()
	front := httptest.NewServer(e.handler(flow{}, origin.Listener.Addr().String(), false, e.session))
	defer front.Close()
	setPause(t, e, true)
	for range 2 {
		resp, err := front.Client().Post(front.URL, "application/octet-stream", bytes.NewReader(body))
		if err != nil {
			t.Fatal(err)
		}
		data, err := io.ReadAll(resp.Body)
		resp.Body.Close()
		if err != nil || !bytes.Equal(data, body) {
			t.Fatal("download changed", err)
		}
	}
	waitFor(t, e, func(x Exchange) bool { return x.State == "已完成" })
	if status := stopDisk(t, e); status.Count != 1 || len(e.rows) != 1 {
		t.Fatal(status, len(e.rows))
	}
}

func TestCapturePauseObserverKeepsFIFOAndIsSessionScoped(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug", Backend: "ecapture"})
	o := observer{engine: e, session: e.session, target: "dev.sample"}
	for _, path := range []string{"/paused", "/resumed"} {
		setPause(t, e, path == "/paused")
		if !o.observe(observeTestEvent("request", "", "GET "+path+" HTTP/1.1\r\nHost: test\r\n\r\n")) {
			t.Fatal(path)
		}
	}
	for _, status := range []string{"404 Missing", "200 OK"} {
		if !o.observe(observeTestEvent("response", "", "HTTP/1.1 "+status+"\r\nContent-Length: 0\r\n\r\n")) {
			t.Fatal(status)
		}
	}
	if len(e.order) != 1 || e.rows[e.order[0]].Path != "/resumed" || e.rows[e.order[0]].Code != 200 {
		t.Fatal(e.rows)
	}
	setPause(t, e, true)
	e.switchMode(Config{Mode: "debug"})
	if _, err := e.execute(command{Op: "pauseCapture", Session: o.session}, nil); err == nil || e.cfg.capturePaused {
		t.Fatal("pause leaked into next session")
	}
	e.switchMode(Config{Mode: "guard"})
	if _, err := e.execute(command{Op: "pauseCapture", Session: e.session}, nil); err == nil {
		t.Fatal("paused guard")
	}
}

func TestCapturePauseUDPResumesOnExistingFlow(t *testing.T) {
	e := newEngine()
	ctx := e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	front, dst := listenUDP(t), listenUDP(t)
	client, err := net.Dial("udp", front.LocalAddr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	go e.udp(ctx, flow{IP: "127.0.0.1", Port: dst.LocalAddr().(*net.UDPAddr).Port}, &udpPeer{UDPConn: front}, nil)
	for _, data := range []string{"paused", "resumed"} {
		setPause(t, e, data == "paused")
		if _, err := client.Write([]byte(data)); err != nil {
			t.Fatal(err)
		}
		dst.SetReadDeadline(time.Now().Add(2 * time.Second))
		buf := make([]byte, 32)
		n, _, err := dst.ReadFromUDP(buf)
		if err != nil || string(buf[:n]) != data {
			t.Fatal("datagram not forwarded", err)
		}
	}
	rows := e.snapshot(0).(map[string]any)["Rows"].([]Summary)
	if len(rows) != 1 || rows[0].Size != int64(len("resumed")) {
		t.Fatal(rows)
	}
}

package main

import (
	"context"
	"errors"
	"net/http"
	"slices"
	"strings"
	"time"
)

// Take one snapshot of both pre-forward hooks. Allocate the responder's
// ordinal before any simulated wait or interruption, even if it never runs.
func (h *pluginHost) requestHooks(f flow, req *http.Request, session string) (*pluginBinding, uint64, *simulation) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if session == "" || session != h.session {
		return nil, 0, nil
	}
	var sim *simulation
	if g := h.network; g != nil && g.session == session {
		sim = g.simulate(f, req)
	}
	for _, p := range h.list {
		items := p.pkg.Manifest.Contributes["responders"]
		if !p.saved.Enabled || len(items) == 0 || p.saved.Scope.Host == "" {
			continue
		}
		r := p.saved.Scope.rule("request")
		if !r.matches(f, req, 0, true) {
			continue
		}
		p.mem.sequence++
		return &pluginBinding{h, p, "responders", items[0]}, p.mem.sequence, sim
	}
	return nil, 0, sim
}

var errLocalOutput = errors.New("本地应答格式无效，请检查插件设置")

type localOutput struct {
	Status  int               `json:"status"`
	Headers map[string]string `json:"headers"`
	Body    string            `json:"body"`
	Delay   int               `json:"delayMs"`
}

func (b pluginBinding) provide(ctx context.Context, x Exchange, seq uint64) (*Message, int, error) {
	if !b.p.pkg.Manifest.allows("response.provide") {
		return nil, 0, errPluginChanged
	}
	if err := reserveScript(ctx); err != nil {
		return nil, 0, err
	}
	defer func() { <-scriptSlots }()
	data, _, _ := b.p.pkg.Manifest.context(x, false)
	data["sequence"] = seq
	in, rev, err := b.input(data, x.Session)
	if err != nil {
		return nil, 0, err
	}
	out, err := b.p.pkg.invoke(ctx, in, false)
	if err != nil {
		return nil, 0, err
	}
	var r localOutput
	if len(out.Patch)+len(out.Session)+len(out.Storage) > 0 || strictJSON(out.Value, &r) != nil ||
		r.Delay < 0 || r.Delay > 30000 || len(r.Headers) > 64 || strings.ContainsRune(r.Body, 0) ||
		r.Status == 206 || (r.Status == 205 && r.Body != "") {
		return nil, 0, errLocalOutput
	}
	m := &Message{Code: r.Status, Headers: http.Header{}, Body: []byte(r.Body)}
	for k, v := range r.Headers {
		name := http.CanonicalHeaderKey(k)
		if privateScriptHeader(name) || m.Headers[name] != nil {
			return nil, 0, errLocalOutput
		}
		m.Headers.Set(name, v)
	}
	if validate(m, false) != nil {
		return nil, 0, errLocalOutput
	}
	if x.Method == "HEAD" {
		m.Body = nil
		m.Size = 0
	}
	if err := b.commit(out, x.Session, rev); err != nil {
		return nil, 0, err
	}
	return m, r.Delay, nil
}

func (b pluginBinding) respond(in *http.Request, x *Exchange, seq uint64) (m *Message, err error) {
	start := time.Now()
	run := scriptRun{Name: b.p.pkg.Manifest.Name, PluginID: b.p.pkg.Manifest.ID, Action: b.kind, Result: "本地应答失败，未转发"}
	defer func() {
		run.Duration = time.Since(start).Milliseconds()
		b.record(run.Result, run.Duration)
		x.ScriptRuns = append(x.ScriptRuns, run)
	}()
	if in.Header.Get("Upgrade") != "" {
		return nil, errors.New("不支持协议升级")
	}
	complete, err := captureBody(x.Request, in.Body, in.ContentLength)
	if err != nil {
		return nil, errors.New("请求不完整")
	}
	if complete {
		x.Request.Trailers = trailers(in.Trailer)
	}
	// Independent replay could contact a real origin. Require creating a
	// separate test request instead of offering it for a local exchange.
	x.CanReplay = false
	m, delay, err := b.provide(in.Context(), *x, seq)
	if err != nil {
		return nil, err
	}
	if delay > 0 {
		timer := time.NewTimer(time.Duration(delay) * time.Millisecond)
		defer timer.Stop()
		select {
		case <-timer.C:
		case <-in.Context().Done():
			return nil, errors.New("请求已取消")
		}
	}
	b.host.mu.RLock()
	active := slices.Contains(b.host.list, b.p) && b.host.session == x.Session
	b.host.mu.RUnlock()
	if !active {
		return nil, errPluginChanged
	}
	run.Result = "已本地应答，未转发"
	return m, nil
}

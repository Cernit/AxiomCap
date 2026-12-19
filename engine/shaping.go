package main

import (
	"context"
	"errors"
	"io"
	"math/rand/v2"
	"net/http"
	"time"
)

// HTTP-level conditioning. Limit individual streams instead of sleeping in the
// shared transport, so unrelated h2/h3 streams and other apps remain usable.
type networkProfile struct {
	DelayMs     int `json:"delayMs"`
	JitterMs    int `json:"jitterMs"`
	UpKiB       int `json:"upKiB"`
	DownKiB     int `json:"downKiB"`
	DropPercent int `json:"dropPercent"`
	StallMs     int `json:"stallMs"`
}

func (p *networkProfile) decode(out pluginOutput) error {
	// Only these six integer fields may cross the boundary. In particular,
	// never let JS provide scope or silently turn null/NaN into zero.
	fields := map[string]*int{"delayMs": &p.DelayMs, "jitterMs": &p.JitterMs, "upKiB": &p.UpKiB,
		"downKiB": &p.DownKiB, "dropPercent": &p.DropPercent, "stallMs": &p.StallMs}
	var values map[string]*int
	invalid := errors.New("网络模拟只支持延迟、抖动、上下行限速、中断概率和额外等待的整数参数")
	if len(out.Patch)+len(out.Session)+len(out.Storage) != 0 || strictJSON(out.Value, &values) != nil {
		return invalid
	}
	for field, value := range values {
		if fields[field] == nil || value == nil {
			return invalid
		}
		*fields[field] = *value
	}
	if p.DelayMs < 0 || p.DelayMs > 30000 || p.JitterMs < 0 || p.JitterMs > 10000 ||
		p.UpKiB < 0 || p.UpKiB > 65536 || p.DownKiB < 0 || p.DownKiB > 65536 ||
		p.DropPercent < 0 || p.DropPercent > 100 || p.StallMs < 0 || p.StallMs > 60000 {
		return errors.New("请检查延迟、抖动、限速和中断参数")
	}
	if p.DropPercent == 0 && p.StallMs > 0 {
		return errors.New("中断前额外等待需要设置中断概率")
	}
	if p.DelayMs+p.JitterMs+p.UpKiB+p.DownKiB+p.DropPercent == 0 {
		return errors.New("请至少设置一项模拟条件")
	}
	return nil
}

type simulation struct {
	DelayMs, UpKiB, DownKiB int
	Disconnect              bool
}

func (g *networkGrant) simulate(f flow, req *http.Request) *simulation {
	if req.Header.Get("Upgrade") != "" || !g.apps.allows(g.target, f.App) || !g.scope.rule("request").matches(f, req, 0, true) {
		return nil
	}
	p := g.profile
	s := &simulation{DelayMs: p.DelayMs, UpKiB: p.UpKiB, DownKiB: p.DownKiB}
	if p.JitterMs > 0 {
		s.DelayMs = max(0, s.DelayMs+rand.IntN(2*p.JitterMs+1)-p.JitterMs)
	}
	if p.DropPercent > 0 && rand.IntN(100) < p.DropPercent {
		s.Disconnect = true
		s.DelayMs += p.StallMs
	}
	return s
}

func waitNetwork(ctx context.Context, d time.Duration) error {
	if d <= 0 {
		return ctx.Err()
	}
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

type pacedReader struct {
	ctx    context.Context
	source io.Reader
	bps    int
}

func (p *pacedReader) Read(dst []byte) (int, error) {
	if err := p.ctx.Err(); err != nil {
		return 0, err
	}
	n, err := p.source.Read(dst[:min(len(dst), max(1, p.bps/10), 32<<10)])
	if n > 0 {
		if cancelled := waitNetwork(p.ctx, time.Second*time.Duration(n)/time.Duration(p.bps)); cancelled != nil {
			return 0, cancelled
		}
	}
	return n, err
}

func (s *simulation) download(ctx context.Context, src io.Reader) io.Reader {
	if s == nil || s.DownKiB == 0 {
		return src
	}
	return &pacedReader{ctx, src, s.DownKiB * 1024}
}

func (s *simulation) upload(req *http.Request) {
	if s == nil || s.UpKiB == 0 || req.Body == nil || req.Body == http.NoBody {
		return
	}
	req.Body = struct {
		io.Reader
		io.Closer
	}{&pacedReader{req.Context(), req.Body, s.UpKiB * 1024}, req.Body}
	req.GetBody = nil
}

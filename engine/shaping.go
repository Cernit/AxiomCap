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
	App, Host, Path, Method string
	DelayMs, JitterMs       int
	UpKiB, DownKiB          int
	DropPercent, StallMs    int
}

func (p networkProfile) rule() Rule {
	return Rule{Enabled: true, Action: "request", App: p.App, Host: p.Host, Path: p.Path, Method: p.Method}
}

func (p *networkProfile) validate() error {
	if p == nil {
		return nil
	}
	if p.App == "" && p.Host == "" {
		return errors.New("请选择单个应用或指定测试主机")
	}
	if err := checkScope(p.rule()); err != nil {
		return err
	}
	if p.DelayMs < 0 || p.DelayMs > 30000 || p.JitterMs < 0 || p.JitterMs > 10000 ||
		p.UpKiB < 0 || p.UpKiB > 65536 || p.DownKiB < 0 || p.DownKiB > 65536 ||
		p.DropPercent < 0 || p.DropPercent > 100 || p.StallMs < 0 || p.StallMs > 60000 {
		return errors.New("请检查延迟、抖动、限速和中断参数")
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

func (c Config) simulate(f flow, req *http.Request) *simulation {
	p := c.Network
	if p == nil || c.Mode != "debug" || c.Backend == "ecapture" || req.Header.Get("Upgrade") != "" ||
		p.validate() != nil || !p.rule().matches(f, req, 0, true) {
		return nil
	}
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

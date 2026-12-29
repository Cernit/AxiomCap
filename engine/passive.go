package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"strings"
	"time"
)

// A check returns only references to reviewed, static descriptions. Never copy
// arbitrary strings produced from a URL, cookie, exception or body into a badge,
// notification or stored finding.
type issueSpec struct {
	ID         string `json:"id"`
	Title      string `json:"title"`
	Severity   string `json:"severity"`
	Confidence string `json:"confidence"`
	Location   string `json:"location"`
	Evidence   string `json:"evidence"`
	Advice     string `json:"advice"`
}

type finding struct {
	issueSpec
	Plugin  string `json:"plugin"`
	Name    string `json:"name"`
	Version string `json:"version"`
}

func (f finding) weight() int {
	return 96 + len(f.Plugin) + len(f.Name) + len(f.Version) + len(f.ID) + len(f.Title) + len(f.Severity) +
		len(f.Confidence) + len(f.Location) + len(f.Evidence) + len(f.Advice)
}

var severities = []string{"high", "medium", "low", "info"}

func validateIssues(defs []issueSpec) error {
	if len(defs) == 0 || len(defs) > 32 {
		return errors.New("自动检查须声明 1 至 32 条规则")
	}
	ids := make(map[string]bool)
	for _, d := range defs {
		if !pluginKey.MatchString(d.ID) || ids[d.ID] || !slices.Contains(severities, d.Severity) ||
			!slices.Contains([]string{"certain", "firm", "tentative"}, d.Confidence) ||
			!slices.Contains([]string{"request.url", "request.headers", "request.body", "response.headers", "response.body"}, d.Location) ||
			d.Title == "" || !safeLabel(d.Title, 64) || d.Evidence == "" || !safeLabel(d.Evidence, 200) ||
			d.Advice == "" || !safeLabel(d.Advice, 240) {
			return errors.New("检查规则 ID 重复或格式、位置、级别、说明无效")
		}
		ids[d.ID] = true
	}
	return nil
}

// Sensitive headers stay inside the host. Only presence and cookie flags are
// disclosed, never cookie names, values, domains, paths or raw header strings.
func headerMetadata(m *Message, at int64) map[string]any {
	if at <= 0 {
		at = time.Now().UnixMilli()
	}
	names := make([]string, 0, 6)
	for k, vs := range m.Headers {
		if sensitiveHeader(k) && slices.ContainsFunc(vs, func(v string) bool { return strings.TrimSpace(v) != "" }) {
			names = append(names, strings.ToLower(k))
		}
	}
	slices.Sort(names)
	flags := []map[string]bool{}
	for _, s := range m.Headers.Values("Set-Cookie") {
		c, err := http.ParseSetCookie(s)
		if err != nil || c.MaxAge < 0 || c.Value == "" || (c.MaxAge == 0 && !c.Expires.IsZero() && c.Expires.UnixMilli() <= at) {
			continue
		}
		flags = append(flags, map[string]bool{"secure": c.Secure, "httpOnly": c.HttpOnly,
			"sameSiteNone": c.SameSite == http.SameSiteNoneMode, "sameSite": c.SameSite != 0 && c.SameSite != http.SameSiteDefaultMode})
		if len(flags) == 64 {
			break
		}
	}
	return map[string]any{"present": names, "cookies": flags}
}

const (
	maxScanQueue     = 512
	maxDetachedBytes = 8 << 20
	scanBatchSize    = 12
	scanBatchBytes   = 128 << 10
	maxFindings      = 24
)

// The queue references live rows by ID. Only evicted rows for an active
// disk capture need a temporary immutable snapshot, with a separate budget.
// No decompression, JS, disk I/O or waiting on a consumer under Engine.mu.
type passiveQueue struct {
	detached map[string]Exchange
	retained int
	jobs     []*scanJob
	queued   map[string]*scanJob
	running  bool
}

func (q *passiveQueue) release(id string) {
	if old, ok := q.detached[id]; ok {
		q.retained -= 1024 + old.weight()
		delete(q.detached, id)
	}
}

// A burst can evict a record while its check is queued or running. Finish
// those checks for the disk copy without reinserting anything into the UI.
func (e *Engine) detachLocked(x Exchange) {
	q := &e.passive
	q.release(x.ID)
	if e.recordings[x.Session] == nil || x.isReplay() {
		return
	}
	if x.Scan == "pending" {
		cost := 1024 + x.weight()
		if q.retained+cost <= maxDetachedBytes && len(q.detached) < maxScanQueue {
			if q.detached == nil {
				q.detached = make(map[string]Exchange)
			}
			q.detached[x.ID] = x
			q.retained += cost
			return
		}
		x.Scan = "skipped"
		e.writeRecordLocked(x)
		return
	}
	// Even if the capture stops before a late upstream response arrives,
	// preserve what we did see while the row was still available.
	if x.State == "等待上游" || x.State == "模拟延迟" {
		x.Partial = true
		e.writeRecordLocked(x)
	}
}

type scanJob struct {
	finish      *recorder
	id, session string
	plugins     []*installedPlugin
}
type scanItem struct {
	x        Exchange
	findings []finding
	status   string
}

func (h *pluginHost) checks(x Exchange) []*installedPlugin {
	h.mu.RLock()
	defer h.mu.RUnlock()
	var checks []*installedPlugin
	for _, p := range h.list {
		if p.saved.Enabled && len(p.pkg.Manifest.Contributes["passive"]) != 0 && p.saved.Scope.matches(x) {
			checks = append(checks, p)
		}
	}
	return checks
}

func (e *Engine) enqueueChecksLocked(x *Exchange, manual bool) bool {
	if x.Request == nil || x.Method == "" || x.Ticket != "" || x.isReplay() {
		return false
	}
	phase := 3
	if !manual {
		if x.Session != e.session || e.cfg.Mode != "debug" {
			return false
		}
		switch x.State {
		case "等待上游", "已观察":
			phase = 1
		case "传输中":
			phase = 2
		case "已完成", "已修改", "交付中断", "响应不完整", "发送失败", "请求已取消", "协议升级":
		default:
			return false
		}
		if x.scanPhase >= phase {
			return false
		}
	}
	checks := e.plugins.checks(*x)
	if len(checks) == 0 {
		return false
	}
	x.scanPhase = phase
	q := &e.passive
	if job := q.queued[x.ID]; job != nil {
		job.plugins = checks
		x.Scan = "pending"
		return true
	}
	if len(q.jobs) >= maxScanQueue {
		x.Scan = "skipped"
		return false
	}
	if q.queued == nil {
		q.queued = make(map[string]*scanJob)
	}
	job := &scanJob{id: x.ID, session: x.Session, plugins: checks}
	q.jobs = append(q.jobs, job)
	q.queued[x.ID] = job
	x.Scan = "pending"
	if !q.running {
		q.running = true
		go e.runChecks()
	}
	return true
}

// Explicit re-check is useful for imported samples. It does not reach outside
// the loaded session and cannot trigger any active plugin or network operation.
func (e *Engine) recheck(session string) (any, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	count := 0
	if session == "" || session == e.session && e.cfg.Mode == "debug" {
		return nil, errors.New("请先停止抓包，再重新检查")
	}
	if e.recordings[session] != nil {
		return nil, errors.New("抓包记录仍在写入，完成后可重新检查")
	}
	for _, id := range e.order {
		x := e.rows[id]
		if x.Session != session || x.Scan == "pending" {
			continue
		}
		if e.enqueueChecksLocked(&x, true) {
			count++
		} else if x.Scan != "skipped" {
			continue
		}
		e.rev++
		x.changedAt = e.rev
		e.rows[id] = x
	}
	if count == 0 {
		return nil, errors.New("没有待检查的匹配请求，请核对插件范围和队列")
	}
	return map[string]int{"Count": count}, nil
}

func (e *Engine) nextScan() ([]scanItem, []*installedPlugin) {
	e.mu.Lock()
	defer e.mu.Unlock()
	q := &e.passive
	var batch []scanItem
	var first *scanJob
	bytes := 0
	for len(q.jobs) > 0 && len(batch) < scanBatchSize {
		j := q.jobs[0]
		if j.finish != nil {
			if first != nil {
				break
			}
			j.finish.close()
			q.jobs[0] = nil
			q.jobs = q.jobs[1:]
			continue
		}
		if first != nil && (first.session != j.session || !slices.Equal(first.plugins, j.plugins)) {
			break
		}
		x, ok := e.rows[j.id]
		if !ok {
			x, ok = q.detached[j.id]
		}
		cost := x.weight()
		if len(batch) > 0 && bytes+cost > scanBatchBytes {
			break
		}
		q.jobs[0] = nil
		q.jobs = q.jobs[1:]
		delete(q.queued, j.id)
		if !ok || x.Session != j.session || x.Scan != "pending" {
			continue
		}
		if first == nil {
			first = j
		}
		bytes += cost
		batch = append(batch, scanItem{x: x, status: "done"})
	}
	if first == nil {
		q.running = false
		return nil, nil
	}
	return batch, first.plugins
}

func (e *Engine) runChecks() {
	for {
		batch, checks := e.nextScan()
		if len(batch) == 0 {
			return
		}
		for _, p := range checks {
			e.checkBatch(p, batch)
		}
		e.mu.Lock()
		for _, item := range batch {
			x, live := e.rows[item.x.ID]
			if !live {
				x = e.passive.detached[item.x.ID]
			}
			if x.Session != item.x.Session || x.Scan != "pending" || x.scanPhase != item.x.scanPhase || e.passive.queued[x.ID] != nil {
				continue
			}
			// Disabling or replacing a plugin invalidates even a finished VM
			// whose output has not yet been published.
			e.plugins.mu.RLock()
			for _, p := range checks {
				if !slices.Contains(e.plugins.list, p) {
					item.status = "cancelled"
					item.findings = slices.DeleteFunc(item.findings, func(f finding) bool { return f.Plugin == p.pkg.Manifest.ID })
				}
			}
			e.plugins.mu.RUnlock()
			slices.SortStableFunc(item.findings, func(a, b finding) int {
				return slices.Index(severities, a.Severity) - slices.Index(severities, b.Severity)
			})
			if len(item.findings) > maxFindings {
				item.status = "partial"
				item.findings = slices.Clone(item.findings[:maxFindings])
			}
			if !live {
				e.passive.release(x.ID)
				x.Scan, x.Findings = item.status, item.findings
				e.rev++
				x.changedAt = e.rev
				e.writeRecordLocked(x)
				continue
			}
			e.used -= x.weight()
			x.Scan, x.Findings = item.status, item.findings
			e.used += x.weight()
			e.rev++
			x.changedAt = e.rev
			e.rows[x.ID] = x
			if x.State != "等待上游" && x.State != "模拟延迟" {
				e.writeRecordLocked(x)
			}
		}
		e.trimLocked()
		e.mu.Unlock()
	}
}

func (e *Engine) checkBatch(p *installedPlugin, batch []scanItem) {
	m := p.pkg.Manifest
	b := pluginBinding{&e.plugins, p, "passive", m.Contributes["passive"][0]}
	// The scheduling estimate uses wire bytes. A readable compressed
	// response can be much larger. Split again after permission filtering
	// and bounded decompression, before serializing the actual VM input.
	rows := make([]map[string]any, 0, len(batch))
	start, size := 0, 0
	for i, item := range batch {
		data, _, resp := m.context(item.x, false)
		data["scheme"], _, _ = strings.Cut(item.x.Origin, ":")
		cost := item.x.weight()
		if resp.Body != nil {
			cost += max(0, len(*resp.Body)-len(item.x.Response.Body))
		}
		if size+cost > scanBatchBytes && len(rows) > 0 {
			b.checkRows(batch[start:i], rows)
			start, size, rows = i, 0, rows[:0]
		}
		rows = append(rows, data)
		size += cost
	}
	b.checkRows(batch[start:], rows)
}

func (b pluginBinding) checkRows(batch []scanItem, rows []map[string]any) {
	start := time.Now()
	status := "已完成"
	defer func() { b.record(status, time.Since(start).Milliseconds()) }()
	m := b.p.pkg.Manifest
	in, _, err := b.input(map[string]any{"batch": rows}, "")
	var results []json.RawMessage
	if err == nil {
		// One worker, with its own quota, outside the live rewrite and UI
		// semaphores. A fresh VM is shared only inside this same-scope batch.
		var out pluginOutput
		out, err = b.p.pkg.invoke(context.Background(), in, false)
		if err == nil && (len(out.Value) > 48<<10 || len(out.Storage)+len(out.Session)+len(out.Patch) > 0 ||
			json.Unmarshal(out.Value, &results) != nil || len(results) != len(batch)) {
			err = errScriptVM
		}
	}
	for i := range batch {
		var ids []string
		if err != nil || json.Unmarshal(results[i], &ids) != nil || ids == nil || len(ids) > 32 {
			status = "检查未完成"
			batch[i].status = "failed"
			continue
		}
		for k, id := range ids {
			if slices.Contains(ids[:k], id) {
				continue
			}
			n := slices.IndexFunc(b.item.Issues, func(d issueSpec) bool { return d.ID == id })
			if n < 0 {
				batch[i].status = "failed"
				status = "检查未完成"
				continue
			}
			batch[i].findings = append(batch[i].findings, finding{b.item.Issues[n], m.ID, m.Name, m.Version})
		}
	}
}

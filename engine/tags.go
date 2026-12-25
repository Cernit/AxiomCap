package main

import (
	"context"
	"regexp"
	"slices"
	"sync"
	"time"

	"dev.axiomcap/engine/internal/query"
)

// Only annotation contributions are callable. In particular this path cannot
// dispatch a tool, commit storage, change the active session or enable a plugin.
type annotationLabel struct{ Text, Color string }
type cachedTags struct {
	revision int64
	row      query.RowTags
}

type tagPlan struct {
	version uint64
	plugins []*installedPlugin
}

func tagPlugins(list []*installedPlugin) []*installedPlugin {
	var out []*installedPlugin
	for _, p := range list {
		if p.saved.Enabled && len(p.pkg.Manifest.Contributes["annotations"]) > 0 {
			out = append(out, p)
		}
	}
	return out
}

func (h *pluginHost) invalidateTagsLocked() {
	h.tagVersion++
	h.tags = nil
}

func (h *pluginHost) dropTags(id string) {
	h.mu.Lock()
	delete(h.tags, id)
	h.mu.Unlock()
}

func (h *pluginHost) tagPlan() tagPlan {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return tagPlan{h.tagVersion, tagPlugins(h.list)}
}

func (h *pluginHost) currentTags() uint64 {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return h.tagVersion
}

// The scan occupies one slot, leaving offline capacity for interactive
// inspectors. Live hooks and the passive queue keep their own quotas.
type tagJobs struct {
	gate    chan struct{}
	mu      sync.Mutex
	cancels map[string]context.CancelFunc
}

func (j *tagJobs) cancel(id string) {
	j.mu.Lock()
	defer j.mu.Unlock()
	if cancel := j.cancels[id]; cancel != nil {
		cancel()
	}
}

func (j *tagJobs) run(ctx context.Context, id string, fn func(context.Context) error) error {
	if id != "" {
		var cancel context.CancelFunc
		ctx, cancel = context.WithCancel(ctx)
		defer cancel()
		j.mu.Lock()
		if j.cancels == nil {
			j.cancels = make(map[string]context.CancelFunc)
		}
		if j.cancels[id] != nil {
			j.mu.Unlock()
			return errReadBusy
		}
		j.cancels[id] = cancel
		j.mu.Unlock()
		defer func() { j.mu.Lock(); delete(j.cancels, id); j.mu.Unlock() }()
	}
	select {
	case j.gate <- struct{}{}:
		defer func() { <-j.gate }()
	case <-ctx.Done():
		return ctx.Err()
	}
	return fn(ctx)
}

func (b pluginBinding) annotation(ctx context.Context, x Exchange) (annotationLabel, error) {
	data, _, _ := b.p.pkg.Manifest.context(x, false)
	data["params"] = map[string]any{}
	in, _, err := b.input(data, x.Session)
	if err != nil {
		return annotationLabel{}, err
	}
	out, err := b.p.pkg.invoke(ctx, in, true)
	if err != nil {
		return annotationLabel{}, err
	}
	if len(out.Patch)+len(out.Storage)+len(out.Session) > 0 {
		return annotationLabel{}, errScriptVM
	}
	result, err := pluginResult("annotations", out.Value)
	label, _ := result.(annotationLabel) // null is a successful check with no label
	return label, err
}

// The caller holds a slot, never Engine.mu. Only published working rows
// have a positive changedAt. Archive versions cannot alias this cache.
func (e *Engine) rowTags(ctx context.Context, plan tagPlan, x Exchange) (query.RowTags, error) {
	h := &e.plugins
	h.mu.RLock()
	version, old := h.tagVersion, h.tags[x.ID]
	h.mu.RUnlock()
	if version != plan.version {
		return query.RowTags{}, errReadRevision
	}
	if x.changedAt > 0 && old.revision == x.changedAt {
		return old.row, ctx.Err()
	}
	row := query.RowTags{Labels: []query.Tag{}}
	start := time.Now()
	for _, p := range plan.plugins {
		if !p.saved.Scope.matches(x) {
			continue
		}
		m := p.pkg.Manifest
		for _, item := range m.Contributes["annotations"] {
			if err := ctx.Err(); err != nil {
				return query.RowTags{}, err
			}
			if h.currentTags() != version {
				return query.RowTags{}, errReadRevision
			}
			// Bound a pathological combination of slow handlers on one record.
			if time.Since(start) > time.Second {
				row.Failed = true
				break
			}
			b := pluginBinding{h, p, "annotations", item}
			began := time.Now()
			label, err := b.annotation(ctx, x)
			if ctx.Err() != nil {
				return query.RowTags{}, ctx.Err()
			}
			status := "已完成"
			if err != nil {
				row.Failed = true
				status = "运行失败"
				if err == errScriptTimeout {
					status = "运行超时"
				}
			}
			b.record(status, time.Since(began).Milliseconds())
			key := query.TagKey{PluginID: m.ID, Text: label.Text}
			if err != nil || label.Text == "" || slices.ContainsFunc(row.Labels, func(t query.Tag) bool { return t.TagKey == key }) {
				continue
			}
			if len(row.Labels) >= 32 {
				row.Failed = true
				break
			}
			row.Labels = append(row.Labels, query.Tag{TagKey: key, Source: m.Name, Color: label.Color})
		}
	}
	if ctx.Err() != nil {
		return query.RowTags{}, ctx.Err()
	}
	if x.changedAt > 0 {
		e.mu.Lock()
		defer e.mu.Unlock()
		if e.rows[x.ID].changedAt != x.changedAt {
			return row, nil
		}
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.tagVersion != version {
		return query.RowTags{}, errReadRevision
	}
	if x.changedAt > 0 {
		if h.tags == nil {
			h.tags = make(map[string]cachedTags)
		}
		h.tags[x.ID] = cachedTags{x.changedAt, row}
	}
	return row, nil
}

func tagTexts(row query.RowTags) []string {
	out := make([]string, 0, 2*len(row.Labels))
	for _, label := range row.Labels {
		out = append(out, label.Text)
	}
	for _, label := range row.Labels {
		out = append(out, label.Source)
	}
	return out
}

// Android supplies only the identities of immutable summaries. Skip rows
// replaced during a refresh rather than attaching new results to old objects.
type snapshotTagQuery struct {
	Rows    map[string]int64 `json:"rows"`
	Version uint64           `json:"version"`
	Search  *query.TextQuery `json:"search,omitempty"`
	Session string           `json:"sessionId,omitempty"`
}
type snapshotTagResult struct {
	Rows   map[string]query.RowTags `json:"rows"`
	Search *searchResult            `json:"search,omitempty"`
}

func (e *Engine) snapshotTags(ctx context.Context, q snapshotTagQuery) (snapshotTagResult, error) {
	var out snapshotTagResult
	if q.Rows == nil || len(q.Rows) > rowLimit {
		return out, errReadInvalid
	}
	plan := e.plugins.tagPlan()
	if plan.version != q.Version || len(plan.plugins) == 0 {
		return out, errReadRevision
	}
	var pattern *regexp.Regexp
	if t := q.Search; t != nil {
		if q.Session == "" || t.Scope != "all" && t.Scope != "tags" {
			return out, errReadInvalid
		}
		options := searchOptions{Term: t.Term, Scope: t.Scope, CaseSensitive: t.CaseSensitive, Regex: t.Regex}
		var err error
		pattern, err = options.compile()
		if err != nil {
			return out, err
		}
	}
	rows := make([]Exchange, 0, len(q.Rows))
	e.mu.Lock()
	for _, id := range e.order {
		x := e.rows[id]
		if x.changedAt > 0 && q.Rows[id] == x.changedAt && (q.Session == "" || x.Session == q.Session) {
			rows = append(rows, x)
		}
	}
	e.mu.Unlock()
	out.Rows = make(map[string]query.RowTags, len(rows))
	for _, x := range rows {
		if err := ctx.Err(); err != nil {
			return snapshotTagResult{}, err
		}
		tags, err := e.rowTags(ctx, plan, x)
		if err != nil {
			return snapshotTagResult{}, err
		}
		out.Rows[x.ID] = tags
	}
	if q.Search != nil {
		result := searchResult{Matches: []searchHit{}}
		for _, x := range rows {
			if err := ctx.Err(); err != nil {
				return snapshotTagResult{}, err
			}
			tags := out.Rows[x.ID]
			if tags.Failed {
				result.TagFailures++
			}
			result.add(x, q.Search.Scope, pattern, tagTexts(tags), !tags.Failed)
		}
		out.Search = &result
	}
	if e.plugins.currentTags() != q.Version {
		return snapshotTagResult{}, errReadRevision
	}
	return out, ctx.Err()
}

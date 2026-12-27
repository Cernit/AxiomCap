package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"unicode/utf8"
)

type pluginToolQuery struct {
	Ref    string         `json:"actionRef"`
	Params map[string]any `json:"params,omitempty"`
}
type pluginBytesQuery struct {
	Ref string `json:"actionRef"`
	byteInput
}
type pluginRecordQuery struct {
	ActionRef string `json:"actionRef"`
	recordLookup
}
type pluginSessionQuery struct {
	pluginToolQuery
	Instance string `json:"instanceId"`
	Session  string `json:"sessionId"`
	Source   string `json:"source"`
	Version  string `json:"version"`
}

type pluginReport struct {
	revision   string          // internal snapshot used to reject changes during serialization
	Ref        string          `json:"actionRef"`
	Kind       string          `json:"kind"`
	Sections   []pluginSection `json:"sections,omitempty"`
	Data       *string         `json:"data,omitempty"`
	Text       *string         `json:"text,omitempty"`
	Extension  string          `json:"extension,omitempty"`
	Sample     *recordLookup   `json:"sample,omitempty"`
	Session    *pluginCoverage `json:"session,omitempty"`
	Incomplete bool            `json:"incomplete"`
	Notice     string          `json:"notice,omitempty"`
}

type pluginCoverage struct {
	Instance string `json:"instanceId"`
	Session  string `json:"sessionId"`
	Source   string `json:"source"`
	Version  string `json:"version"`
	Total    int    `json:"total"`
	Count    int    `json:"count"`
}

// Use the same manifest, validators, sandbox and declarative renderer as the
// phone. Never bind the plugin's private or current-capture store. Even a
// permitted storage write stays in this one VM and cannot affect a later call.
func (c readClient) invokeAction(ctx context.Context, a selectedAction, data map[string]any, params map[string]any) (pluginReport, error) {
	var result pluginReport
	values, err := fieldValues(a.item.Fields, params)
	if err != nil {
		return result, errReadInvalid
	}
	data["params"] = values
	m := a.p.pkg.Manifest
	in := pluginInput{Kind: a.kind, Key: a.item.ID, Settings: a.p.saved.Values, Ctx: data}
	if m.allows("storage") {
		in.Storage = pluginStore(nil)
	}
	if m.allows("session.storage") {
		in.Session = pluginStore(nil)
	}
	if err := reserveOffline(ctx); err != nil {
		if err == errScriptBusy {
			return result, errReadBusy
		}
		return result, err
	}
	defer func() { <-pluginSlots }()
	if c.pluginRevision() != a.revision {
		return result, errReadRevision
	}
	if err := ctx.Err(); err != nil {
		return result, err
	}
	out, err := a.p.pkg.invoke(ctx, in, false) // offline slot already held
	if ctx.Err() != nil {
		return result, ctx.Err()
	}
	result.Ref, result.Kind, result.revision = a.ref, a.kind, a.revision
	if err != nil {
		result.Notice = "插件运行失败或超出资源上限"
		if err == errScriptTimeout {
			result.Notice = errScriptTimeout.Error()
		}
		return result, nil
	}
	if len(out.Patch)+len(out.Session) != 0 || len(out.Storage) != 0 &&
		(!m.allows("storage") || validatePluginState(out.Storage) != nil) {
		result.Notice = "插件试图写入不可用的状态或超出临时存储上限"
		return result, nil
	}
	value, err := pluginResult(a.kind, out.Value)
	if err != nil {
		result.Notice = err.Error()
		return result, nil
	}
	switch v := value.(type) {
	case pluginBytes:
		result.Data = new(base64.StdEncoding.EncodeToString(v.Data))
	case pluginText:
		result.Text, result.Extension = &v.Text, a.item.Extension
	case pluginPanel:
		result.Sections = v.Sections
	case struct{}: // an explicitly empty panel
	default:
		return pluginReport{}, errReadInvalid
	}
	return result, nil
}

func (c readClient) pluginTool(ctx context.Context, q pluginToolQuery) (pluginReport, error) {
	a, err := c.selectAction("plugin_tool", q.Ref)
	if err != nil {
		return pluginReport{}, err
	}
	return c.invokeAction(ctx, a, map[string]any{}, q.Params)
}

func (c readClient) pluginTransform(ctx context.Context, q pluginBytesQuery) (pluginReport, error) {
	a, err := c.selectAction("plugin_transform", q.Ref)
	if err != nil {
		return pluginReport{}, err
	}
	input, err := q.bytes()
	if err != nil {
		return pluginReport{}, err
	}
	data := map[string]any{"text": nil, "base64": input}
	if utf8.Valid(input) {
		data["text"] = string(input)
	}
	return c.invokeAction(ctx, a, data, nil)
}

func (c readClient) pluginInspect(ctx context.Context, q pluginRecordQuery) (pluginReport, error) {
	a, err := c.selectAction("plugin_inspect", q.ActionRef)
	if err != nil {
		return pluginReport{}, err
	}
	x, gap, err := c.sample(ctx, q.recordLookup)
	if err != nil {
		return pluginReport{}, err
	}
	if !a.p.saved.Scope.matches(x) {
		return pluginReport{}, errReadScope
	}
	x = x.retainedOriginals()
	data, _, _ := a.p.pkg.Manifest.context(x, true)
	result, err := c.invokeAction(ctx, a, data, nil)
	result.Sample, result.Incomplete = &q.recordLookup, gap || x.Partial
	return result, err
}

func (c readClient) pluginSession(ctx context.Context, q pluginSessionQuery) (pluginReport, error) {
	a, err := c.selectAction("plugin_session", q.Ref)
	if err != nil {
		return pluginReport{}, err
	}
	if q.Instance != c.e.reads.instance || !c.visible(q.Session) {
		return pluginReport{}, errReadMissing
	}
	if q.Version == "" {
		return pluginReport{}, errReadInvalid
	}
	coverage := pluginCoverage{Instance: q.Instance, Session: q.Session, Source: q.Source, Version: q.Version}
	var gap bool
	rows := []map[string]any{}
	add := func(x Exchange) {
		coverage.Total++
		if a.p.saved.Scope.matches(x) {
			rows = append(rows, pluginSummary(x))
			gap = gap || x.Partial
		}
	}
	switch q.Source {
	case workingSet:
		view := c.workingRows(q.Session, true)
		c.e.reads.releaseRows(view.rows)
		if view.version != q.Version {
			return pluginReport{}, errReadRevision
		}
		gap = view.evicted != nil && *view.evicted > 0
		for _, x := range view.exchanges {
			add(x)
		}
	case closedHistory, liveHistory:
		partial, err := c.pluginHistory(ctx, q, add)
		if err != nil {
			return pluginReport{}, err
		}
		gap = gap || partial
	default:
		return pluginReport{}, errReadScope
	}
	coverage.Count = len(rows)
	result, err := c.invokeAction(ctx, a, map[string]any{"rows": rows}, q.Params)
	result.Session, result.Incomplete = &coverage, gap
	return result, err
}

// A JS analyzer receives the whole scoped summary list in observation order.
// Do not silently feed it a page, import the archive, or splice partial runs.
func (c readClient) pluginHistory(ctx context.Context, q pluginSessionQuery, add func(Exchange)) (bool, error) {
	r, err := c.openHistoryView(ctx, q.Session, q.Source, q.Version, "")
	if err != nil {
		return false, err
	}
	defer r.close()
	if r.version != q.Version {
		return false, errReadRevision
	}
	if len(r.index.order) > rowLimit {
		return false, errReadScope
	}
	left := historyReadBytes
	for _, pos := range r.index.order {
		if err := ctx.Err(); err != nil {
			return false, err
		}
		h, err := r.frame(pos)
		if err != nil {
			return false, errReadDamaged
		}
		left -= h.payload
		if left < 0 {
			return false, errReadScope
		}
		if h.offset < 0 {
			add(r.live.rows[-1-h.offset])
			continue
		}
		raw, err := readFramePart(r.f, h, false)
		var x Exchange
		if err != nil || json.Unmarshal(raw, &x.Summary) != nil || x.Session != q.Session || x.ID != string(h.header[:24]) {
			return false, errReadDamaged
		}
		add(x)
	}
	return r.coverage().Incomplete, r.check(ctx)
}

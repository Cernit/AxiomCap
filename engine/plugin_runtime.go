package main

import (
	"bytes"
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"time"
	"unicode/utf8"
)

//go:embed plugin.js
var pluginDriver string

// Share the offline VM budget between analysis, dry runs and package
// checks. None of these should crowd live rewrite scripts out of their slots.
var pluginSlots = make(chan struct{}, 2)

func reserveOffline(ctx context.Context) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	select {
	case <-ctx.Done():
		return ctx.Err()
	case pluginSlots <- struct{}{}:
		return nil
	case <-time.After(time.Second):
		return errScriptBusy
	}
}

type pluginInput struct {
	Files       map[string]string         `json:"files"`
	Entry       string                    `json:"entry"`
	Contributes map[string][]contribution `json:"contributes"`
	Kind        string                    `json:"kind"`
	Key         string                    `json:"key"`
	Settings    map[string]any            `json:"settings"`
	Ctx         map[string]any            `json:"ctx"`
	Storage     json.RawMessage           `json:"storage,omitempty"`
	Session     json.RawMessage           `json:"session,omitempty"`
}

type pluginOutput struct {
	Value   json.RawMessage `json:"value"`
	Patch   json.RawMessage `json:"patch"`
	Storage json.RawMessage `json:"storage"`
	Session json.RawMessage `json:"session"`
}

func (p *pluginPackage) invoke(ctx context.Context, in pluginInput, offline bool) (pluginOutput, error) {
	var out pluginOutput
	if offline {
		if err := reserveOffline(ctx); err != nil {
			return out, err
		}
		defer func() { <-pluginSlots }()
	}
	in.Files, in.Entry, in.Contributes = p.sources(), p.Manifest.Entry, p.Manifest.Contributes
	data, err := json.Marshal(in)
	if err != nil {
		return out, errScriptVM
	}
	raw, err := evalJS(ctx, pluginDriver, "", data, in.Kind == "compile" || in.Kind == "register" || in.Kind == "networkProfiles")
	if err != nil {
		return out, err
	}
	if in.Kind == "annotations" && len(raw) > 2048 || strictJSON(raw, &out) != nil {
		return out, errors.New("插件输出格式无效或层级过深")
	}
	return out, nil
}

func (s pluginScope) matches(x Exchange) bool {
	path, _, _ := strings.Cut(x.Path, "?")
	return (s.App == "" || s.App == x.App) && (s.Host == "" || domain(s.Host) == domain(x.Host)) &&
		(s.Method == "" || strings.EqualFold(s.Method, x.Method)) && (s.Path == "" || s.Path == path)
}

// Build an allowlist from scratch. Neither the raw Exchange nor Summary
// (which can include query strings, comments, tickets, etc.) reaches JS.
func pluginSummary(x Exchange) map[string]any {
	path, _, _ := strings.Cut(x.Path, "?")
	return map[string]any{"app": x.App, "host": x.Host, "protocol": x.Protocol, "method": x.Method, "path": path,
		"status": x.Code, "duration": x.Duration, "size": x.Size, "at": x.At, "partial": x.Partial}
}

func (m pluginManifest) message(msg *Message, stage string, view scriptMessage, binary bool, at int64) map[string]any {
	fields := map[string]any{"partial": msg.Partial}
	if stage == "request" {
		fields["method"] = view.Method
		if m.allows("request.url.read") {
			fields["url"] = view.URL
		}
	} else {
		fields["status"] = view.Status
	}
	if m.allows(stage + ".headers.read") {
		fields["headers"] = view.Headers
	}
	if m.allows("headers.metadata") {
		fields["metadata"] = headerMetadata(msg, at)
	}
	if m.allows(stage + ".body.read") {
		fields["body"] = view.Body
		if binary && !msg.Partial && len(msg.Body) <= bodyLimit {
			fields["bodyBase64"] = append([]byte{}, msg.Body...)
		}
	}
	return fields
}

func (m pluginManifest) context(x Exchange, binary bool) (map[string]any, scriptMessage, scriptMessage) {
	data := pluginSummary(x)
	data["request"], data["response"] = nil, nil
	var req, resp scriptMessage
	if x.Request != nil {
		req = exposeParts(x.Request, m.allows("request.headers.read"), m.allows("request.body.read"))
		data["request"] = m.message(x.Request, "request", req, binary, x.At)
	}
	if x.Response != nil {
		resp = exposeParts(x.Response, m.allows("response.headers.read"), m.allows("response.body.read"))
		data["response"] = m.message(x.Response, "response", resp, binary, x.At+x.Duration+x.WaitMs)
	}
	return data, req, resp
}

func pluginStore(v json.RawMessage) json.RawMessage {
	if len(v) == 0 {
		return json.RawMessage("{}")
	}
	return v
}

func (b pluginBinding) input(data map[string]any, session string) (pluginInput, uint64, error) {
	h, p := b.host, b.p
	in := pluginInput{Kind: b.kind, Key: b.item.ID, Settings: p.saved.Values, Ctx: data}
	if p.pkg.Manifest.allows("storage") {
		in.Storage = pluginStore(p.saved.Storage)
	}
	h.mu.RLock()
	defer h.mu.RUnlock()
	if !slices.Contains(h.list, p) || (b.kind == "request" || b.kind == "response") && session != h.session {
		return in, 0, errPluginChanged
	}
	if session != "" && session == h.session && p.pkg.Manifest.allows("session.storage") {
		in.Session = pluginStore(p.mem.session)
	}
	return in, p.mem.revision, nil
}

func validatePluginState(raw json.RawMessage) error {
	var keys map[string]json.RawMessage
	if len(raw) > 16<<10 || json.Unmarshal(raw, &keys) != nil || keys == nil || len(keys) > 128 {
		return errors.New("单个存储区最多 128 项、16 KiB")
	}
	for k := range keys {
		if k == "" || len(k) > 256 {
			return errors.New("无效的插件存储键")
		}
	}
	return nil
}

var errPluginChanged = errors.New("插件或会话已变更，请重试")

// An obsolete VM cannot publish a result or restore data after disable,
// update or removal. Disk writes are permitted only on explicit UI actions.
func (b pluginBinding) commit(out pluginOutput, session string, revision uint64) error {
	h, p := b.host, b.p
	if len(out.Storage) > 0 {
		if !p.pkg.Manifest.allows("storage") || !slices.Contains([]string{"inspectors", "analyzers", "tools"}, b.kind) || len(out.Session) > 0 {
			return errors.New("该扩展不能写入私有存储")
		}
		if err := validatePluginState(out.Storage); err != nil {
			return err
		}
		h.writer.Lock()
		defer h.writer.Unlock()
		current, idx := h.find(p.pkg.Manifest.ID)
		if current != p {
			return errPluginChanged
		}
		updated := *p
		updated.saved.Storage = out.Storage
		next := slices.Clone(h.list)
		next[idx] = &updated
		return h.publish(next)
	}
	if len(out.Session) > 0 {
		if !p.pkg.Manifest.allows("session.storage") || (b.kind != "request" && b.kind != "response") {
			return errors.New("该扩展不能写入会话存储")
		}
		if err := validatePluginState(out.Session); err != nil {
			return err
		}
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if !slices.Contains(h.list, p) || (b.kind == "request" || b.kind == "response") && session != h.session {
		return errPluginChanged
	}
	if len(out.Session) > 0 {
		if session == "" || h.session != session || p.mem.revision != revision {
			return errPluginChanged
		}
		p.mem.revision++
		if len(p.pkg.Manifest.Contributes["annotations"]) > 0 {
			h.invalidateTagsLocked()
		}
		p.mem.session = out.Session
	}
	return nil
}

// A hook can only change a field it was allowed to see. Start with the
// original, overlay the visible subset, then reuse every normal edit check.
func (b pluginBinding) rewrite(ctx context.Context, x Exchange, msg *Message) (*Message, error) {
	m := b.p.pkg.Manifest
	if !m.allows(b.kind + ".write") {
		return nil, errors.New("未授权改写")
	}
	data, request, response := m.context(x, false)
	before := request
	if b.kind == "response" {
		before = response
	}
	visible := data[b.kind].(map[string]any)
	delete(visible, "partial")
	delete(visible, "metadata")
	in, rev, err := b.input(data, x.Session)
	if err != nil {
		return nil, err
	}
	out, err := b.p.pkg.invoke(ctx, in, false)
	if err != nil {
		return nil, err
	}
	var keys map[string]json.RawMessage
	if json.Unmarshal(out.Patch, &keys) != nil || len(keys) != len(visible) {
		return nil, errScriptVM
	}
	for k, raw := range keys {
		if _, ok := visible[k]; !ok || k != "body" && bytes.Equal(raw, []byte("null")) {
			return nil, errScriptVM
		}
	}
	after := before
	// Unmarshal would otherwise merge into shared map and pointer fields.
	if _, ok := visible["headers"]; ok {
		after.Headers = nil
	}
	if _, ok := visible["body"]; ok {
		after.Body = nil
	}
	if json.Unmarshal(out.Patch, &after) != nil {
		return nil, errScriptVM
	}
	edit, err := applyScriptEdit(msg, before, after, x.Request.Method)
	if err != nil {
		return nil, err
	}
	if err = b.commit(out, x.Session, rev); err != nil {
		return nil, err
	}
	return edit, nil
}

func (e *Engine) pluginRows(scope pluginScope, session string) ([]map[string]any, error) {
	if session == "" {
		return nil, errors.New("请先打开会话")
	}
	e.mu.Lock()
	snapshot := make([]Exchange, 0, len(e.order))
	for _, id := range e.order {
		x := e.rows[id]
		if x.Session == session && scope.matches(x) {
			snapshot = append(snapshot, x)
		}
	}
	e.mu.Unlock()
	rows := make([]map[string]any, 0, len(snapshot))
	for _, x := range snapshot {
		rows = append(rows, pluginSummary(x))
	}
	return rows, nil
}

func (e *Engine) runPlugin(cmd command) (result any, err error) {
	o := cmd.Plugin
	p, _ := e.plugins.find(cmd.ID)
	if p == nil || !p.saved.Enabled || p.saved.Digest != o.Digest || o.Activation == "" || p.activation != o.Activation {
		return nil, errPluginChanged
	}
	m := p.pkg.Manifest
	items := m.Contributes[o.Kind]
	idx := slices.IndexFunc(items, func(i contribution) bool { return i.ID == o.Key })
	if idx < 0 {
		return nil, errors.New("未声明此扩展")
	}
	b := pluginBinding{&e.plugins, p, o.Kind, items[idx]}
	start := time.Now()
	defer func() {
		status := "已完成"
		if err != nil {
			status = "运行失败"
		}
		if errors.Is(err, errScriptTimeout) {
			status = "运行超时"
		}
		b.record(status, time.Since(start).Milliseconds())
	}()
	data := map[string]any{}
	var session string
	switch o.Kind {
	case "inspectors", "annotations":
		x, ok := e.lookup(cmd.Token)
		if !ok || x.Session != cmd.Session {
			return nil, errors.New("记录已移出内存")
		}
		if !p.saved.Scope.matches(x) {
			return nil, errors.New("记录不在授权范围内")
		}
		data, _, _ = m.context(x.retainedOriginals(), o.Kind == "inspectors")
		session = x.Session
	case "analyzers", "exporters":
		if !m.allows("session.read") {
			return nil, errors.New("缺少会话读取权限")
		}
		rows, err := e.pluginRows(p.saved.Scope, cmd.Session)
		if err != nil {
			return nil, err
		}
		data["rows"] = rows
		session = cmd.Session
	case "tools":
	case "decoders", "encoders":
		if len(cmd.Data) > decodedLimit {
			return nil, errors.New("输入超过 256 KiB")
		}
		data["text"] = nil
		if utf8.Valid(cmd.Data) {
			data["text"] = string(cmd.Data)
		}
		data["base64"] = cmd.Data
	default:
		return nil, errors.New("此扩展不可手动调用")
	}
	values, err := fieldValues(b.item.Fields, o.Values)
	if err != nil {
		return nil, err
	}
	data["params"] = values
	in, rev, err := b.input(data, session)
	if err != nil {
		return nil, err
	}
	out, err := p.pkg.invoke(context.Background(), in, true)
	if err != nil {
		return nil, err
	}
	result, err = pluginResult(o.Kind, out.Value)
	if err != nil {
		return nil, err
	}
	if err = b.commit(out, session, rev); err != nil {
		return nil, err
	}
	return result, nil
}

type pluginSection struct {
	Title     string          `json:"title,omitempty"`
	Text      string          `json:"text,omitempty"`
	Code      string          `json:"code,omitempty"`
	JSON      json.RawMessage `json:"json,omitempty"`
	Rows      [][]string      `json:"rows,omitempty"`
	Badge     string          `json:"badge,omitempty"`
	Warning   string          `json:"warning,omitempty"`
	Collapsed bool            `json:"collapsed,omitempty"`
}

type pluginBytes struct{ Data []byte }
type pluginText struct{ Text string }
type pluginPanel struct{ Sections []pluginSection }

// Only bounded, declarative results can reach Compose or the system picker.
func pluginResult(kind string, raw json.RawMessage) (any, error) {
	invalid := errors.New("插件返回了不支持的格式或超过大小限制")
	empty := len(raw) == 0 || string(raw) == "null"
	switch kind {
	case "decoders", "encoders":
		var text string
		var data []byte
		if empty {
			return nil, invalid
		}
		if json.Unmarshal(raw, &text) == nil {
			data = []byte(text)
		} else {
			var result struct{ Base64 []byte }
			if json.Unmarshal(raw, &result) != nil || result.Base64 == nil {
				return nil, invalid
			}
			data = result.Base64
		}
		if len(data) > decodedLimit {
			return nil, invalid
		}
		return pluginBytes{data}, nil
	case "exporters":
		var text string
		if empty || json.Unmarshal(raw, &text) != nil || len(text) > decodedLimit {
			return nil, invalid
		}
		return pluginText{text}, nil
	case "annotations":
		if empty {
			return struct{}{}, nil
		}
		var tag annotationLabel
		if json.Unmarshal(raw, &tag) != nil || tag.Text == "" || !safeLabel(tag.Text, 48) ||
			!slices.Contains([]string{"", "green", "blue", "red", "orange", "gold", "gray"}, tag.Color) {
			return nil, invalid
		}
		return tag, nil
	}
	if empty {
		return struct{}{}, nil
	}
	var panel struct {
		Type     string          `json:"type"`
		Sections []pluginSection `json:"sections"`
	}
	if len(raw) > 128<<10 || json.Unmarshal(raw, &panel) != nil || panel.Sections == nil || len(panel.Sections) > 32 ||
		panel.Type != "" && panel.Type != "sections" {
		return nil, invalid
	}
	rows := 0
	for i := range panel.Sections {
		s := &panel.Sections[i]
		if len(s.Title) > 256 || len(s.Badge) > 256 || len(s.Warning) > 4096 || len(s.Text) > 16<<10 {
			return nil, invalid
		}
		rows += len(s.Rows)
		if rows > 500 {
			return nil, invalid
		}
		for _, row := range s.Rows {
			// A JSON null decodes as a nil slice. The renderer expects an
			// array of cells for every row, including rows on later pages.
			if len(row) == 0 || len(row) > 8 || slices.ContainsFunc(row, func(cell string) bool { return len(cell) > 4096 }) {
				return nil, invalid
			}
		}
		if len(s.JSON) > 0 {
			var buf bytes.Buffer
			if json.Indent(&buf, s.JSON, "", "  ") != nil || buf.Len() > decodedLimit {
				return nil, invalid
			}
			if s.Code != "" {
				return nil, invalid
			}
			// Cross JNI as text. Large numbers and original key order must
			// survive Android's JSONObject parser unchanged in the code view.
			s.JSON, _ = json.Marshal(buf.String())
		}
	}
	return pluginPanel{panel.Sections}, nil
}

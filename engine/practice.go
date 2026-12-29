package main

import "bytes"

// Parse the APK assets only on demand. A separate in-memory engine lets the
// normal analysis, detail and comparison readers work without evicting a
// capture, publishing history, or exposing practice rows to paired clients.
func (e *Engine) openPractice(raw []byte) (any, error) {
	var request struct {
		Files []struct {
			Format string
			Data   []byte
		}
	}
	if !decodeBounded(raw, &request, 1<<20) || len(request.Files) == 0 || len(request.Files) > 3 {
		return nil, errReadInvalid
	}
	p := newEngine()
	p.openExport = e.openExport
	type source struct {
		Session string
		Moments []moment
	}
	sources := make([]source, 0, len(request.Files))
	for _, input := range request.Files {
		if input.Format != "har" && input.Format != "json" {
			return nil, errReadInvalid
		}
		b := newSessionImport("")
		if err := b.parse(p, input.Format, bytes.NewReader(input.Data)); err != nil {
			return nil, err
		}
		if err := p.importRows("", b.rows, b.marks, nil); err != nil {
			return nil, err
		}
		if p.dropped != 0 {
			return nil, errReadInvalid
		}
		sources = append(sources, source{b.session, b.marks})
	}
	snapshot := p.snapshotFor(0, true).(map[string]any)
	snapshot["Practice"] = p.reads.instance
	snapshot["Sources"] = sources
	e.practice.Store(p)
	return snapshot, nil
}

// A late read or cleanup from the last visit must never affect the next
// one. Only local analysis operations can address the temporary engine.
func (e *Engine) practiceCommand(cmd command) (any, error) {
	p := e.practice.Load()
	if p == nil || p.reads.instance != cmd.Practice {
		return nil, errReadMissing
	}
	switch cmd.Op {
	case "practiceClose":
		e.practice.CompareAndSwap(p, nil)
		return nil, nil
	case "snapshot_explore":
		p.schemas.active.Store(e.schemas.active.Load())
		cmd.Path = ""
	case "plugin":
		if cmd.Action != "run" {
			return nil, errReadScope
		}
		switch cmd.Plugin.Kind {
		case "annotations", "inspectors", "analyzers", "exporters":
			p.plugins.practiceBindings(&e.plugins)
		default:
			return nil, errReadScope
		}
	case "snapshot_tags":
		p.plugins.practiceBindings(&e.plugins)
	case "snapshot", "snapshot_select", "snapshot_analyze", "search", "messages", "detail",
		"cancel_tags", "scriptSample", "testScript", "records_annotate", "sessionExportPreview", "sessionExport":
	default:
		return nil, errReadScope
	}
	cmd.Practice = ""
	return p.execute(cmd, nil)
}

// Reuse approved packages and scopes on demand, never the live hook state,
// private storage, event log, tag cache, network grants or plugin directory.
func (h *pluginHost) practiceBindings(live *pluginHost) {
	h.writer.Lock()
	defer h.writer.Unlock()
	live.mu.RLock()
	defer live.mu.RUnlock()
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.actionVersion == live.actionVersion && h.tagVersion == live.tagVersion {
		return
	}
	h.actionVersion, h.tagVersion = live.actionVersion, live.tagVersion
	h.tags, h.list = nil, nil
	for _, current := range live.list {
		if current.saved.Enabled {
			p := *current
			p.mem = &pluginMemory{}
			p.saved.Storage = nil
			h.list = append(h.list, &p)
		}
	}
}

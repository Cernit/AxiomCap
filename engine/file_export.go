package main

import (
	"context"
	"errors"
)

// Copy exchange values under the same lock as their session markers. Nested
// messages are immutable and are copied only when a writer changes them.
func (e *Engine) workingArchive(session string) archiveData {
	e.mu.Lock()
	defer e.mu.Unlock()
	a := archiveData{Version: 1, Moments: e.moments[session]}
	for _, id := range e.order {
		if x := e.rows[id]; x.Session == session {
			a.Rows = append(a.Rows, x)
		}
	}
	return a
}

// A render uses one memory snapshot or one open recording. Disk exports
// pin selected offsets, never all of the saved messages or body suffixes.
type exportSource struct {
	rows          []Exchange
	history       *recordingView
	sessionWriter *recorder // Android selection only. Remote snapshots live in history.live.
	offsets       []int64
	marks         []moment
}

// Remote requests name a source and version. For the local picker prefer
// saved bodies only if every requested row is available in that recording.
func (c readClient) openExport(ctx context.Context, q *exportRequest) (exportSource, error) {
	if q.Source == closedHistory || q.Source == liveHistory || c.local && recordID.MatchString(q.Session) {
		source := q.Source
		if c.local {
			source = closedHistory
		}
		r, err := c.openHistoryView(ctx, q.Session, source, q.Version, "")
		if err == nil {
			var s exportSource
			s, err = r.exportSelection(*q)
			if err == nil {
				q.Source, q.Version = source, r.version
				return s, nil
			}
			r.close()
			if !c.local && err != errReadRevision {
				return exportSource{}, errReadScope
			}
		}
		if c.local && q.sessionList {
			if err == errReadActive {
				return c.openSessionExport(ctx, q)
			}
			return exportSource{}, err
		}
		if !c.local || err != errReadActive && err != errReadClosing && err != errReadMissing {
			return exportSource{}, err
		}
	}
	if !c.local && q.Source != workingSet {
		return exportSource{}, errReadScope
	}
	version, err := c.exportVersion(*q)
	if err != nil {
		return exportSource{}, err
	}
	if !c.local && version != q.Version {
		return exportSource{}, errReadRevision
	}
	q.Source, q.Version = workingSet, version
	// A working set may be only a window into a larger session. Never
	// include whole-session markers, even when every visible row is selected.
	if q.All {
		return exportSource{rows: c.e.workingArchive(q.Session).Rows}, nil
	}
	rows := make([]Exchange, len(q.IDs))
	c.e.mu.Lock()
	defer c.e.mu.Unlock()
	for i, id := range q.IDs {
		x, ok := c.e.rows[id]
		if !ok || x.Session != q.Session {
			if !c.local {
				return exportSource{}, errReadScope
			}
			return exportSource{}, errReadMissing
		}
		rows[i] = x
	}
	return exportSource{rows: rows}, nil
}

func (r *recordingView) exportSelection(q exportRequest) (exportSource, error) {
	if q.Version != "" && r.version != q.Version {
		return exportSource{}, errReadRevision
	}
	if len(r.index.order) == 0 {
		return exportSource{}, errReadMissing
	}
	s := exportSource{history: r, offsets: r.index.order}
	if !q.All {
		s.offsets = make([]int64, len(q.IDs))
		for i, id := range q.IDs {
			pos, err := r.index.locate(id)
			if err != nil {
				return exportSource{}, errReadMissing
			}
			s.offsets[i] = pos
		}
	} else if r.index.partial {
		return exportSource{}, errors.New("记录文件不完整，请从列表选择可读取的记录导出")
	}
	if q.Format == "json" && (q.All || q.currentList) && !r.index.partial && len(s.offsets) == len(r.index.order) {
		if r.meta.ID == "" {
			return exportSource{}, errRecording
		}
		s.marks = r.meta.Moments
	}
	return s, nil
}

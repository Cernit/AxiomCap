package main

import (
	"context"
	"time"

	"dev.axiomcap/engine/internal/query"
)

// Immutable summary view for Android's incremental refresh.
// A capture may move on while Kotlin merges a delta. Never apply the query
// to newer data, re-fetch full rows, or retain a second set of bodies.
type querySnapshot struct {
	revision   int64
	extensions map[string]extensionRow
	rows       []query.Row // first insertion order, across the bounded working set
}

type extensionRow struct {
	revision         int64
	scan             string
	findings         []finding
	repeaterEditable bool
}
type androidSummary struct {
	RowVersion int64
	Summary
	ProtocolTags                           []string
	IsHTTP, IsFailure, EncryptedConnection bool
	RepeaterEditable                       bool `json:",omitempty"`
}

func (s querySnapshot) project(changes []Summary, order []string) []androidSummary {
	keys := make([]query.Key, len(s.rows))
	positions := make([]uint32, len(s.rows))
	for i, row := range s.rows {
		keys[i].At, positions[i] = row.At, uint32(i)
	}
	query.Filter{Order: "newest"}.Sort(positions, keys)
	for i, pos := range positions {
		order[i] = s.rows[pos].ID
	}
	out := make([]androidSummary, len(changes))
	for i, x := range changes {
		row := query.Row{Source: x.Source, Method: x.Method, Code: x.Code, DeliveredCode: x.DeliveredCode,
			GRPCStatus: x.GRPCStatus, Application: x.Application, Protocol: x.Protocol, State: x.State}
		ext := s.extensions[x.ID]
		out[i] = androidSummary{ext.revision, x, row.Protocols(), row.HTTP(), row.Outcome().IsFailure, row.Encrypted(), ext.repeaterEditable}
	}
	return out
}

type snapshotQuery struct {
	Displayed  bool          `json:"displayed,omitempty"`
	TagVersion *uint64       `json:"tagVersion,omitempty"`
	TagIDs     []string      `json:"tagIds,omitempty"`
	Revision   int64         `json:"revision"`
	SessionID  string        `json:"sessionId"`
	Filter     query.Filter  `json:"filter"`
	Results    query.Results `json:"results"`
}

// Only a local view explicitly bound to the displayed revision may read
// the base of a pending delta. Never redirect a stale query to newer rows.
func (e *Engine) snapshotView(revision int64, displayed bool) (querySnapshot, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if revision == e.androidView.revision {
		return e.androidView, nil
	}
	if displayed && revision == e.androidBase.revision {
		return e.androidBase, nil
	}
	return querySnapshot{}, errReadRevision
}

// Only consult entries that Android has already received. A background
// scan must not change a frozen selection before its labels are published.
func (e *Engine) snapshotLabels(view querySnapshot, ids []string, version uint64) (map[string]query.RowTags, error) {
	tags := make(map[string]query.RowTags, len(ids))
	e.plugins.mu.RLock()
	defer e.plugins.mu.RUnlock()
	if version != e.plugins.tagVersion {
		return nil, errReadRevision
	}
	for _, id := range ids {
		t, ok := e.plugins.tags[id]
		if !ok || t.revision != view.extensions[id].revision {
			return nil, errReadRevision
		}
		tags[id] = t.row
	}
	return tags, nil
}

type snapshotSelection struct {
	Revision int64    `json:"revision"`
	IDs      []string `json:"ids"`
	Matched  int      `json:"matched"`
}

// JNI only. Results may narrow the source to a frozen list or an explicit
// local selection across sessions. A caller cannot supply rows or invoke
// a body search on the UI thread.
func (e *Engine) selectSnapshot(raw []byte) (snapshotSelection, error) {
	var q snapshotQuery
	if !decodeBounded(raw, &q, maxLocalQuery) || q.Revision <= 0 ||
		q.SessionID == "" && q.Results.WithinIDs == nil || q.Filter.Text != nil || q.Filter.Inline ||
		len(q.Results.WithinIDs) > rowLimit || len(q.Results.TextIDs) > rowLimit ||
		len(q.Results.InlineIDs) > rowLimit || len(q.Results.Tags) > rowLimit {
		return snapshotSelection{}, errReadInvalid
	}
	view, err := e.snapshotView(q.Revision, q.Displayed)
	if err != nil {
		return snapshotSelection{}, err
	}
	if q.TagVersion != nil {
		if q.Results.Tags != nil || len(q.TagIDs) > rowLimit {
			return snapshotSelection{}, errReadInvalid
		}
		tags, err := e.snapshotLabels(view, q.TagIDs, *q.TagVersion)
		if err != nil {
			return snapshotSelection{}, err
		}
		q.Results.Tags = tags
	}
	plan, err := query.Compile(q.Filter, q.Results)
	if err != nil {
		return snapshotSelection{}, errReadInvalid
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	result, err := plan.Select(ctx, view.rows, q.SessionID, nil)
	if err != nil {
		return snapshotSelection{}, err
	}
	ids := make([]string, len(result.Positions))
	for i, pos := range result.Positions {
		ids[i] = view.rows[pos].ID
	}
	return snapshotSelection{view.revision, ids, len(ids)}, nil
}

// Persist the existing preference shape in one batch. These commands only
// validate/project conditions. The Android host still owns storage.
func queryPresets(raw []byte) (any, error) {
	var q struct {
		Items []struct {
			Name   string       `json:"name"`
			Filter query.Filter `json:"filter"`
		} `json:"items"`
	}
	if !decodeBounded(raw, &q, maxLocalQuery) || q.Items == nil || len(q.Items) > 20 {
		return nil, errReadInvalid
	}
	items := make([]query.Preset, len(q.Items))
	for i, item := range q.Items {
		if t := item.Filter.Text; t != nil {
			if _, err := (searchOptions{Term: t.Term, Scope: t.Scope, CaseSensitive: t.CaseSensitive, Regex: t.Regex}).compile(); err != nil {
				return nil, err
			}
		}
		preset, err := item.Filter.Preset(item.Name)
		if err != nil {
			return nil, err
		}
		items[i] = preset
	}
	return map[string]any{"items": items}, nil
}

func validateQueryScope(raw []byte) (any, error) {
	var q struct {
		Rules []query.Rule `json:"rules"`
	}
	if !decodeBounded(raw, &q, maxLocalQuery) || q.Rules == nil {
		return nil, errReadInvalid
	}
	_, err := query.Compile(query.Filter{Scope: &q.Rules}, query.Results{})
	return nil, err
}

// The Android list already holds the ordered result of snapshot_select,
// including frozen IDs, text hits and plugin tags. Analyze exactly that set.
type snapshotAnalysis struct {
	Displayed   bool     `json:"displayed,omitempty"`
	TagVersion  uint64   `json:"tagVersion,omitempty"`
	Revision    int64    `json:"revision"`
	SessionID   string   `json:"sessionId"`
	IDs         []string `json:"ids"`
	Kind        string   `json:"kind"`
	Term        string   `json:"term"`
	ErrorsFirst bool     `json:"errorsFirst"`
	RecordID    string   `json:"recordId"`
}

type snapshotReport struct {
	Checks    *checkReport     `json:"checks,omitempty"`
	Tags      *tagReport       `json:"tags,omitempty"`
	Revision  int64            `json:"revision"`
	Overview  *query.Overview  `json:"overview,omitempty"`
	Sites     []query.Origin   `json:"sites,omitempty"`
	Routes    []query.Route    `json:"routes,omitempty"`
	Diagnosis query.Diagnosis  `json:"diagnosis,omitempty"`
	Relations *query.Relations `json:"relations,omitempty"`
}

func (e *Engine) analyzeSnapshot(ctx context.Context, q snapshotAnalysis) (snapshotReport, error) {
	if q.Revision <= 0 || q.SessionID == "" || q.IDs == nil || len(q.IDs) > rowLimit {
		return snapshotReport{}, errReadInvalid
	}
	view, err := e.snapshotView(q.Revision, q.Displayed)
	if err != nil {
		return snapshotReport{}, err
	}
	index := make(map[string]*query.Row, len(view.rows))
	for i := range view.rows {
		row := &view.rows[i]
		if row.Session == q.SessionID {
			index[row.ID] = row
		}
	}
	if q.Kind == "checks" || q.Kind == "checkCounts" || q.Kind == "tags" {
		out := snapshotReport{Revision: q.Revision}
		if q.Kind != "tags" {
			out.Checks = &checkReport{}
		} else {
			out.Tags = &tagReport{}
		}
		var tags map[string]query.RowTags
		if out.Tags != nil {
			var err error
			tags, err = e.snapshotLabels(view, q.IDs, q.TagVersion)
			if err != nil {
				return snapshotReport{}, err
			}
		}
		for _, id := range q.IDs {
			row := index[id]
			if row == nil {
				return snapshotReport{}, errReadRevision
			}
			delete(index, id)
			info := view.extensions[id]
			if out.Checks != nil {
				out.Checks.add(example{id: id, local: true}, row.Host, row.IP, info.scan, row.Partial, info.findings, q.Kind == "checks")
			} else {
				out.Tags.add(example{id: id, local: true}, tags[id], true, true)
			}
		}
		if out.Checks != nil {
			out.Checks.finish()
		} else {
			out.Tags.finish()
		}
		return out, ctx.Err()
	}
	var samples []*query.Sample
	var links []*query.Link
	if q.Kind == "relations" {
		links = make([]*query.Link, 0, len(q.IDs))
	} else {
		samples = make([]*query.Sample, 0, len(q.IDs))
	}
	for _, id := range q.IDs {
		row := index[id]
		if row == nil {
			return snapshotReport{}, errReadRevision
		}
		delete(index, id)
		if q.Kind == "relations" {
			links = append(links, row.Link())
		} else {
			samples = append(samples, row.Sample())
		}
	}
	out := snapshotReport{Revision: q.Revision}
	switch q.Kind {
	case "overview", "timeline":
		waterfall := q.Kind == "timeline"
		summary := query.Summarize(samples, waterfall, true, rowLimit)
		out.Overview = &summary
		if waterfall {
			byID := make(map[string]*query.Sample, len(samples))
			for _, s := range samples {
				byID[s.ID] = s
			}
			ordered := make([]*query.Sample, len(summary.Timeline))
			for i, id := range summary.Timeline {
				ordered[i] = byID[id]
			}
			sites, err := query.Sites(ctx, ordered, "", false, rowLimit)
			if err != nil {
				return snapshotReport{}, err
			}
			out.Routes = query.ByLatency(sites)
		}
	case "sites":
		sites, err := query.Sites(ctx, samples, q.Term, q.ErrorsFirst, rowLimit)
		if err != nil {
			return snapshotReport{}, err
		}
		out.Sites = sites
	case "diagnosis":
		out.Diagnosis = query.Diagnose(samples, rowLimit)
	case "relations":
		relations, ok := query.Related(links, q.RecordID, rowLimit, false)
		if !ok {
			return snapshotReport{}, errReadMissing
		}
		out.Relations = &relations
	default:
		return snapshotReport{}, errReadInvalid
	}
	return out, ctx.Err()
}

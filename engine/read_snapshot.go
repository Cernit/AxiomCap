package main

import (
	"context"
	"time"

	"dev.axiomcap/engine/internal/query"
)

// One immutable summary view for Android's most recent incremental refresh.
// A capture may move on while Kotlin merges a delta. Never apply the query
// to newer data, re-fetch full rows, or retain a second set of bodies.
type querySnapshot struct {
	revision int64
	rows     []query.Row // first insertion order, across the bounded working set
}

type androidSummary struct {
	Summary
	ProtocolTags                           []string
	IsHTTP, IsFailure, EncryptedConnection bool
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
		out[i] = androidSummary{x, row.Protocols(), row.HTTP(), row.Outcome().IsFailure, row.Encrypted()}
	}
	return out
}

type snapshotQuery struct {
	Revision  int64         `json:"revision"`
	SessionID string        `json:"sessionId"`
	Filter    query.Filter  `json:"filter"`
	Results   query.Results `json:"results"`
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
	e.mu.Lock()
	view := e.androidView
	e.mu.Unlock()
	if q.Revision != view.revision {
		return snapshotSelection{}, errReadRevision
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

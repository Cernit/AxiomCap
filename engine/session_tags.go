package main

import (
	"context"
	"time"

	"dev.axiomcap/engine/internal/query"
)

// Only fetch labels for rows on screen, or a short batch requested by
// the label picker. No plugin work stands between scrolling and rendering.
type sessionLabel struct {
	Revision int64
	query.RowTags
}

func (e *Engine) sessionTags(cmd command) (any, error) {
	var q struct {
		IDs     []string
		Version uint64
	}
	if !decodeBounded(cmd.Read, &q, maxLocalQuery) || len(q.IDs) == 0 || len(q.IDs) > 32 {
		return nil, errReadInvalid
	}
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	plan := e.plugins.tagPlan()
	if q.Version != plan.version {
		return nil, errReadRevision
	}
	rows, err := e.tagInputs(ctx, cmd, q.IDs)
	if err != nil {
		return nil, err
	}
	out := make(map[string]sessionLabel, len(rows))
	err = e.tagJobs.run(ctx, cmd.Token, func(ctx context.Context) error {
		deadline := time.Now().Add(90 * time.Millisecond)
		for _, x := range rows {
			tags, err := e.rowTags(ctx, plan, x)
			if err != nil {
				return err
			}
			out[x.ID] = sessionLabel{x.changedAt, tags}
			if time.Now().After(deadline) {
				break
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	if e.plugins.currentTags() != plan.version {
		return nil, errReadRevision
	}
	return map[string]any{"Rows": out, "Processed": len(out)}, nil
}

func (e *Engine) tagInputs(ctx context.Context, cmd command, ids []string) ([]Exchange, error) {
	e.browser.mu.Lock()
	defer e.browser.mu.Unlock()
	s, err := e.openList(ctx, cmd.Path, cmd.Session)
	if err != nil {
		return nil, err
	}
	defer s.close()
	rows := make([]Exchange, 0, len(ids))
	cost := 0
	for _, id := range ids {
		x, err := s.lookup(id)
		if err != nil {
			return nil, err
		}
		rows = append(rows, x)
		cost += x.weight()
		if cost >= historyReadBytes {
			break
		}
	}
	return rows, s.check(ctx)
}

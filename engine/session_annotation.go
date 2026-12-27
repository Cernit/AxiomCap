package main

import (
	"context"
	"errors"
	"strconv"
	"time"
)

// Bulk selection keeps IDs, never whole records. Resolve the versions at
// the time the user opens the color picker without decoding every body.
type listTarget struct {
	ID, Session string
	RowVersion  int64
}

func (s *listSource) targets(raw []byte) (any, error) {
	var q struct{ IDs []string }
	if !decodeBounded(raw, &q, maxLocalQuery) || len(q.IDs) == 0 || len(q.IDs) > rowLimit {
		return nil, errReadInvalid
	}
	out := make([]listTarget, 0, len(q.IDs))
	for _, id := range q.IDs {
		pos, ok := s.byID[id]
		if !ok || !s.available(pos) {
			return nil, errReadMissing
		}
		revision := -1 - s.slots[pos].offset
		if x := s.memory[id]; x != nil {
			revision = x.changedAt
		}
		out = append(out, listTarget{id, s.session, revision})
	}
	return map[string]any{"Rows": out}, nil
}

// Preserve user edits for a late completion after eviction. Hold Engine.mu.
func (r *recorder) rememberNote(x Exchange) {
	if r.edited == nil {
		r.edited = make(map[string]annotationView)
	}
	r.edited[x.ID] = annotationView{x.Highlight, x.Comment}
}

// Resolve archived rows outside the capture lock. Only the Android reader
// accepts this source. A historical edit must not evict recent traffic.
func (c readClient) annotateSession(q annotationRequest) (mutationResult, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	digest := readDigest(c.root, q)
	if err := c.validateAnnotation(&q); err != nil {
		return mutationResult{}, err
	}
	e := c.e
	e.browser.mu.Lock()
	defer e.browser.mu.Unlock()
	const action = "records_annotate"
	e.mu.Lock()
	prior, err := e.previousLocalLocked(q.ID, action, digest)
	e.mu.Unlock()
	if err != nil {
		return mutationResult{}, err
	}
	if prior != nil {
		<-prior.done
		return prior.result, prior.err
	}

	s, err := e.openList(ctx, c.root, q.Session)
	if err != nil {
		return mutationResult{}, err
	}
	defer s.close()
	changed := make([]Exchange, 0, len(q.Targets))
	targets := make(map[string]bool, len(q.Targets))
	var cost int64
	for _, t := range q.Targets {
		x, err := s.lookup(t.ID)
		if err != nil {
			return mutationResult{}, err
		}
		targets[x.ID] = true
		if t.Revision != strconv.FormatInt(x.changedAt, 10) {
			// A live row can leave RAM while the note editor is open.
			// Only accept its exact committed revision from this writer.
			slot := s.slots[s.byID[x.ID]]
			if s.live == nil || x.changedAt >= 0 || slot.Revision <= 0 || t.Revision != strconv.FormatInt(slot.Revision, 10) {
				return mutationResult{}, errReadRevision
			}
		}
		if (q.Comment == nil || *q.Comment == x.Comment) && (q.Highlight == nil || *q.Highlight == x.Highlight) {
			continue
		}
		if q.Comment != nil {
			x.Comment = *q.Comment
		}
		if q.Highlight != nil {
			x.Highlight = *q.Highlight
		}
		cost += int64(1024 + x.weight())
		if cost > recordQueueBytes {
			return mutationResult{}, errors.New("annotation_batch_bytes")
		}
		changed = append(changed, x)
	}
	receipt, err := s.commitNotes(ctx, e, q, digest, targets, changed, cost)
	if err != nil {
		return mutationResult{}, err
	}
	if len(changed) > 0 && s.closed != nil && e.waitChanges(q.Session) != nil {
		err = errUnknown
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	e.finishLocalLocked(receipt, err)
	return receipt.result, receipt.err
}

// Recheck every target before publishing any change. Appending unrelated
// requests to a live recording does not invalidate the selection.
func (s *listSource) commitNotes(ctx context.Context, e *Engine, q annotationRequest, digest string, targets map[string]bool, rows []Exchange, cost int64) (*localReceipt, error) {
	if s.closed != nil {
		e.history.publish.Lock()
		defer e.history.publish.Unlock()
	}
	if err := s.check(ctx); err != nil {
		return nil, err
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	const action = "records_annotate"
	if prior, err := e.previousLocalLocked(q.ID, action, digest); err != nil || prior != nil {
		if err != nil {
			return nil, err
		}
		return nil, errReadRevision
	}
	r := s.live
	if e.recordings[q.Session] != r || e.history.pending[q.Session] != nil ||
		r == nil && e.history.revision != s.historyRev {
		return nil, errReadRevision
	}
	for id := range targets {
		if x, ok := e.rows[id]; ok && x.Session == q.Session {
			old := s.memory[id]
			if old == nil || old.changedAt != x.changedAt {
				return nil, errReadRevision
			}
		}
	}
	if r != nil {
		r.mu.Lock()
		defer r.mu.Unlock()
		r.feed.mu.Lock()
		defer r.feed.mu.Unlock()
		if r.closed || r.stopped.Load() {
			return nil, errReadClosing
		}
		if r.status.Load().Issue != "" {
			return nil, errRecording
		}
		for _, frame := range r.feed.log[s.logged:] {
			if targets[frame.id] && (s.memory[frame.id] == nil || s.memory[frame.id].changedAt != frame.Revision) {
				return nil, errReadRevision
			}
		}
		for id := range targets {
			if x := r.feed.pending[id]; x != nil && (s.memory[id] == nil || s.memory[id].changedAt < x.changedAt) {
				return nil, errReadRevision
			}
		}
		if r.pending.Load()+cost > recordQueueBytes || len(r.queue)+len(rows) > cap(r.queue) {
			return nil, errReadBusy
		}
	} else {
		e.bindHistoryLocked(s.recordStore)
	}
	if len(rows) > 0 {
		e.rev++
	}
	for _, x := range rows {
		x.changedAt = e.rev
		if cur, ok := e.rows[x.ID]; ok && cur.Session == x.Session {
			e.rows[x.ID] = x
		}
		if r == nil {
			e.queueChangeLocked(x)
			continue
		}
		r.rememberNote(x)
		if detached, ok := e.passive.detached[x.ID]; ok && detached.Session == x.Session {
			detached.Comment, detached.Highlight, detached.changedAt = x.Comment, x.Highlight, x.changedAt
			e.passive.detached[x.ID] = detached
		}
		if x.Ticket != "" {
			continue
		}
		if x.Scan == "pending" {
			x.Scan = "skipped"
		}
		r.enqueue(recordEvent{row: &x, cost: int64(1024 + x.weight())})
	}
	n := len(rows)
	result := mutationResult{ID: q.ID, Action: action, Session: q.Session, State: "executing", Count: len(targets), Changed: &n}
	if len(q.Targets) == 1 {
		result.Record = q.Targets[0].ID
	}
	receipt := e.rememberLocalLocked(digest, result)
	receipt.done = make(chan struct{})
	return receipt, nil
}

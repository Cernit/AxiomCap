package main

import (
	"context"
	"slices"
	"time"
)

// A remote proposal contains only a source reference and an existing variant.
// Edited bodies, alternate destinations and raw breakpoint tickets are private
// to the local editor. One approval cannot be reused for another request.
type trafficTarget struct {
	ID       string    `json:"operationId"`
	Ref      recordRef `json:"ref"`
	Source   string    `json:"source"`
	Revision string    `json:"revision"`
}
type resolveRequest struct {
	trafficTarget
	Stage    string `json:"stage"`
	Decision string `json:"decision"`
}
type replayRequest struct {
	trafficTarget
	Variant string `json:"variant"`
}
type pendingView struct {
	Stage    string `json:"stage"`
	Deadline int64  `json:"deadlineMs"`
}
type trafficReview struct {
	Victims []string `json:"evictedSessions,omitempty"`
	Method  string   `json:"method"`
	URL     string   `json:"url"`
	Stage   string   `json:"stage,omitempty"`
	Bytes   int      `json:"bodyBytes"`
}

func (p *remotePeer) trafficRowLocked(q trafficTarget) (Exchange, error) {
	c := p.reader
	if p.revoked() {
		return Exchange{}, errUnauthorized
	}
	if q.Source != workingSet {
		return Exchange{}, errReadScope
	}
	if q.Ref.InstanceID != c.e.reads.instance || !c.visible(q.Ref.SessionID) || !recordID.MatchString(q.Ref.RecordID) {
		return Exchange{}, errReadMissing
	}
	x, ok := c.e.rows[q.Ref.RecordID]
	if !ok || x.Session != q.Ref.SessionID {
		return Exchange{}, errReadMissing
	}
	if q.Revision == "" || q.Revision != c.rowRevision(x.Session, x.ID, x.changedAt) {
		return Exchange{}, errReadRevision
	}
	return x, nil
}

func (x Exchange) pendingView() *pendingView {
	if x.Ticket == "" || x.Deadline <= time.Now().UnixMilli() || x.ReadOnly {
		return nil
	}
	switch x.State {
	case "等待请求":
		return &pendingView{"request", x.Deadline}
	case "等待响应":
		return &pendingView{"response", x.Deadline}
	}
	return nil
}

func (e *Engine) checkWaitingLocked(x Exchange) error {
	if e.control.active != nil {
		return errReadBusy
	}
	if e.cfg.Mode != "debug" || e.session != x.Session || e.current == nil || e.current.Err() != nil {
		return errStaleSession
	}
	if e.cfg.Backend != "vpn" && e.cfg.Backend != "tproxy" || x.ReadOnly {
		return errReadScope
	}
	w, ok := e.pending[x.Ticket]
	if !ok || w.id != x.ID || w.ctx.Err() != nil || !time.Now().Before(w.deadline) || x.pendingView() == nil {
		return errConfirmation
	}
	return nil
}

func (p *remotePeer) requestResolve(ctx context.Context, q resolveRequest) (mutationResult, error) {
	r := mutationResult{ID: q.ID, Action: "pending_resolve", Session: q.Ref.SessionID, Record: q.Ref.RecordID}
	d := decision{}
	switch q.Decision {
	case "pass":
		d.Action = pass
	case "abort":
		d.Action = abort
	default:
		return mutationResult{}, errReadInvalid
	}
	e := p.reader.e
	check := func() (Exchange, error) {
		x, err := p.trafficRowLocked(q.trafficTarget)
		if err != nil {
			return x, err
		}
		if err = e.checkWaitingLocked(x); err != nil {
			return x, err
		}
		if view := x.pendingView(); view == nil || view.Stage != q.Stage || x.Request == nil {
			return x, errReadRevision
		}
		return x, nil
	}
	return p.propose(ctx, r, q, func() (mutationPlan, error) {
		e.mu.Lock()
		defer e.mu.Unlock()
		x, err := check()
		if err != nil {
			return mutationPlan{}, err
		}
		request := x.Request
		if q.Stage == "response" && x.Sent != nil {
			request = x.Sent
		}
		return mutationPlan{
			count: 1, deadline: x.Deadline,
			preview: mutationPreview{Source: q.Source, Decision: q.Decision},
			detail:  trafficReview{Method: request.Method, URL: request.URL, Stage: q.Stage, Bytes: len(request.Body)},
			commit: func() (mutationOutcome, error) {
				e.mu.Lock()
				defer e.mu.Unlock()
				current, err := check()
				if err != nil {
					return mutationOutcome{}, err
				}
				if e.resolveLocked(current.Ticket, d) != nil {
					return mutationOutcome{}, errConfirmation
				}
				return mutationOutcome{}, nil
			},
		}, nil
	})
}

// Do not advertise an expired ticket, an observer-only breakpoint or a
// decision that was consumed between the list and the detail lookup.
func (e *Engine) waitingOffer(x Exchange) (*pendingView, string) {
	if x.Ticket == "" {
		return nil, "not_waiting"
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	current, ok := e.rows[x.ID]
	if !ok || current.Session != x.Session || current.changedAt != x.changedAt {
		return nil, "revision_conflict"
	}
	if err := e.checkWaitingLocked(current); err != nil {
		return nil, err.Error()
	}
	if current.Request == nil {
		return nil, "unsupported_scope"
	}
	if view := current.pendingView(); view != nil {
		return view, ""
	}
	return nil, errConfirmation.Error()
}

func (x Exchange) replayUnavailable() string {
	switch {
	case x.Source == jsonSource || x.Source == harSource:
		return "imported_session"
	case x.Ticket != "" || x.State == "发送中" || x.State == "等待上游":
		return "in_progress"
	case x.Request == nil:
		return "no_request"
	case x.Request.Partial || x.Request.Size > int64(len(x.Request.Body)) || len(x.Request.Body) > bodyLimit:
		return "incomplete_request"
	case x.Code == 101 || x.Application == "WebSocket" || x.Request.Headers.Get("Upgrade") != "":
		return "protocol_upgrade"
	case !x.CanReplay:
		return "unsupported_scope"
	}
	return ""
}

func (x Exchange) replayable() bool { return x.replayUnavailable() == "" }

func (x Exchange) replayVariant(variant string) (*Message, error) {
	if !x.replayable() {
		return nil, errReadScope
	}
	var m *Message
	switch variant {
	case "request":
		m = x.Request
	case "sent":
		m = x.Sent
	default:
		return nil, errReadInvalid
	}
	if m == nil || m.Partial || m.Size > int64(len(m.Body)) || m.Headers.Get("Upgrade") != "" {
		return nil, errReadScope
	}
	copy := *m
	if validate(&copy, true) != nil {
		return nil, errReadScope
	}
	return &copy, nil
}

func (c readClient) canReplay() bool {
	return slices.Contains(c.mutations, "records_replay") && c.canRead("url") && c.canRead("headers") && c.canRead("bodies")
}

func (p *remotePeer) requestReplay(ctx context.Context, q replayRequest) (mutationResult, error) {
	if !p.reader.canReplay() {
		return mutationResult{}, errReadForbidden
	}
	r := mutationResult{ID: q.ID, Action: "records_replay", Session: q.Ref.SessionID, Record: q.Ref.RecordID}
	e := p.reader.e
	return p.propose(ctx, r, q, func() (mutationPlan, error) {
		e.mu.Lock()
		defer e.mu.Unlock()
		x, err := p.trafficRowLocked(q.trafficTarget)
		if err != nil {
			return mutationPlan{}, err
		}
		m, err := x.replayVariant(q.Variant)
		if err != nil {
			return mutationPlan{}, err
		}
		impact, err := e.evictionsLocked(1, e.replayChild(x, m).weight(), p)
		if err != nil {
			return mutationPlan{}, err
		}
		return mutationPlan{
			count: 1, preview: mutationPreview{Source: q.Source, Variant: q.Variant, Evictions: impact.count},
			detail: trafficReview{Method: m.Method, URL: m.URL, Bytes: len(m.Body), Victims: impact.sessions},
			commit: func() (mutationOutcome, error) {
				e.mu.Lock()
				defer e.mu.Unlock()
				current, err := p.trafficRowLocked(q.trafficTarget)
				if err != nil {
					return mutationOutcome{}, err
				}
				request, err := current.replayVariant(q.Variant)
				if err != nil {
					return mutationOutcome{}, err
				}
				if request.Method != m.Method || request.URL != m.URL {
					return mutationOutcome{}, errReadRevision
				}
				return e.commitReplayLocked(current, request, p, impact.digest)
			},
		}, nil
	})
}

// Recompute the eviction plan and reserve the child in one critical section.
// Local and paired callers both approve only the victims in their preview.
func (e *Engine) commitReplayLocked(x Exchange, m *Message, p *remotePeer, expected string) (mutationOutcome, error) {
	child := e.replayChild(x, m)
	now, err := e.evictionsLocked(1, child.weight(), p)
	if err != nil {
		return mutationOutcome{}, err
	}
	if now.digest != expected {
		return mutationOutcome{}, errReadRevision
	}
	if p != nil && p.revoked() {
		return mutationOutcome{}, errUnauthorized
	}
	id, done := e.startReplayLocked(x, child)
	return mutationOutcome{Record: id, replay: done}, nil
}

package main

import (
	"errors"
	"slices"
	"time"

	"dev.axiomcap/remote"
)

var mutationActions = []string{"records_annotate", "session_import", "session_export", "session_delete", "pending_resolve", "records_replay", "schema_list", "schema_import", "schema_select", "schema_remove", "plugin_configure"}

const maxMutationInput = remote.MutationInput

type mutationResult struct {
	SourceRecord string           `json:"sourceRecordId,omitempty"`
	FileExpires  int64            `json:"fileExpiresMs,omitempty"`
	Preview      *mutationPreview `json:"preview,omitempty"`
	Expires      int64            `json:"expiresMs,omitempty"`
	File         string           `json:"fileId,omitempty"`
	Revision     string           `json:"revision,omitempty"`
	ID           string           `json:"operationId"`
	Action       string           `json:"action"`
	State        string           `json:"state"`
	Error        string           `json:"error,omitempty"`
	Session      string           `json:"sessionId,omitempty"`
	Record       string           `json:"recordId,omitempty"`
	Count        int              `json:"count,omitempty"`
	Changed      *int             `json:"changed,omitempty"`
}

// Keep only the digest and the public result after completion. In particular,
// a comment, file, edit or bearer credential never becomes part of the log.
type mutationJob struct {
	finished         time.Time
	preparationError error
	ticket           string
	plan             *mutationPlan
	digest           string
	result           mutationResult
}

type mutationAudit struct {
	SourceRecord string `json:"sourceRecordId,omitempty"`
	Time         int64  `json:"atMs"`
	Client       string `json:"client"`
	Peer         string `json:"peerId"`
	ID           string `json:"operationId"`
	Action       string `json:"action"`
	Session      string `json:"sessionId,omitempty"`
	Record       string `json:"recordId,omitempty"`
	Count        int    `json:"count,omitempty"`
	State        string `json:"state"`
	Error        string `json:"error,omitempty"`
}

// Retain receipts for at least 30 minutes without permanently filling up
// a long-running listener. Never evict pending or executing work.
func (p *remotePeer) pruneLocked() {
	now := time.Now()
	for id, j := range p.jobs {
		if !j.finished.IsZero() && now.Sub(j.finished) >= receiptLifetime {
			delete(p.jobs, id)
		}
	}
	for id, j := range p.mutations {
		if !j.finished.IsZero() && now.Sub(j.finished) >= receiptLifetime {
			delete(p.mutations, id)
		}
	}
}

func (p *remotePeer) previousLocked(id, action, digest string) (*mutationJob, error) {
	if p.revoked() {
		return nil, errUnauthorized
	}
	if !operationID.MatchString(id) {
		return nil, errReadInvalid
	}
	p.pruneLocked()
	prev := p.mutations[id]
	if p.jobs[id] != nil || prev != nil && (prev.result.Action != action || prev.digest != digest) {
		return nil, errReadRevision
	}
	if prev == nil && len(p.mutations) >= 256 {
		return nil, errReadBusy
	}
	return prev, nil
}

func (p *remotePeer) finishMutationLocked(job *mutationJob, state string, err error) mutationResult {
	if p.proposal == job {
		p.proposal = nil
		job.plan = nil
	}
	job.finished = time.Now()
	r := &job.result
	r.State = state
	if err != nil {
		r.Error = err.Error()
	}
	p.reader.e.auditLocked(p.info.Client, p.info.ID, *r)
	return *r
}

func (e *Engine) auditLocked(client, peer string, r mutationResult) {
	if len(e.mutationLog) == 64 {
		e.mutationLog = slices.Delete(e.mutationLog, 0, 1)
	}
	e.mutationLog = append(e.mutationLog, mutationAudit{
		Time: time.Now().UnixMilli(), Client: client, Peer: peer,
		ID: r.ID, Action: r.Action, Session: r.Session, Record: r.Record, SourceRecord: r.SourceRecord,
		Count: r.Count, State: r.State, Error: r.Error,
	})
}

var errUnknown = errors.New("outcome_unknown")

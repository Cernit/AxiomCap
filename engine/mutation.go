package main

import (
	"errors"
	"slices"
	"time"
)

// Grants are immutable and private to one pairing. Changing either the list
// of sessions or the allowed actions requires a new grant.
var mutationActions = []string{"records_annotate", "session_import", "session_export", "session_delete", "pending_resolve", "records_replay", "schema_list", "schema_import", "schema_select", "schema_remove"}

func validMutationGrant(cmd command) bool {
	if !validGrant(cmd.Mutations, mutationActions) {
		return false
	}
	for _, action := range cmd.Mutations {
		if action == "session_export" || action == "records_replay" {
			if !slices.Contains(cmd.DetailFields, "url") || !slices.Contains(cmd.DetailFields, "headers") ||
				action == "records_replay" && !slices.Contains(cmd.DetailFields, "bodies") {
				return false
			}
		}
		switch action {
		case "session_import", "schema_list":
		case "schema_import", "schema_select", "schema_remove":
			if !slices.Contains(cmd.Mutations, "schema_list") {
				return false
			}
		default:
			if len(cmd.IDs) == 0 {
				return false
			}
		}
	}
	return true
}

func (p *remotePeer) canUpload() bool {
	return p.permits("session_import") || p.permits("schema_import")
}

const maxMutationInput = 64 << 10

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
	preparationError error
	confirmation     string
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

func (p *remotePeer) permits(action string) bool {
	return slices.Contains(p.info.Mutations, action)
}

// Engine.mu linearizes revocation, capture and record operation IDs. Never
// forget an ID while its grant is alive. Capture keeps its own stop reserve.
func (p *remotePeer) previousLocked(id, action, digest string) (*mutationJob, error) {
	if p.revoked() {
		return nil, errUnauthorized
	}
	if !operationID.MatchString(id) {
		return nil, errReadInvalid
	}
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
	r := &job.result
	r.State = state
	if err != nil {
		r.Error = err.Error()
	}
	e := p.reader.e
	if len(e.mutationLog) == 64 {
		e.mutationLog = slices.Delete(e.mutationLog, 0, 1)
	}
	e.mutationLog = append(e.mutationLog, mutationAudit{
		Time: time.Now().UnixMilli(), Client: p.info.Client, Peer: p.info.ID,
		ID: r.ID, Action: r.Action, Session: r.Session, Record: r.Record, SourceRecord: r.SourceRecord,
		Count: r.Count, State: state, Error: r.Error,
	})
	return *r
}

var errUnknown = errors.New("outcome_unknown")

// A local JNI retry has no pairing. Keep a bounded window of receipts for
// the two commands that can be submitted from the Android editor. Never
// retain the edits themselves. All map access is serialized by Engine.mu.
type localReceipt struct {
	digest  string
	result  mutationResult
	expires time.Time
	done    chan struct{} // annotations may still be flushing a closed recording
	err     error
}

func (e *Engine) previousLocalLocked(id, action, digest string) (*localReceipt, error) {
	if !operationID.MatchString(id) {
		return nil, errReadInvalid
	}
	now := time.Now()
	for token, receipt := range e.localWrites {
		if receipt.result.State != "executing" && now.After(receipt.expires) {
			delete(e.localWrites, token)
		}
	}
	if receipt := e.localWrites[id]; receipt != nil {
		if receipt.result.Action != action || receipt.digest != digest {
			return nil, errReadRevision
		}
		return receipt, nil
	}
	if len(e.localWrites) >= 512 {
		return nil, errReadBusy
	}
	return nil, nil
}

func (e *Engine) rememberLocalLocked(digest string, r mutationResult) *localReceipt {
	if e.localWrites == nil {
		e.localWrites = make(map[string]*localReceipt)
	}
	receipt := &localReceipt{digest: digest, result: r, expires: time.Now().Add(remoteLifetime)}
	e.localWrites[r.ID] = receipt
	return receipt
}

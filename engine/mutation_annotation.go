package main

import (
	"strconv"
	"strings"
	"unicode/utf8"
)

type recordTarget struct {
	ID       string `json:"recordId"`
	Revision string `json:"revision"`
}

type annotationRequest struct {
	ID        string         `json:"operationId"`
	Instance  string         `json:"instanceId"`
	Session   string         `json:"sessionId"`
	Source    string         `json:"source"`
	Targets   []recordTarget `json:"targets"`
	Highlight *string        `json:"highlight,omitempty"`
	Comment   *string        `json:"comment,omitempty"`
}

type annotationView struct {
	Highlight string `json:"highlight"`
	Comment   string `json:"comment"`
}

// The public revision is opaque and bound to one grant and row. Unrelated
// arrivals in a busy capture must not invalidate an edit. Android already has
// the numeric row revision in its incremental snapshot.
func (c readClient) rowRevision(session, id string, rev int64) string {
	if c.local {
		return strconv.FormatInt(rev, 10)
	}
	return readDigest(c.grant, c.e.reads.instance, session, id, rev)
}

func (c readClient) validateAnnotation(q *annotationRequest) error {
	if !c.local && q.Instance != c.e.reads.instance || !c.visible(q.Session) {
		return errReadMissing
	}
	if q.Source != workingSet {
		return errReadScope
	}
	if len(q.Targets) == 0 || len(q.Targets) > rowLimit || q.Highlight == nil && q.Comment == nil ||
		q.Highlight != nil && !validHighlight(*q.Highlight) {
		return errReadInvalid
	}
	if q.Comment != nil {
		if len(q.Targets) != 1 || !utf8.ValidString(*q.Comment) || utf8.RuneCountInString(*q.Comment) > 500 {
			return errReadInvalid
		}
		comment := strings.TrimSpace(*q.Comment)
		q.Comment = &comment
	}
	seen := make(map[string]bool, len(q.Targets))
	for _, target := range q.Targets {
		// Old private archives may use non-hex row keys. They are only
		// looked up in memory, never used as paths or remote references.
		if target.ID == "" || !c.local && !recordID.MatchString(target.ID) || target.Revision == "" || seen[target.ID] {
			return errReadInvalid
		}
		seen[target.ID] = true
	}
	return nil
}

func (c readClient) annotateRecords(p *remotePeer, q annotationRequest) (mutationResult, error) {
	if p != nil && !p.permits("records_annotate") {
		return mutationResult{}, errReadForbidden
	}
	digest := readDigest(q)
	if err := c.validateAnnotation(&q); err != nil {
		return mutationResult{}, err
	}
	result := mutationResult{ID: q.ID, Action: "records_annotate", Session: q.Session, Count: len(q.Targets), State: "executing"}
	if len(q.Targets) == 1 {
		result.Record = q.Targets[0].ID
	}
	e := c.e
	e.mu.Lock()
	if p != nil {
		prev, err := p.previousLocked(q.ID, result.Action, digest)
		if err != nil {
			e.mu.Unlock()
			return mutationResult{}, err
		}
		if prev != nil {
			r := prev.result
			e.mu.Unlock()
			return r, nil
		}
	} else {
		prior, err := e.previousLocalLocked(q.ID, result.Action, digest)
		if err != nil || prior != nil {
			e.mu.Unlock()
			if prior != nil {
				<-prior.done
				return prior.result, prior.err
			}
			return mutationResult{}, err
		}
	}
	changed, err := e.annotateLocked(c, q.Session, q.Targets, q.Highlight, q.Comment)
	if err != nil {
		e.mu.Unlock()
		return mutationResult{}, err
	}
	result.Changed = &changed
	var job *mutationJob
	var receipt *localReceipt
	if p != nil {
		job = &mutationJob{digest: digest, result: result}
		p.mutations[q.ID] = job
	} else {
		receipt = e.rememberLocalLocked(digest, result)
		receipt.done = make(chan struct{})
	}
	e.mu.Unlock()

	// The working set has committed. Never retry a disk failure or claim
	// rollback. A concurrent operations_get can observe "executing" here.
	if changed != 0 {
		err = e.waitChanges(q.Session)
	}
	if p == nil {
		e.mu.Lock()
		defer e.mu.Unlock()
		receipt.result.State = "succeeded"
		if err != nil {
			receipt.result.State = "outcome_unknown"
			receipt.err = errUnknown
		}
		close(receipt.done)
		return receipt.result, receipt.err
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	if err != nil {
		return p.finishMutationLocked(job, "outcome_unknown", errUnknown), nil
	}
	return p.finishMutationLocked(job, "succeeded", nil), nil
}

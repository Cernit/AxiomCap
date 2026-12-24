package main

import (
	"context"
	"errors"
	"time"
)

const mutationLifetime = 2 * time.Minute

var (
	errStorage         = errors.New("storage_failed")
	errRejected        = errors.New("rejected")
	errMutationTimeout = errors.New("timeout")
)

// Only information suitable for the requesting grant goes in a result.
// The Android-only review also contains the exact selection, the destination
// and any local consequences that should not be disclosed to the applicant.
type mutationPreview struct {
	Format    string `json:"format,omitempty"`
	Source    string `json:"source,omitempty"`
	Bytes     int    `json:"bytes,omitempty"`
	Partial   int    `json:"partial,omitempty"`
	Skipped   int    `json:"skipped,omitempty"`
	Evictions int    `json:"evictions,omitempty"`
	Working   int    `json:"workingSetCount,omitempty"`
	History   int    `json:"historyCount,omitempty"`
	Decision  string `json:"decision,omitempty"`
	Variant   string `json:"variant,omitempty"`
}

type mutationReview struct {
	mutationResult
	Confirmation string `json:"confirmationId"`
	Detail       any    `json:"detail,omitempty"`
}

type mutationOutcome struct {
	fileExpires int64
	replay      <-chan error
	Session     string `json:"sessionId,omitempty"`
	Record      string `json:"recordId,omitempty"`
	File        string `json:"fileId,omitempty"`
	Revision    string `json:"revision,omitempty"`
}

type mutationPlan struct {
	preview  mutationPreview
	detail   any
	count    int
	deadline int64
	commit   func() (mutationOutcome, error)
}

func mutationFailure(err error) error {
	switch err {
	case errReadInvalid, errReadForbidden, errReadMissing, errReadScope, errReadBusy, errReadActive, errReadClosing, errReadDamaged,
		errReadRevision, errUnauthorized, errConfirmation, errStaleSession, errStorage, errUnknown, errNeedsDevice:
		return err
	case context.Canceled, context.DeadlineExceeded:
		return errMutationTimeout
	}
	// Errors from a filesystem, parser or network must never leave the phone.
	return errUnknown
}

// At most one unconfirmed or executing plan per peer. Never hold a listener
// or capture lock across a preview, filesystem I/O, JNI callback or user wait.
func (p *remotePeer) propose(ctx context.Context, result mutationResult, args any, prepare func() (mutationPlan, error)) (mutationResult, error) {
	if !p.permits(result.Action) {
		return mutationResult{}, errReadForbidden
	}
	if result.Session != "" && !p.reader.visible(result.Session) {
		return mutationResult{}, errReadMissing
	}
	e := p.reader.e
	digest := readDigest(args)
	e.mu.Lock()
	p.expireMutationLocked()
	prev, err := p.previousLocked(result.ID, result.Action, digest)
	if err != nil {
		e.mu.Unlock()
		return mutationResult{}, err
	}
	if prev != nil {
		r, err := prev.result, prev.preparationError
		e.mu.Unlock()
		return r, err
	}
	if p.proposal != nil {
		e.mu.Unlock()
		return mutationResult{}, errReadBusy
	}
	result.State = "preparing"
	job := &mutationJob{result: result, digest: digest}
	p.mutations[result.ID], p.proposal = job, job
	e.mu.Unlock()

	plan, err := prepare()
	e.mu.Lock()
	defer e.mu.Unlock()
	if p.revoked() || p.proposal != job {
		return mutationResult{}, errUnauthorized
	}
	if err == nil {
		err = ctx.Err()
	}
	if err != nil {
		// No operation was accepted. Concurrent observers can still see a
		// terminal failure if they saw "preparing" before this response.
		job.preparationError = mutationFailure(err)
		p.finishMutationLocked(job, "failed", job.preparationError)
		return mutationResult{}, job.preparationError
	}
	r := &job.result
	preview := plan.preview
	r.State, r.Count, r.Preview = "pending", plan.count, &preview
	r.Expires = min(time.Now().Add(mutationLifetime).UnixMilli(), p.info.ExpiresMs)
	if plan.deadline > 0 {
		r.Expires = min(r.Expires, plan.deadline)
	}
	job.confirmation, job.plan = uid(), &plan
	p.expireMutationLocked()
	return job.result, nil
}

func (p *remotePeer) expireMutationLocked() {
	if job := p.proposal; job != nil && job.result.State == "pending" && time.Now().UnixMilli() >= job.result.Expires {
		p.finishMutationLocked(job, "expired", errConfirmation)
	}
}

func (p *remotePeer) reviewLocked() *mutationReview {
	p.expireMutationLocked()
	job := p.proposal
	if job == nil || job.result.State != "pending" {
		return nil
	}
	return &mutationReview{job.result, job.confirmation, job.plan.detail}
}

// Only the trusted phone host can consume the single-use confirmation.
// Validation is repeated at each operation's actual commit point.
func (e *Engine) decideMutation(cmd command) (mutationResult, error) {
	e.remote.mu.Lock()
	s := e.remote.current
	if s == nil || s.expired() {
		e.remote.mu.Unlock()
		return mutationResult{}, errUnauthorized
	}
	p := s.findLocked(cmd.ID)
	e.remote.mu.Unlock()
	if p == nil {
		return mutationResult{}, errUnauthorized
	}
	e.mu.Lock()
	p.expireMutationLocked()
	job := p.proposal
	if p.revoked() || job == nil || job.result.State != "pending" || job.confirmation != cmd.Token {
		e.mu.Unlock()
		return mutationResult{}, errConfirmation
	}
	if !cmd.Confirmed {
		r := p.finishMutationLocked(job, "rejected", errRejected)
		e.mu.Unlock()
		return r, nil
	}
	job.result.State = "executing"
	commit := job.plan.commit
	job.plan = nil
	e.mu.Unlock()
	out, err := commit()
	e.mu.Lock()
	defer e.mu.Unlock()
	if err != nil {
		err = mutationFailure(err)
		state := "failed"
		if err == errUnknown {
			state = "outcome_unknown"
		}
		return p.finishMutationLocked(job, state, err), nil
	}
	job.result.apply(out)
	if out.replay != nil {
		// A transport error may occur after the recipient processed the
		// request. Preserve the child ID and never issue a second request.
		go func() {
			err := <-out.replay
			e.mu.Lock()
			defer e.mu.Unlock()
			if err != nil {
				p.finishMutationLocked(job, "outcome_unknown", errUnknown)
			} else {
				p.finishMutationLocked(job, "succeeded", nil)
			}
		}()
		return job.result, nil
	}
	return p.finishMutationLocked(job, "succeeded", nil), nil
}

func (r *mutationResult) apply(out mutationOutcome) {
	if out.Session != "" {
		r.Session = out.Session
	}
	if out.Record != "" {
		r.SourceRecord = r.Record
		r.Record = out.Record
	}
	r.File, r.FileExpires = out.File, out.fileExpires
	r.Revision = out.Revision
}

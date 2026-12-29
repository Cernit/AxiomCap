package main

import (
	"context"
	"errors"
	"time"
)

const mutationLifetime = 2 * time.Minute

var (
	errStorage = errors.New("storage_failed")

	errMutationTimeout = errors.New("timeout")
)

type mutationPreview struct {
	input     string // Local import retry digest. Never serialized.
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

type mutationOutcome struct {
	cancelReplay context.CancelFunc
	fileExpires  int64
	replay       <-chan error
	Session      string `json:"sessionId,omitempty"`
	Record       string `json:"recordId,omitempty"`
	File         string `json:"fileId,omitempty"`
	Revision     string `json:"revision,omitempty"`
}

type mutationPlan struct {
	preview mutationPreview

	count    int
	deadline int64
	commit   func() (mutationOutcome, error)
}

func mutationFailure(err error) error {
	switch err {
	case errReadInvalid, errReadForbidden, errReadMissing, errReadScope, errReadBusy, errReadActive, errReadClosing, errReadDamaged,
		errReadRevision, errUnauthorized, errConfirmation, errStaleSession, errStorage, errStorageLow, errUnknown, errNeedsDevice:
		return err
	case context.Canceled, context.DeadlineExceeded:
		return errMutationTimeout
	}
	// Errors from a filesystem, parser or network must never leave the phone.
	return errUnknown
}

// At most one queued or executing plan per peer. Never hold a listener
// or capture lock across a preview, filesystem I/O, or JNI callback.
func (p *remotePeer) propose(ctx context.Context, result mutationResult, args any, prepare func() (mutationPlan, error)) (mutationResult, error) {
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

	if result.Action == "session_import" || result.Action == "session_export" {
		// Scanning a full archive can take longer than the HTTP request.
		// Claim the operation ID first, then let Android pick it up even
		// if the browser has already switched to operations_get.
		type reply struct {
			result mutationResult
			err    error
		}
		ready := make(chan reply)
		detached := make(chan struct{})
		defer close(detached)
		go func() {
			r, err := p.prepareMutation(p.ctx, job, prepare)
			select {
			case ready <- reply{r, err}:
			case <-detached:
				if r.State == "pending" {
					e.remote.notify()
				}
			}
		}()
		select {
		case r := <-ready:
			return r.result, r.err
		case <-time.After(time.Second):
			return result, nil
		case <-ctx.Done():
			return mutationResult{}, ctx.Err()
		}
	}
	return p.prepareMutation(ctx, job, prepare)
}

func (p *remotePeer) prepareMutation(ctx context.Context, job *mutationJob, prepare func() (mutationPlan, error)) (mutationResult, error) {
	e := p.reader.e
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
	r.Expires = time.Now().Add(mutationLifetime).UnixMilli()
	if plan.deadline > 0 {
		r.Expires = min(r.Expires, plan.deadline)
	}
	job.ticket, job.plan = uid(), &plan
	p.expireMutationLocked()
	return job.result, nil
}

func (p *remotePeer) expireMutationLocked() {
	if job := p.proposal; job != nil && job.result.State == "pending" && time.Now().UnixMilli() >= job.result.Expires {
		p.finishMutationLocked(job, "expired", errConfirmation)
	}
}

// The Android host dequeues a prepared plan once, then refreshes the
// corresponding local state. Revalidate at the actual commit point.
func (e *Engine) runMutation(cmd command) (mutationResult, error) {
	e.remote.mu.Lock()
	s := e.remote.current
	if s == nil {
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
	if p.revoked() || job == nil || job.result.State != "pending" || job.ticket != cmd.Token {
		e.mu.Unlock()
		return mutationResult{}, errConfirmation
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

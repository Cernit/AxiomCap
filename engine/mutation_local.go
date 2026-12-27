package main

import (
	"context"
	"time"
)

const (
	receiptLifetime  = 30 * time.Minute
	maxLocalReceipts = 512
	maxLocalPreviews = 32
)

// Local and paired clients have separate operation ID spaces. A local
// review keeps only digests, never a descriptor, path, draft or file.
// All receipt fields are protected by Engine.mu.
type localReceipt struct {
	cancelReplay context.CancelFunc
	digest       string
	check        string
	result       mutationResult
	expires      time.Time
	done         chan struct{}
	err          error
}

func (e *Engine) expireLocalLocked() {
	now := time.Now()
	for token, receipt := range e.localWrites {
		if receipt.result.State == "executing" || now.Before(receipt.expires) {
			continue
		}
		if receipt.result.State == "pending" {
			// An expired picker can still explain why nothing was done.
			// Do not let abandoned previews displace submitted operations.
			receipt.result.State, receipt.result.Error = "expired", errConfirmation.Error()
			receipt.check, receipt.err = "", errConfirmation
			receipt.expires = receipt.expires.Add(receiptLifetime)
		}
		if !now.Before(receipt.expires) {
			delete(e.localWrites, token)
		}
	}
}

func (e *Engine) previousLocalLocked(id, action, digest string) (*localReceipt, error) {
	if !operationID.MatchString(id) {
		return nil, errReadInvalid
	}
	e.expireLocalLocked()
	if receipt := e.localWrites[id]; receipt != nil {
		if receipt.result.Action != action || receipt.digest != digest {
			return nil, errReadRevision
		}
		return receipt, nil
	}
	if len(e.localWrites) >= maxLocalReceipts {
		return nil, errReadBusy
	}
	return nil, nil
}

func (e *Engine) rememberLocalLocked(digest string, r mutationResult) *localReceipt {
	if e.localWrites == nil {
		e.localWrites = make(map[string]*localReceipt)
	}
	receipt := &localReceipt{digest: digest, result: r, expires: time.Now().Add(receiptLifetime)}
	e.localWrites[r.ID] = receipt
	return receipt
}

// The operation ID is issued with the preview. Android must submit the
// original arguments again. Only this process can consume the approval.
type localConfirmation struct {
	Operation string `json:"operationId"`
	Expires   int64  `json:"expiresMs"`
}

func (e *Engine) reviewLocal(r mutationResult, digest, check string) (localConfirmation, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	e.expireLocalLocked()
	// Repeated changes to a picker switch can produce many abandoned
	// previews. Never evict an accepted operation to make room for one.
	var oldest *localReceipt
	unsubmitted := 0
	for _, job := range e.localWrites {
		if job.result.State == "pending" || job.result.State == "expired" {
			unsubmitted++
			if oldest == nil || job.result.State == "expired" && oldest.result.State == "pending" ||
				job.result.State == oldest.result.State && job.expires.Before(oldest.expires) {
				oldest = job
			}
		}
	}
	if oldest != nil && (unsubmitted >= maxLocalPreviews || len(e.localWrites) >= maxLocalReceipts) {
		delete(e.localWrites, oldest.result.ID)
	}
	if len(e.localWrites) >= maxLocalReceipts {
		return localConfirmation{}, errReadBusy
	}
	r.ID, r.State = uid(), "pending"
	job := e.rememberLocalLocked(digest, r)
	job.check = check
	job.expires = time.Now().Add(mutationLifetime)
	job.result.Expires = job.expires.UnixMilli()
	return localConfirmation{r.ID, job.result.Expires}, nil
}

func (e *Engine) localOperation(id string) (mutationResult, error) {
	if !operationID.MatchString(id) {
		return mutationResult{}, errReadInvalid
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	e.expireLocalLocked()
	job := e.localWrites[id]
	if job == nil {
		return mutationResult{}, errReadMissing
	}
	return job.result, nil
}

func (e *Engine) finishLocalLocked(job *localReceipt, err error) {
	job.cancelReplay = nil
	r := &job.result
	r.State = "succeeded"
	if err != nil {
		// Keep native exception text and provider paths out of both the
		// operation query and the audit. The first caller gets the UI error.
		job.err = mutationFailure(err)
		if job.err == errUnknown && err != errUnknown {
			job.err = errReadInvalid
		}
		r.Error, r.State = job.err.Error(), "failed"
		if job.err == errUnknown {
			r.State = "outcome_unknown"
		}
	}
	job.expires = time.Now().Add(receiptLifetime)
	e.auditLocked("android", "", *r)
	if job.done != nil {
		close(job.done)
	}
}

// Claim the review before any I/O. A duplicate can wait for the first
// result without holding the engine lock. A replay returns its child ID
// immediately and publishes its final transport outcome asynchronously.
func (e *Engine) commitLocal(id, action, digest string, commit func(check string, preview mutationResult) (mutationOutcome, error)) (mutationResult, error) {
	e.mu.Lock()
	job, err := e.previousLocalLocked(id, action, digest)
	if err != nil || job == nil {
		e.mu.Unlock()
		if err == nil {
			err = errConfirmation
		}
		return mutationResult{}, err
	}
	if job.result.State != "pending" {
		done := job.done
		e.mu.Unlock()
		if done != nil {
			<-done
		}
		e.mu.Lock()
		defer e.mu.Unlock()
		return job.result, job.err
	}
	job.result.State = "executing"
	job.done = make(chan struct{})
	check, preview := job.check, job.result
	job.check = ""
	e.mu.Unlock()

	out, err := commit(check, preview)
	e.mu.Lock()
	defer e.mu.Unlock()
	if err == nil {
		job.result.apply(out)
		if out.replay != nil {
			job.cancelReplay = out.cancelReplay
			close(job.done)
			job.done = nil
			go func() {
				transportErr := <-out.replay
				e.mu.Lock()
				defer e.mu.Unlock()
				if transportErr != nil {
					transportErr = errUnknown
				}
				e.finishLocalLocked(job, transportErr)
			}()
			return job.result, nil
		}
	}
	e.finishLocalLocked(job, err)
	return job.result, err
}

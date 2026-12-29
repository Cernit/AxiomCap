package main

import "context"

type importRequest struct {
	ID   string `json:"operationId"`
	File string `json:"fileId"`
}

type remoteImport struct {
	peer  *remotePeer
	claim *diskClaim
}

func (p *remotePeer) requestImport(ctx context.Context, q importRequest) (mutationResult, error) {
	r := mutationResult{ID: q.ID, Action: "session_import"}
	return p.propose(ctx, r, q, func() (mutationPlan, error) {
		e := p.reader.e
		if err := e.reads.acquire(p.ctx); err != nil {
			return mutationPlan{}, err
		}
		defer e.reads.release()
		input, err := p.uploadReader(q.File, false)
		if err != nil {
			return mutationPlan{}, err
		}
		format := input.file.kind
		report, err := e.importSession(p.reader.root, format, input, nil, &remoteImport{peer: p})
		expires := input.finish()
		if err != nil {
			if err == errReadForbidden || err == errUnauthorized || err == errReadBusy || err == errStorageLow || err == errStorage {
				return mutationPlan{}, err
			}
			return mutationPlan{}, errReadInvalid
		}
		// The staged upload is already counted by the filesystem. Reserve
		// only the additional disk space for the new private recording.
		check, err := e.remote.space.reserve(p.reader.root, report.diskBytes)
		if err != nil {
			return mutationPlan{}, err
		}
		check.release()
		expected := report.importConfirmation
		return mutationPlan{
			deadline: expires,
			count:    report.Count,
			preview:  report.preview(format),

			commit: func() (mutationOutcome, error) {
				current, err := p.uploadReader(q.File, false)
				if err != nil {
					return mutationOutcome{}, err
				}
				defer current.finish()
				claim, err := e.remote.space.reserve(p.reader.root, report.diskBytes)
				if err != nil {
					return mutationOutcome{}, err
				}
				defer claim.release()
				imported, err := e.importSession(p.reader.root, format, current, &expected, &remoteImport{p, claim})
				if err != nil {
					switch err {
					case errReadRevision, errReadForbidden, errUnauthorized, errReadBusy, errStorageLow, errUnknown:
						return mutationOutcome{}, err
					}
					return mutationOutcome{}, storageFailure(err)
				}
				p.releaseFiles(q.File)

				return mutationOutcome{Session: imported.Session, Record: imported.record}, nil
			},
		}, nil
	})
}

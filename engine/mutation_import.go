package main

import (
	"context"
	"path/filepath"
	"strings"
)

type importRequest struct {
	ID   string `json:"operationId"`
	File string `json:"fileId"`
}

func (p *remotePeer) requestImport(ctx context.Context, q importRequest) (mutationResult, error) {
	r := mutationResult{ID: q.ID, Action: "session_import"}
	return p.propose(ctx, r, q, func() (mutationPlan, error) {
		e := p.reader.e
		if err := e.reads.acquire(ctx); err != nil {
			return mutationPlan{}, err
		}
		defer e.reads.release()
		file, expires, err := p.uploaded(q.File, false)
		if err != nil {
			return mutationPlan{}, err
		}
		format := strings.TrimPrefix(strings.ToLower(filepath.Ext(file.Name)), ".")
		if format == "axcap" {
			format = "json"
		}
		input, err := readImportFile(format, file.Data, 0)
		if err != nil {
			return mutationPlan{}, errReadInvalid
		}
		report, err := e.importSession(p.reader.root, input, nil, p)
		if err != nil {
			if err == errReadForbidden || err == errUnauthorized || err == errReadBusy {
				return mutationPlan{}, err
			}
			return mutationPlan{}, errReadInvalid
		}
		expected := report.importConfirmation
		digest := input.digest
		return mutationPlan{
			deadline: expires,
			count:    report.Count,
			preview:  report.preview(format),

			commit: func() (mutationOutcome, error) {
				f, _, err := p.uploaded(q.File, false)
				if err != nil {
					return mutationOutcome{}, err
				}
				current, err := readImportFile(format, f.Data, 0)
				if err != nil || current.digest != digest {
					return mutationOutcome{}, errReadRevision
				}
				imported, err := e.importSession(p.reader.root, current, &expected, p)
				if err != nil {
					switch err {
					case errReadRevision, errReadForbidden, errUnauthorized, errReadBusy, errUnknown:
						return mutationOutcome{}, err
					}
					return mutationOutcome{}, errStorage
				}
				p.releaseFiles(q.File)

				return mutationOutcome{Session: imported.Session, Record: imported.record}, nil
			},
		}, nil
	})
}

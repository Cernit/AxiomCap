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

type importReview struct {
	Name    string   `json:"name"`
	Digest  string   `json:"sha256"`
	Victims []string `json:"evictedSessions,omitempty"`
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
		format := "json"
		if strings.EqualFold(filepath.Ext(file.Name), ".har") {
			format = "har"
		}
		report, skipped, err := p.importSession(file.Data, format, nil)
		if err != nil {
			if err == errReadForbidden || err == errUnauthorized || err == errReadBusy {
				return mutationPlan{}, err
			}
			return mutationPlan{}, errReadInvalid
		}
		expected := report.importConfirmation
		digest := fileDigest(file.Data)
		return mutationPlan{
			deadline: expires,
			count:    report.Count,
			preview:  mutationPreview{Format: format, Bytes: report.Bytes, Partial: report.Partial, Evictions: report.Evictions, Skipped: skipped},
			detail:   importReview{file.Name, digest, report.EvictedSessions},
			commit: func() (mutationOutcome, error) {
				f, _, err := p.uploaded(q.File, false)
				if err != nil {
					return mutationOutcome{}, err
				}
				if fileDigest(f.Data) != digest {
					return mutationOutcome{}, errReadRevision
				}
				imported, _, err := p.importSession(f.Data, format, &expected)
				if err != nil {
					switch err {
					case errReadRevision, errReadForbidden, errUnauthorized, errReadBusy, errUnknown:
						return mutationOutcome{}, err
					}
					return mutationOutcome{}, errStorage
				}
				p.releaseFiles(q.File)
				// The new session is not automatically added to the grant.
				return mutationOutcome{Session: imported.Session}, nil
			},
		}, nil
	})
}

// Reuse the phone's bounded parser and publication path. The private import
// directory is renamed only with the exact approved eviction set.
func (p *remotePeer) importSession(data []byte, format string, expected *importConfirmation) (importReport, int, error) {
	cmd := command{Op: "inspect", Data: data, importPeer: p}
	if expected != nil {
		cmd.Op, cmd.Path = "import", p.reader.root
		cmd.HAR.importConfirmation, cmd.JSON.importConfirmation = *expected, *expected
	}
	if format == "har" {
		cmd.Op += "HAR"
		report, err := p.reader.e.importHAR(cmd)
		return report.importReport, report.Skipped, err
	}
	cmd.Op += "JSON"
	report, err := p.reader.e.importJSON(cmd)
	return report.importReport, 0, err
}

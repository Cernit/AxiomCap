package main

import (
	"errors"
	"os"
	"path/filepath"
)

type localImportReport struct {
	localConfirmation
	importReport
}

type localImportResult struct {
	mutationResult
	Moments []moment `json:",omitempty"`
}

func (e *Engine) localImport(cmd command) (any, error) {
	file, err := readImportFile(cmd.Action, cmd.Data, cmd.FD)
	if err != nil {
		return nil, err
	}
	preview := cmd.Op == "sessionImportPreview"
	if !filepath.IsAbs(cmd.Path) || preview != (cmd.Token == "") {
		return nil, errReadInvalid
	}
	args := readDigest(cmd.Path, cmd.Action, file.digest)
	if preview {
		report, err := e.importSession(cmd.Path, file, nil, nil)
		if err != nil {
			return nil, err
		}
		preview := report.preview(cmd.Action)
		r := mutationResult{Action: "session_import", Count: report.Count, Preview: &preview}
		confirmation, err := e.reviewLocal(r, args, report.Digest)
		return localImportReport{confirmation, report}, err
	}
	r, err := e.commitLocal(cmd.Token, "session_import", args, func(check string, plan mutationResult) (mutationOutcome, error) {
		report, err := e.importSession(cmd.Path, file, &importConfirmation{Digest: check, Evictions: plan.Preview.Evictions}, nil)
		if err != nil {
			var ioErr *os.PathError
			if errors.As(err, &ioErr) {
				return mutationOutcome{}, errStorage
			}
			return mutationOutcome{}, err
		}
		return mutationOutcome{Session: report.Session, Record: report.record}, nil
	})
	if err != nil {
		return nil, err
	}
	// Markers stay in the session, never in the receipt or audit log.
	e.mu.Lock()
	marks := e.moments[r.Session]
	e.mu.Unlock()
	return localImportResult{r, marks}, nil
}

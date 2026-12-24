package main

import (
	"errors"
	"os"
	"path/filepath"
)

type localImportReport struct {
	localConfirmation
	jsonReport
	Skipped            int
	Method, Host, Note string `json:",omitempty"`
}

type localImportResult struct {
	mutationResult
	Moments []moment `json:",omitempty"`
}

func (e *Engine) localImport(cmd command) (any, error) {
	limit := sessionFileLimit
	switch cmd.Action {
	case "http", "https":
		limit = 1 << 20
	case "har":
		limit = harLimit
	case "json":
	default:
		if cmd.FD > 0 {
			os.NewFile(uintptr(cmd.FD), "input").Close()
		}
		return nil, errReadInvalid
	}
	// Consume (and close) each detached descriptor, including on a retry.
	// Do not retain provider bytes while waiting for a human decision.
	data, err := readImportBytes(cmd, "导入", limit)
	if err != nil {
		return nil, err
	}
	preview := cmd.Op == "sessionImportPreview"
	if !filepath.IsAbs(cmd.Path) || preview != (cmd.Token == "") {
		return nil, errReadInvalid
	}
	hash := fileDigest(data)
	args := readDigest(cmd.Path, cmd.Action, hash)
	run := func(confirmation importConfirmation) (localImportReport, string, error) {
		var report localImportReport
		input := command{Data: data, Path: cmd.Path}
		switch cmd.Action {
		case "json":
			if !preview {
				input.Op, input.JSON.importConfirmation = "importJSON", confirmation
			}
			j, err := e.importJSON(input)
			report.jsonReport = j
			return report, "", err
		case "har":
			if !preview {
				input.Op, input.HAR.importConfirmation = "importHAR", confirmation
			}
			h, err := e.importHAR(input)
			report.importReport, report.Skipped = h.importReport, h.Skipped
			return report, "", err
		default:
			x, err := e.parseHTTP(data, cmd.Action)
			if err != nil {
				return report, "", err
			}
			report.Bytes, report.Digest = len(data), hash
			report.Method, report.Host, report.Note = x.Method, x.Host, x.Note
			if x.incomplete() {
				report.Partial = 1
			}
			err = e.applyImport(cmd.Path, &report.importReport, []Exchange{x}, nil, !preview, confirmation, nil)
			return report, x.ID, err
		}
	}

	if preview {
		report, _, err := run(importConfirmation{})
		if err != nil {
			return nil, err
		}
		r := mutationResult{Action: "session_import", Count: report.Count,
			Preview: &mutationPreview{Format: cmd.Action, Bytes: report.Bytes, Partial: report.Partial, Skipped: report.Skipped, Evictions: report.Evictions}}
		report.localConfirmation, err = e.reviewLocal(r, args, report.Digest)
		return report, err
	}
	r, err := e.commitLocal(cmd.Token, "session_import", args, func(check string, plan mutationResult) (mutationOutcome, error) {
		report, id, err := run(importConfirmation{Digest: check, Evictions: plan.Preview.Evictions})
		if err != nil {
			var ioErr *os.PathError
			if errors.As(err, &ioErr) {
				return mutationOutcome{}, errStorage
			}
			return mutationOutcome{}, err
		}
		return mutationOutcome{Session: report.Session, Record: id}, nil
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

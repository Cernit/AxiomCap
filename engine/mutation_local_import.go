package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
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
	// Own the detached descriptor even on invalid arguments and retries.
	var input io.Reader = bytes.NewReader(cmd.Data)
	if cmd.FD > 0 {
		f := os.NewFile(uintptr(cmd.FD), "input")
		defer f.Close()
		input = f
	}
	limit, err := importLimit(cmd.Action)
	if err != nil {
		return nil, err
	}
	preview := cmd.Op == "sessionImportPreview"
	if !filepath.IsAbs(cmd.Path) || preview != (cmd.Token == "") {
		return nil, errReadInvalid
	}
	// Fail fast for a known oversize document. The limited stream still
	// applies for pipes, providers without sizes, and changing files.
	if f, ok := input.(*os.File); ok {
		if info, err := f.Stat(); err == nil && info.Mode().IsRegular() && info.Size() > int64(limit) {
			return nil, importSizeError(limit)
		}
	}
	args := readDigest(cmd.Path, cmd.Action)
	if preview {
		report, err := e.importSession(cmd.Path, cmd.Action, input, nil, nil)
		if err != nil {
			return nil, err
		}
		preview := report.preview(cmd.Action)
		preview.input = report.input
		r := mutationResult{Action: "session_import", Count: report.Count, Preview: &preview}
		confirmation, err := e.reviewLocal(r, args, report.Digest)
		return localImportReport{confirmation, report}, err
	}
	consumed := false
	r, err := e.commitLocal(cmd.Token, "session_import", args, func(check string, plan mutationResult) (mutationOutcome, error) {
		consumed = true
		report, err := e.importSession(cmd.Path, cmd.Action, input, &importConfirmation{Digest: check, Evictions: plan.Preview.Evictions}, nil)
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
	if !consumed {
		// Retried callbacks get the original receipt only for the same bytes.
		h := sha256.New()
		n, err := io.Copy(h, io.LimitReader(input, int64(limit)+1))
		if err != nil || n > int64(limit) || hex.EncodeToString(h.Sum(nil)) != r.Preview.input {
			return nil, errReadRevision
		}
	}
	// Markers stay in the session, never in the receipt or audit log.
	e.mu.Lock()
	marks := e.moments[r.Session]
	e.mu.Unlock()
	return localImportResult{r, marks}, nil
}

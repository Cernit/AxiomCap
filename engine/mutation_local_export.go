package main

import (
	"context"
	"io"
	"os"
	"path/filepath"
)

type exportReview struct {
	localConfirmation
	exportReport
}

// The choice between retained memory and saved bodies belongs to the engine.
// A quota-limited archive may contain fewer rows than the working set. Never
// drop an unsaved row from a selection or combine two different sources.
func (c readClient) localExportSource(ctx context.Context, q *exportRequest) error {
	if recordID.MatchString(q.Session) {
		r, err := c.openRecording(ctx, q.Session)
		switch err {
		case nil:
			defer r.f.Close()
			available := len(r.index.order) > 0
			for _, id := range q.IDs {
				if _, ok := r.index.byID[id]; !ok {
					available = false
					break
				}
			}
			if available {
				q.Source, q.Version = closedHistory, r.version
				return nil
			}
		case errReadActive, errReadClosing, errReadMissing:
		default:
			return err
		}
	}
	q.Source = workingSet
	version, err := c.exportVersion(*q)
	q.Version = version
	return err
}

func (e *Engine) localExport(cmd command) (any, error) {
	preview := cmd.Op == "sessionExportPreview"
	var q exportRequest
	if !decodeRequest(cmd.Read, &q, maxMutationInput) || !filepath.IsAbs(cmd.Path) || q.Session == "" ||
		q.Source != "" || q.Version != "" || q.ID != "" || q.Instance != "" ||
		cmd.FD != 0 || preview != (cmd.Token == "") || cmd.Action != "" && cmd.Action != "list" && cmd.Action != "selection" {
		return nil, errReadInvalid
	}
	c := e.localReader(cmd.Path)
	if err := c.validateExport(q); err != nil {
		return nil, err
	}
	q.currentList = cmd.Action == "list"
	digest := readDigest(cmd.Path, q.currentList, q)
	render := func(w io.Writer) (exportReport, string, error) {
		ctx := context.Background()
		if err := c.localExportSource(ctx, &q); err != nil {
			return exportReport{}, "", err
		}
		report, bytesHash, err := c.renderExport(ctx, q, w)
		return report, readDigest(q.Source, q.Version, bytesHash), err
	}
	if preview {
		report, check, err := render(io.Discard)
		if err != nil {
			return nil, err
		}
		r := mutationResult{Action: "session_export", Session: q.Session, Count: report.Count, Preview: &report.mutationPreview}
		review, err := e.reviewLocal(r, digest, check)
		return exportReview{review, report}, err
	}
	return e.commitLocal(cmd.Token, "session_export", digest, func(expected string, _ mutationResult) (mutationOutcome, error) {
		// An Android document can be a non-seekable pipe. Stream one row
		// at a time to a private, already unlinked file. Verify even saved
		// body suffixes before handing the provider its first byte.
		staged, err := temporaryFile(cmd.Path)
		if err != nil {
			return mutationOutcome{}, err
		}
		defer staged.Close()
		report, check, err := render(staged)
		if err != nil {
			return mutationOutcome{}, err
		}
		if check != expected {
			return mutationOutcome{}, errReadRevision
		}
		// Opening an Android "wt" descriptor may itself truncate an
		// existing document. Only the winning, verified commit may ask.
		if e.openExport == nil {
			return mutationOutcome{}, errNeedsDevice
		}
		fd := e.openExport(cmd.Token)
		if fd < 0 {
			return mutationOutcome{}, errStorage
		}
		dst := os.NewFile(uintptr(fd), "session")
		n, err := io.Copy(dst, io.NewSectionReader(staged, 0, int64(report.Bytes)))
		closeErr := dst.Close()
		if err != nil || closeErr != nil || n != int64(report.Bytes) {
			return mutationOutcome{}, errUnknown
		}
		return mutationOutcome{}, nil
	})
}

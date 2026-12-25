package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
	"math"
)

type exportRequest struct {
	currentList bool     // JNI only. The history index still has to prove completeness.
	ID          string   `json:"operationId"`
	Instance    string   `json:"instanceId"`
	Session     string   `json:"sessionId"`
	Source      string   `json:"source"`
	Version     string   `json:"version"`
	Format      string   `json:"format"`
	All         bool     `json:"wholeSource"`
	IDs         []string `json:"recordIds,omitempty"`
	Query       bool     `json:"includeQuery"`
	Bodies      bool     `json:"includeBodies"`
	Comments    bool     `json:"includeComments"`
	Actual      bool     `json:"actual"`
}

func (c readClient) validateExport(q exportRequest) error {
	if q.Format != "json" && q.Format != "har" || q.Format == "json" && q.Actual ||
		q.All && q.IDs != nil || !q.All && len(q.IDs) == 0 || len(q.IDs) > rowLimit {
		return errReadInvalid
	}
	seen := make(map[string]bool, len(q.IDs))
	for _, id := range q.IDs {
		if id == "" || !c.local && !recordID.MatchString(id) || seen[id] {
			return errReadInvalid
		}
		seen[id] = true
	}
	return nil
}

func (p *remotePeer) requestExport(ctx context.Context, q exportRequest) (mutationResult, error) {
	r := mutationResult{ID: q.ID, Action: "session_export", Session: q.Session}
	if !p.permits(r.Action) {
		return mutationResult{}, errReadForbidden
	}
	c := p.reader
	if !c.visible(q.Session) || q.Instance != c.e.reads.instance {
		return mutationResult{}, errReadMissing
	}
	if q.Version == "" {
		return mutationResult{}, errReadInvalid
	}
	if err := c.validateExport(q); err != nil {
		return mutationResult{}, err
	}
	// Both portable formats preserve original header values. JSON can also
	// include highlights, passive findings and long-connection messages.
	if !c.canRead("url") || !c.canRead("headers") || q.Bodies && !c.canRead("bodies") ||
		(q.Comments || q.Format == "json") && !c.canRead("notes") ||
		q.Format == "json" && (!c.canRead("checks") || q.Bodies && !c.canRead("messages")) {
		return mutationResult{}, errReadForbidden
	}
	return p.propose(ctx, r, q, func() (mutationPlan, error) {
		report, digest, err := c.renderExport(ctx, q, io.Discard)
		if err != nil {
			return mutationPlan{}, err
		}
		plan := mutationPlan{preview: report.mutationPreview, count: report.Count, detail: q}
		plan.commit = func() (mutationOutcome, error) {
			f, err := temporaryFile(c.root)
			if err != nil {
				return mutationOutcome{}, err
			}
			defer func() {
				if f != nil {
					f.Close()
				}
			}()
			_, actual, err := c.renderExport(p.ctx, q, f)
			if err != nil {
				return mutationOutcome{}, err
			}
			if digest != actual {
				return mutationOutcome{}, errReadRevision
			}
			b := &p.files
			b.mu.Lock()
			defer b.mu.Unlock()
			if p.revoked() {
				return mutationOutcome{}, errUnauthorized
			}
			total, count := b.usageLocked(false)
			if count >= maxTransfers || total+report.Bytes > sessionFileLimit {
				return mutationOutcome{}, errReadBusy
			}
			t := &transfer{file: f, kind: q.Format, size: report.Bytes}
			p.keepFileLocked(t)
			f = nil
			return mutationOutcome{File: t.id, fileExpires: t.expires}, nil
		}
		return plan, nil
	})
}

type limitedExport struct {
	ctx       context.Context
	remaining int
	out       io.Writer
}

func (w *limitedExport) Write(b []byte) (int, error) {
	if err := w.ctx.Err(); err != nil {
		return 0, err
	}
	if len(b) > w.remaining {
		return 0, errReadScope
	}
	w.remaining -= len(b)
	n, err := w.out.Write(b)
	if err != nil {
		return n, errStorage
	}
	return n, nil
}

// Counts of comments and markers are for the local picker only. Paired
// clients receive the embedded, permission-safe preview.
type exportReport struct {
	mutationPreview
	Count, Comments, Marks, OmittedBodies int
	ExceedsImportLimits                   bool
}

func (c readClient) exportVersion(q exportRequest) (string, error) {
	if !c.local || q.All {
		return c.workingRows(q.Session, false, "").version, nil
	}
	// A local selection can stay open during a capture. Only the chosen
	// rows should invalidate the picker, never an unrelated arrival.
	revisions := make([]int64, len(q.IDs))
	c.e.mu.Lock()
	for i, id := range q.IDs {
		x, ok := c.e.rows[id]
		if !ok || x.Session != q.Session {
			c.e.mu.Unlock()
			return "", errReadMissing
		}
		revisions[i] = x.changedAt
	}
	c.e.mu.Unlock()
	return readDigest(c.e.reads.instance, q.Session, q.IDs, revisions), nil
}

// The existing encoders produce both passes. Hash the actual bytes including
// archive body suffixes, and recheck the source version on both sides of
// rendering. Never expose a partial or unconfirmed file to the downloader.
func (c readClient) renderExport(ctx context.Context, q exportRequest, dest io.Writer) (exportReport, string, error) {
	var empty exportReport
	e := c.e
	if err := e.reads.acquire(ctx); err != nil {
		return empty, "", err
	}
	defer e.reads.release()
	h := sha256.New()
	limit := sessionFileLimit
	if c.local && q.Source == closedHistory && q.Format == "json" {
		// Local streamed backups can exceed the portable import limit.
		limit = math.MaxInt
	}
	w := &limitedExport{ctx, limit, io.MultiWriter(h, dest)}
	o := fileOptions{IDs: q.IDs, IncludeQuery: q.Query, IncludeBodies: q.Bodies, IncludeComments: q.Comments, Actual: q.Actual, OmitMoments: !q.All && !(c.local && q.currentList)}
	cmd := command{Session: q.Session, exportSink: w}
	var check func() error
	switch q.Source {
	case workingSet:
		check = func() error {
			if version, err := c.exportVersion(q); err != nil || version != q.Version {
				return errReadRevision
			}
			return ctx.Err()
		}
		if err := check(); err != nil {
			return empty, "", err
		}
		// An in-memory window need not contain a whole archived session.
		o.OmitMoments = true
	case closedHistory:
		cmd.Path = c.root
		recording, err := c.openRecording(ctx, q.Session)
		if err != nil {
			return empty, "", err
		}
		defer recording.f.Close()
		if recording.version != q.Version {
			return empty, "", errReadRevision
		}
		check = func() error {
			if err := c.checkClosed(q.Session); err != nil {
				return err
			}
			return recording.check(ctx)
		}
	default:
		return empty, "", errReadScope
	}
	preview := exportReport{mutationPreview: mutationPreview{Format: q.Format, Source: q.Source}}
	var report any
	var err error
	if q.Format == "har" {
		cmd.Op, cmd.HAR = "previewHAR", o
		report, err = e.exportHAR(cmd)
		if err == nil {
			r := report.(harReport)
			preview.Count, preview.Partial, preview.Skipped = r.Count, r.Partial, r.Skipped
			preview.Comments, preview.OmittedBodies = r.Comments, r.OmittedBodies
		}
		if q.Actual {
			preview.Variant = "actual"
		} else {
			preview.Variant = "original"
		}
	} else {
		cmd.Op, cmd.JSON = "previewJSON", o
		report, err = e.exportJSON(cmd)
		if err == nil {
			r := report.(jsonExportReport)
			preview.Count, preview.Partial = r.Count, r.Partial
			preview.Comments, preview.Marks, preview.ExceedsImportLimits = r.Comments, r.Marks, r.ExceedsImportLimits
		}
		preview.Variant = "all"
	}
	if changed := check(); changed != nil {
		return empty, "", changed
	}
	if err != nil {
		if c.local {
			return empty, "", err
		}
		if errors.Is(err, errStorage) {
			return empty, "", errStorage
		}
		return empty, "", errReadScope
	}
	preview.Bytes = limit - w.remaining
	return preview, hex.EncodeToString(h.Sum(nil)), nil
}

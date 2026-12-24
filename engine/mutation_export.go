package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
)

type exportRequest struct {
	ID       string   `json:"operationId"`
	Instance string   `json:"instanceId"`
	Session  string   `json:"sessionId"`
	Source   string   `json:"source"`
	Version  string   `json:"version"`
	Format   string   `json:"format"`
	All      bool     `json:"wholeSource"`
	IDs      []string `json:"recordIds,omitempty"`
	Query    bool     `json:"includeQuery"`
	Bodies   bool     `json:"includeBodies"`
	Comments bool     `json:"includeComments"`
	Actual   bool     `json:"actual"`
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
	if q.Format != "json" && q.Format != "har" || q.Format == "json" && q.Actual ||
		q.Version == "" || q.All && q.IDs != nil || !q.All && len(q.IDs) == 0 || len(q.IDs) > rowLimit {
		return mutationResult{}, errReadInvalid
	}
	seen := make(map[string]bool, len(q.IDs))
	for _, id := range q.IDs {
		if !recordID.MatchString(id) || seen[id] {
			return mutationResult{}, errReadInvalid
		}
		seen[id] = true
	}
	// Both portable formats preserve original header values. JSON can also
	// include highlights, passive findings and long-connection messages.
	if !c.canRead("url") || !c.canRead("headers") || q.Bodies && !c.canRead("bodies") ||
		(q.Comments || q.Format == "json") && !c.canRead("notes") ||
		q.Format == "json" && (!c.canRead("checks") || q.Bodies && !c.canRead("messages")) {
		return mutationResult{}, errReadForbidden
	}
	return p.propose(ctx, r, q, func() (mutationPlan, error) {
		preview, n, digest, err := c.renderExport(ctx, q, io.Discard)
		if err != nil {
			return mutationPlan{}, err
		}
		plan := mutationPlan{preview: preview, count: n, detail: q}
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
			_, _, actual, err := c.renderExport(p.ctx, q, f)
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
			if count >= maxTransfers || total+preview.Bytes > sessionFileLimit {
				return mutationOutcome{}, errReadBusy
			}
			t := &transfer{file: f, kind: q.Format, size: preview.Bytes}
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

// The existing encoders produce both passes. Hash the actual bytes including
// archive body suffixes, and recheck the source version on both sides of
// rendering. Never expose a partial or unconfirmed file to the downloader.
func (c readClient) renderExport(ctx context.Context, q exportRequest, dest io.Writer) (mutationPreview, int, string, error) {
	var empty mutationPreview
	e := c.e
	if err := e.reads.acquire(ctx); err != nil {
		return empty, 0, "", err
	}
	defer e.reads.release()
	h := sha256.New()
	w := &limitedExport{ctx, sessionFileLimit, io.MultiWriter(h, dest)}
	o := fileOptions{IDs: q.IDs, IncludeQuery: q.Query, IncludeBodies: q.Bodies, IncludeComments: q.Comments, Actual: q.Actual, OmitMoments: !q.All}
	cmd := command{Session: q.Session, exportSink: w}
	var check func() error
	switch q.Source {
	case workingSet:
		check = func() error {
			if c.workingRows(q.Session, false, "").version != q.Version {
				return errReadRevision
			}
			return ctx.Err()
		}
		if err := check(); err != nil {
			return empty, 0, "", err
		}
		// An in-memory window need not contain a whole archived session.
		o.OmitMoments = true
	case closedHistory:
		cmd.Path = c.root
		recording, err := c.openRecording(ctx, q.Session)
		if err != nil {
			return empty, 0, "", err
		}
		defer recording.f.Close()
		if recording.version != q.Version {
			return empty, 0, "", errReadRevision
		}
		check = func() error {
			if err := c.checkClosed(q.Session); err != nil {
				return err
			}
			return recording.check(ctx)
		}
	default:
		return empty, 0, "", errReadScope
	}
	preview := mutationPreview{Format: q.Format, Source: q.Source}
	var count int
	var report any
	var err error
	if q.Format == "har" {
		cmd.Op, cmd.HAR = "previewHAR", o
		report, err = e.exportHAR(cmd)
		if err == nil {
			r := report.(harReport)
			count, preview.Partial, preview.Skipped = r.Count, r.Partial, r.Skipped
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
			count, preview.Partial = r.Count, r.Partial
		}
		preview.Variant = "all"
	}
	if changed := check(); changed != nil {
		return empty, 0, "", changed
	}
	if err != nil {
		if errors.Is(err, errStorage) {
			return empty, 0, "", errStorage
		}
		return empty, 0, "", errReadScope
	}
	preview.Bytes = sessionFileLimit - w.remaining
	return preview, count, hex.EncodeToString(h.Sum(nil)), nil
}

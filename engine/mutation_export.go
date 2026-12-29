package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"io"
)

type exportRequest struct {
	currentList bool     // JNI only. The history index still has to prove completeness.
	sessionList bool     // Local, explicit IDs selected from the full capture list.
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
	limit := rowLimit
	if c.local && q.sessionList {
		limit = maxSessionSelection
	}
	if q.Format != "json" && q.Format != "har" || q.Format == "json" && q.Actual ||
		q.All && q.IDs != nil || !q.All && len(q.IDs) == 0 || len(q.IDs) > limit {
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
	return p.propose(ctx, r, q, func() (mutationPlan, error) {
		report, digest, err := c.renderExport(p.ctx, q, io.Discard)
		if err != nil {
			return mutationPlan{}, err
		}
		b := &p.files
		reserve := func() (*diskClaim, error) {
			b.mu.Lock()
			defer b.mu.Unlock()
			if p.revoked() {
				return nil, errUnauthorized
			}
			if err := b.admitLocked(false, report.Bytes); err != nil {
				return nil, err
			}
			return c.e.remote.space.reserve(c.root, int64(report.Bytes))
		}
		check, err := reserve()
		if err != nil {
			return mutationPlan{}, err
		}
		check.release()
		plan := mutationPlan{preview: report.mutationPreview, count: report.Count}
		plan.commit = func() (mutationOutcome, error) {
			claim, err := reserve()
			if err != nil {
				return mutationOutcome{}, err
			}
			defer claim.release()
			f, err := temporaryFile(c.root)
			if err != nil {
				return mutationOutcome{}, err
			}
			defer func() {
				if f != nil {
					f.Close()
				}
			}()
			_, actual, err := c.renderExport(p.ctx, q, transferWriter{f, claim})
			if err != nil {
				return mutationOutcome{}, err
			}
			if digest != actual {
				return mutationOutcome{}, errReadRevision
			}
			b.mu.Lock()
			defer b.mu.Unlock()
			if p.revoked() {
				return mutationOutcome{}, errUnauthorized
			}
			if err := b.admitLocked(false, report.Bytes); err != nil {
				return mutationOutcome{}, err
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
	if err == errStorageLow {
		return n, err
	}
	if err != nil || n != len(b) {
		return n, errStorage
	}
	return n, nil
}

// Counts of comments and markers are for the local picker only. Paired
// clients receive the embedded, permission-safe preview.
type exportReport struct {
	mutationPreview
	Count, Comments, Marks, OmittedBodies int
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
// rendering. Never expose a partial or inconsistent file to the downloader.
func (c readClient) renderExport(ctx context.Context, q exportRequest, dest io.Writer) (exportReport, string, error) {
	var empty exportReport
	e := c.e
	if err := e.reads.acquire(ctx); err != nil {
		return empty, "", err
	}
	defer e.reads.release()
	source, err := c.openExport(ctx, &q)
	if err != nil {
		return empty, "", err
	}
	if source.history != nil {
		defer source.history.close()
	}
	limit := sessionFileLimit
	if q.Format == "har" {
		limit = harLimit
	}
	h := sha256.New()
	w := &limitedExport{ctx, limit, io.MultiWriter(h, dest)}
	preview := exportReport{mutationPreview: mutationPreview{Format: q.Format, Source: q.Source, Variant: "all"}}
	if q.Format == "har" {
		preview.Variant = "original"
		if q.Actual {
			preview.Variant = "actual"
		}
		err = q.writeHAR(w, source, &preview)
		if err == errReadScope && c.local {
			err = errors.New("HAR 超过 512 MiB，请关闭正文或筛选后再导出")
		}
	} else {
		err = q.writeJSON(w, source, &preview)
		if err == errReadScope && c.local {
			err = errors.New("JSON 超过 8 GiB，请关闭正文或分批导出")
		}
	}
	if source.sessionWriter != nil {
		if err := c.checkSessionExport(ctx, q, source.sessionWriter); err != nil {
			return empty, "", err
		}
	} else if source.history != nil {
		if source.history.live == nil {
			if changed := c.checkClosed(q.Session); changed != nil {
				return empty, "", changed
			}
		}
		if changed := source.history.check(ctx); changed != nil {
			return empty, "", changed
		}
	} else if version, changed := c.exportVersion(q); changed != nil || version != q.Version {
		return empty, "", errReadRevision
	}
	if ctx.Err() != nil {
		return empty, "", ctx.Err()
	}
	if err != nil {
		if c.local {
			return empty, "", err
		}
		if errors.Is(err, errStorageLow) {
			return empty, "", errStorageLow
		}
		if errors.Is(err, errStorage) {
			return empty, "", errStorage
		}
		return empty, "", errReadScope
	}
	preview.Bytes = limit - w.remaining
	digest := hex.EncodeToString(h.Sum(nil))
	if c.local {
		digest = readDigest(q.Source, q.Version, digest)
	}
	return preview, digest, nil
}

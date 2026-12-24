package main

import (
	"context"
	"os"
	"path/filepath"

	"golang.org/x/sys/unix"
)

type deleteRequest struct {
	ID       string `json:"operationId"`
	Instance string `json:"instanceId"`
	Session  string `json:"sessionId"`
}

type deletion struct {
	Revision string `json:"revision"`
	Working  int    `json:"workingSetCount"`
	History  int    `json:"historyCount"`
	Damaged  bool   `json:"damaged"`
}

func (p *remotePeer) requestDelete(ctx context.Context, q deleteRequest) (mutationResult, error) {
	if !p.permits("session_delete") {
		return mutationResult{}, errReadForbidden
	}
	c := p.reader
	if q.Instance != c.e.reads.instance || !c.visible(q.Session) {
		return mutationResult{}, errReadMissing
	}
	r := mutationResult{ID: q.ID, Session: q.Session, Action: "session_delete"}
	return p.propose(ctx, r, q, func() (mutationPlan, error) {
		d, err := c.e.deleteSession(c.root, q.Session, "", false, p)
		if err != nil {
			return mutationPlan{}, err
		}
		return mutationPlan{
			preview: mutationPreview{Working: d.Working, History: d.History}, detail: d,
			commit: func() (mutationOutcome, error) {
				_, err := c.e.deleteSession(c.root, q.Session, d.Revision, true, p)
				return mutationOutcome{}, err
			},
		}, nil
	})
}

// Serialize with publishing imports and reopening an archive. Compare both
// the append-only disk generation and the exact set of in-memory revisions.
// A blind legacy JNI cleanup still drains previous writes. A reviewed operation
// must instead stop and request a new preview when the set changes.
func (e *Engine) deleteSession(root, id, expected string, commit bool, p *remotePeer) (deletion, error) {
	var d deletion
	s, err := openStore(root, id)
	if err != nil || !filepath.IsAbs(root) {
		return d, errReadInvalid
	}
	if commit && expected == "" {
		_ = e.waitChanges(id)
	}
	e.history.publish.Lock()
	defer e.history.publish.Unlock()

	// Include inode and status-change time. Replacing a file while preserving
	// its size and mtime must invalidate a review. Do not hash multi-GiB body
	// files here or include atime (a concurrent reader is harmless).
	var dir, traffic unix.Stat_t
	var meta recordingStatus
	err = unix.Lstat(s.dir, &dir)
	exists := err == nil
	if exists {
		if dir.Mode&unix.S_IFMT != unix.S_IFDIR {
			return d, errReadDamaged
		}
		meta, err = s.metadata()
		d.Damaged = err != nil || meta.Ended == 0
		d.History = meta.Count
		if unix.Lstat(filepath.Join(s.dir, "traffic"), &traffic) != nil || traffic.Mode&unix.S_IFMT != unix.S_IFREG {
			d.Damaged = true
		}
	} else if !os.IsNotExist(err) {
		return d, errStorage
	}
	disk := readDigest(dir.Dev, dir.Ino, dir.Ctim, meta, traffic.Dev, traffic.Ino, traffic.Size, traffic.Mtim, traffic.Ctim)
	e.mu.Lock()
	if p != nil && p.revoked() {
		e.mu.Unlock()
		return d, errUnauthorized
	}
	if e.cfg.Mode == "debug" && e.session == id {
		e.mu.Unlock()
		return d, errReadActive
	}
	if e.recordings[id] != nil || e.history.pending[id] != nil {
		e.mu.Unlock()
		return d, errReadClosing
	}
	if e.replays[id] > 0 {
		e.mu.Unlock()
		return d, errReadBusy
	}
	var rows []struct {
		ID  string
		Rev int64
	}
	for _, key := range e.order {
		x := e.rows[key]
		if x.Session != id {
			continue
		}
		if x.Ticket != "" || x.State == "发送中" || x.State == "等待上游" {
			e.mu.Unlock()
			return d, errReadBusy
		}
		rows = append(rows, struct {
			ID  string
			Rev int64
		}{key, x.changedAt})
	}
	d.Working = len(rows)
	if !exists && len(rows) == 0 && (!commit || expected != "") {
		e.mu.Unlock()
		return d, errReadMissing
	}
	d.Revision = readDigest(e.reads.instance, id, rows, e.moments[id], disk)
	if !commit {
		e.mu.Unlock()
		return d, nil
	}
	if expected != "" && d.Revision != expected {
		e.mu.Unlock()
		return d, errReadRevision
	}
	if err := e.removeRowsLocked(id); err != nil {
		e.mu.Unlock()
		return d, errReadBusy
	}
	delete(e.history.stores, id)
	delete(e.history.failed, id)
	e.mu.Unlock()

	err = os.RemoveAll(s.dir)
	e.mu.Lock()
	e.historyChangedLocked()
	e.mu.Unlock()
	if err != nil {
		return d, errUnknown
	}
	return d, nil
}

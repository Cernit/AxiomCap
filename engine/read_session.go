package main

import "context"

type sessionLookup struct {
	SessionID string `json:"sessionId"`
	Source    string `json:"source"`
	Version   string `json:"version,omitempty"`
}

type sessionMark struct {
	ID    string `json:"id"`
	Label string `json:"label"`
	At    int64  `json:"atMs"`
}

// Public, bounded projection of session metadata. No file paths, internal
// recorder errors, edit handles or packet contents are included.
type sessionDetail struct {
	StreamCount    int  `json:"streamCount,omitempty"`
	StreamsLimited bool `json:"streamsLimited,omitempty"`
	sessionLookup
	InstanceID      string        `json:"instanceId"`
	Total           int           `json:"total"`
	Incomplete      bool          `json:"incomplete"`
	Moments         []sessionMark `json:"moments"`
	SnapshotMs      int64         `json:"snapshotMs,omitempty"`
	Evicted         *int          `json:"evicted,omitempty"`
	StoredCount     *int          `json:"storedCount,omitempty"`
	OverlayCount    *int          `json:"overlayCount,omitempty"`
	RecordingMissed *int          `json:"recordingMissed,omitempty"`
	BodyMisses      *int          `json:"bodyMisses,omitempty"`
	Started         int64         `json:"startedMs,omitempty"`
	Ended           int64         `json:"endedMs,omitempty"`
	Backend         string        `json:"backend,omitempty"`
	Title           string        `json:"title,omitempty"`
	Format          string        `json:"format,omitempty"`
	Bytes           int64         `json:"bytes,omitempty"`
	Limit           int64         `json:"limitBytes,omitempty"`
	BodyKiB         int           `json:"bodyKiB,omitempty"`
	StorageIssue    bool          `json:"storageIssue"`
}

func (c readClient) getSession(ctx context.Context, q sessionLookup) (sessionDetail, error) {
	if !c.visible(q.SessionID) {
		return sessionDetail{}, errReadMissing
	}
	if err := c.e.reads.acquire(ctx); err != nil {
		return sessionDetail{}, err
	}
	defer c.e.reads.release()
	out := sessionDetail{sessionLookup: q, InstanceID: c.e.reads.instance}
	var marks []moment
	if q.Source == workingSet {
		v := c.workingRows(q.SessionID, false)
		defer c.e.reads.releaseRows(v.rows)
		if !v.exists {
			return sessionDetail{}, errReadMissing
		}
		out.Version, out.Total, out.Evicted = v.version, len(v.rows), v.evicted
		out.Incomplete = v.evicted != nil && *v.evicted > 0
		marks = v.marks
	} else {
		r, err := c.openHistoryView(ctx, q.SessionID, q.Source, q.Version, "")
		if err != nil {
			return sessionDetail{}, err
		}
		defer r.close()
		v, m := r.coverage(), r.meta
		out.Version, out.Total, out.Incomplete, out.SnapshotMs = v.Version, v.Total, v.Incomplete, v.SnapshotMs
		out.RecordingMissed, out.BodyMisses = v.Missed, v.BodyMisses
		out.StoredCount, out.OverlayCount = v.StoredCount, v.OverlayCount
		out.StreamCount, out.StreamsLimited = v.StreamCount, v.StreamsLimited
		if q.Source == closedHistory && m.Ended != 0 {
			out.StoredCount = new(m.Count)
		}
		out.Started, out.Ended = m.Started, m.Ended
		out.Backend, out.Format, out.Title = clipMessage(m.Backend, 64), clipMessage(m.Source, 64), clipMessage(m.OfflineTitle, 256)
		out.Bytes, out.Limit, out.BodyKiB, out.StorageIssue = m.Bytes, m.Limit, m.BodyKiB, m.Issue != ""
		marks = m.Moments
		if err := r.check(ctx); err != nil {
			return sessionDetail{}, err
		}
	}
	if q.Version != "" && q.Version != out.Version {
		return sessionDetail{}, errReadRevision
	}
	out.Moments = make([]sessionMark, 0, min(maxMoments, len(marks)))
	for _, m := range marks {
		if len(out.Moments) == maxMoments || !validMomentLabel(m.Label) || !recordID.MatchString(m.ID) {
			out.Incomplete = true
			continue
		}
		out.Moments = append(out.Moments, sessionMark{m.ID, m.Label, m.At})
	}
	return out, ctx.Err()
}

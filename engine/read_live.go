package main

import (
	"context"
	"os"
	"path/filepath"
	"slices"
	"time"
)

// A checkpoint is a FIFO marker, not a flush or a pause. The writer publishes
// only offsets of complete writes. Its append-only slices can grow while a
// reader indexes their immutable prefixes, outside both capture and writer locks.
type liveFrame struct {
	id               string
	offset, revision int64
}

type liveChunk struct {
	name  string
	bytes int64
}

type recordingCheckpoint struct {
	file   os.FileInfo
	meta   recordingStatus
	size   int64
	frames []liveFrame
	chunks []liveChunk
}

// Only rows newer than their latest disk frame (e.g. a transfer in progress)
// need a reference to the immutable in-memory exchange. Negative positions
// address these rows and are never passed to file I/O or accepted from a client.
type liveSnapshot struct {
	streams                       map[string]streamPrefix
	streamsLimited                bool
	owner, session, root, version string
	writer                        *recorder
	file                          os.FileInfo
	meta                          recordingStatus
	index                         frameIndex
	rows                          []Exchange
	tails                         map[string]int64
	at                            int64
	expires                       time.Time
	timer                         *time.Timer
}

const maxLiveSnapshots = 3

func (s *readState) dropLiveLocked(remove func(*liveSnapshot) bool) {
	s.live = slices.DeleteFunc(s.live, func(v *liveSnapshot) bool {
		if !remove(v) {
			return false
		}
		v.timer.Stop()
		return true
	})
}

func (s *readState) touchLiveLocked(v *liveSnapshot) {
	s.dropLiveLocked(func(prev *liveSnapshot) bool {
		return prev == v || prev.writer.stopped.Load() || !time.Now().Before(prev.expires)
	})
	if len(s.live) >= maxLiveSnapshots {
		s.live[0].timer.Stop()
		s.live = slices.Delete(s.live, 0, 1)
	}
	v.expires = time.Now().Add(cursorTTL)
	if v.timer == nil {
		v.timer = time.AfterFunc(cursorTTL, func() {
			s.mu.Lock()
			defer s.mu.Unlock()
			s.dropLiveLocked(func(p *liveSnapshot) bool { return p == v && !time.Now().Before(p.expires) })
		})
	} else {
		v.timer.Reset(cursorTTL)
	}
	s.live = append(s.live, v)
}

func (c readClient) resumeLive(session, version, cursor string) (*liveSnapshot, error) {
	s := &c.e.reads
	s.mu.Lock()
	defer s.mu.Unlock()
	if version == "" && cursor != "" {
		for _, p := range s.cursors {
			if p.token == cursor && time.Now().Before(p.expires) {
				version = p.version
				break
			}
		}
		for _, a := range s.analyses {
			if a.token == cursor && a.clientID == c.clientID && time.Now().Before(a.expires) {
				version = a.Version
				break
			}
		}
	}
	for _, v := range s.live {
		if v.version == version && v.owner == c.clientID && v.session == session && v.root == c.root &&
			!v.writer.stopped.Load() && time.Now().Before(v.expires) {
			s.touchLiveLocked(v)
			return v, nil
		}
	}
	if cursor != "" {
		return nil, errReadCursor
	}
	return nil, errReadRevision
}

// Take the memory view and enqueue the checkpoint in one critical section.
// Never wait for the writer, read a file or run a filter while holding e.mu.
func (c readClient) startLive(ctx context.Context, session string, store recordStore) (*liveSnapshot, error) {
	e := c.e
	done := make(chan recordingCheckpoint, 1)
	e.mu.Lock()
	writer := e.recordings[session]
	if e.cfg.Mode != "debug" || e.session != session || writer == nil || writer.stopped.Load() || e.history.stores[session] != store {
		e.mu.Unlock()
		return nil, errReadMissing
	}
	streams, limited := writer.snapshotStreams()
	if !writer.checkpoint(done) {
		e.mu.Unlock()
		return nil, errReadBusy
	}
	marks := e.moments[session]
	at := time.Now().UnixMilli()
	rows := make([]Exchange, 0, len(e.order)+len(e.passive.detached))
	for _, id := range e.order {
		if x := e.rows[id]; x.Session == session {
			rows = append(rows, x)
		}
	}
	for _, x := range e.passive.detached {
		if x.Session == session {
			rows = append(rows, x)
		}
	}
	e.mu.Unlock()

	var cut recordingCheckpoint
	select {
	case <-ctx.Done():
		return nil, ctx.Err()
	case cut = <-done:
	}
	if cut.meta.ID != session {
		return nil, errReadDamaged
	}
	if cut.file == nil && cut.meta.Issue == "" {
		return nil, errReadDamaged
	}
	v := &liveSnapshot{streams: streams, streamsLimited: limited, owner: c.clientID, session: session, root: c.root, writer: writer, file: cut.file,
		meta: cut.meta, at: at, version: readDigest(c.clientID, session, uid()), tails: make(map[string]int64)}
	v.meta.Moments = marks
	n := cut.meta.Count + len(rows)
	v.index = frameIndex{order: make([]int64, 0, n), byID: make(map[string]int, n), size: cut.size, frames: len(cut.frames)}
	revisions := make([]int64, 0, n)
	for i, f := range cut.frames {
		if i%1024 == 0 && ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if j, ok := v.index.byID[f.id]; ok {
			v.index.order[j], revisions[j] = f.offset, f.revision
		} else {
			v.index.byID[f.id] = len(v.index.order)
			v.index.order = append(v.index.order, f.offset)
			revisions = append(revisions, f.revision)
		}
	}
	for _, chunk := range cut.chunks {
		v.tails[chunk.name] += chunk.bytes
	}
	for _, x := range rows {
		j, found := v.index.byID[x.ID]
		if found && x.changedAt != 0 && revisions[j] == x.changedAt && x.Scan != "pending" {
			continue
		}
		if found && v.index.order[j] < 0 {
			// A queued check can briefly have a second in-memory copy.
			// Keep the most recent revision, with one index position per ID.
			if x.changedAt > revisions[j] {
				v.rows[-1-v.index.order[j]] = x
				revisions[j] = x.changedAt
			}
			continue
		}
		v.rows = append(v.rows, x)
		pos := -int64(len(v.rows))
		if found {
			v.index.order[j], revisions[j] = pos, x.changedAt
		} else {
			v.index.byID[x.ID] = len(v.index.order)
			v.index.order = append(v.index.order, pos)
			revisions = append(revisions, x.changedAt)
		}
	}
	s := &c.e.reads
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if writer.stopped.Load() {
		return nil, errReadRevision
	}
	s.touchLiveLocked(v)
	return v, nil
}

func (c readClient) openHistoryView(ctx context.Context, session, source, version, cursor string) (*recordingView, error) {
	if source == closedHistory {
		return c.openRecording(ctx, session)
	}
	if source != liveHistory {
		return nil, errReadScope
	}
	store, err := openStore(c.root, session)
	if err != nil || !c.visible(session) {
		return nil, errReadMissing
	}
	var v *liveSnapshot
	if version != "" || cursor != "" {
		v, err = c.resumeLive(session, version, cursor)
	} else {
		v, err = c.startLive(ctx, session, store)
	}
	if err != nil {
		return nil, err
	}
	r := &recordingView{recordStore: store, stat: v.file, index: v.index, meta: v.meta, version: v.version, live: v}
	if v.file != nil {
		f, err := os.Open(filepath.Join(store.dir, "traffic"))
		if err != nil {
			return nil, errReadRevision
		}
		opened, err := f.Stat()
		if err != nil || !os.SameFile(opened, v.file) || opened.Size() < v.index.size {
			f.Close()
			return nil, errReadRevision
		}
		r.f = f
	}
	if err := r.check(ctx); err != nil {
		r.close()
		return nil, err
	}
	return r, nil
}

func (r *recordingView) frame(pos int64) (recordFrame, error) {
	if pos >= 0 {
		return readFrame(r.f, pos)
	}
	x := &r.live.rows[-1-pos]
	h := recordFrame{offset: pos, payload: min(maxFrame, x.weight()+1024)}
	copy(h.header[:], x.ID)
	return h, nil
}

func (r *recordingView) row(h recordFrame) (Exchange, error) {
	if h.offset < 0 {
		x := r.live.rows[-1-h.offset]
		r.live.applyStreams(&x)
		return x, nil
	}
	var x Exchange
	if r.readPart(r.f, h, false, &x) != nil || x.ID != string(h.header[:24]) || x.Session != filepath.Base(r.dir) {
		return Exchange{}, errReadDamaged
	}
	r.live.applyStreams(&x)
	return x, nil
}

func (r *recordingView) exchangeAt(pos int64) (Exchange, error) {
	h, err := r.frame(pos)
	if err != nil {
		return Exchange{}, errReadDamaged
	}
	return r.row(h)
}

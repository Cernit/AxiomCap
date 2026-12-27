package main

import "context"

// The recording frame limit plus the hot and not-yet-committed windows.
// This only applies to the local list, not the paired API or importers.
const maxSessionSelection = maxFrames + rowLimit + recordQueueRows

// Pin a selection by ID and revision. A committed frame never moves.
// Negative positions reference immutable copies of the hot summaries and
// messages. No capture locks are held during encoding or provider I/O.
func (s *listSource) exportPositions(ids []string, out *exportSource) (string, error) {
	revisions := make([]int64, len(ids))
	if out != nil {
		out.offsets = make([]int64, len(ids))
	}
	for i, id := range ids {
		pos, ok := s.byID[id]
		if !ok || !s.available(pos) {
			return "", errReadMissing
		}
		entry := s.slots[pos]
		revisions[i] = entry.Revision
		if entry.Revision == 0 {
			revisions[i] = -1 - entry.offset
		}
		if out != nil {
			offset := entry.offset
			if x := s.memory[id]; x != nil {
				offset = -1 - int64(len(out.rows))
				out.rows = append(out.rows, *x)
			}
			out.offsets[i] = offset
		}
	}
	return readDigest(s.session, ids, revisions), nil
}

func (c readClient) openSessionExport(ctx context.Context, q *exportRequest) (exportSource, error) {
	e := c.e
	e.browser.mu.Lock()
	defer e.browser.mu.Unlock()
	s, err := e.openList(ctx, c.root, q.Session)
	if err != nil {
		return exportSource{}, err
	}
	if s.live == nil || s.live.stopped.Load() {
		s.close()
		return exportSource{}, errReadClosing
	}
	source := exportSource{history: &recordingView{recordStore: s.recordStore, f: s.f}, sessionWriter: s.live}
	version, err := s.exportPositions(q.IDs, &source)
	if err != nil {
		s.close()
		return exportSource{}, err
	}
	q.Source, q.Version = "session", version
	return source, nil // renderExport now owns the descriptor
}

func (c readClient) checkSessionExport(ctx context.Context, q exportRequest, r *recorder) error {
	e := c.e
	e.browser.mu.Lock()
	defer e.browser.mu.Unlock()
	s, err := e.openList(ctx, c.root, q.Session)
	if err != nil {
		return err
	}
	defer s.close()
	if s.live != r || r.stopped.Load() {
		return errReadRevision
	}
	if version, err := s.exportPositions(q.IDs, nil); err != nil || version != q.Version {
		return errReadRevision
	}
	return nil
}

package main

import (
	"cmp"
	"os"
	"path/filepath"
	"slices"
	"sync"

	"dev.axiomcap/engine/internal/packets"
)

// A closed session stays editable without copying its traffic file into RAM.
// Only remember where an open session lives, plus edits not yet flushed. All
// maps are protected by Engine.mu. File I/O happens after unlocking.
type sessionHistory struct {
	// Prevent a concurrent directory listing from observing an import
	// before its final eviction check. Never take this while holding Engine.mu.
	publish  sync.Mutex
	stores   map[string]recordStore
	pending  map[string]*sessionChanges
	failed   map[string]error
	revision int64
}

type sessionChanges struct {
	rows  map[string]Exchange
	order []string
	done  chan struct{}
	err   error
}

func (e *Engine) bindHistoryLocked(s recordStore) {
	if e.history.stores == nil {
		e.history.stores = make(map[string]recordStore)
		e.history.pending = make(map[string]*sessionChanges)
		e.history.failed = make(map[string]error)
	}
	e.history.stores[filepath.Base(s.dir)] = s
}

func (e *Engine) historyChangedLocked() {
	e.rev++
	e.history.revision++
}

func (e *Engine) queueChangeLocked(x Exchange) {
	s, ok := e.history.stores[x.Session]
	if !ok || x.Ticket != "" || x.State == "发送中" {
		return
	}
	// The check worker reads the latest row (including annotations) just
	// before it writes. Never replace its final result with a pending copy.
	if x.Scan == "pending" && e.recordings[x.Session] != nil {
		return
	}
	q := e.history.pending[x.Session]
	if q == nil {
		delete(e.history.failed, x.Session)
		q = &sessionChanges{rows: make(map[string]Exchange), done: make(chan struct{})}
		e.history.pending[x.Session] = q
		go e.flushChanges(s, x.Session, q, e.recordings[x.Session])
	}
	if _, ok := q.rows[x.ID]; !ok {
		q.order = append(q.order, x.ID)
	}
	q.rows[x.ID] = x
}

func (e *Engine) flushChanges(s recordStore, session string, q *sessionChanges, live *recorder) {
	if live != nil {
		<-live.done
	}
	for {
		e.mu.Lock()
		if len(q.order) == 0 {
			delete(e.history.pending, session)
			if q.err != nil {
				e.history.failed[session] = q.err
			}
			e.historyChangedLocked()
			close(q.done)
			e.mu.Unlock()
			return
		}
		rows := make([]Exchange, 0, len(q.order))
		for _, id := range q.order {
			rows = append(rows, q.rows[id])
		}
		q.order = nil
		clear(q.rows)
		e.mu.Unlock()
		if err := s.update(rows, &e.recordingIndex); err != nil {
			q.err = err
		}
	}
}

// Called only from background operations. An edit made while stopping must
// follow the last network update, including any pending passive checks.
func (e *Engine) waitChanges(session string) error {
	e.mu.Lock()
	q := e.history.pending[session]
	err := e.history.failed[session]
	e.mu.Unlock()
	if q != nil {
		<-q.done
		return q.err
	}
	return err
}

// The last one-second metadata checkpoint may predate complete frames in
// an interrupted capture. Recount those frames before the first later edit.
// Never append across a torn frame or guess how many bytes a body used.
func (s recordStore) recoverForEdit(f *os.File, index frameIndex, m *recordingStatus) error {
	stat, err := f.Stat()
	if err != nil {
		return err
	}
	files, err := os.ReadDir(s.dir)
	if err != nil {
		return err
	}
	m.Bytes = index.size
	for _, entry := range files {
		if !validSideName(entry.Name()) && entry.Name() != packets.DataName && entry.Name() != packets.IndexName &&
			entry.Name() != packets.PayloadDataName && entry.Name() != packets.PayloadIndexName {
			continue
		}
		item, err := entry.Info()
		if err != nil {
			return err
		}
		m.Bytes += item.Size()
	}
	m.Count, m.Frames = len(index.order), index.frames
	m.Flagged, m.High, m.Unchecked = 0, 0, 0
	m.Replays, m.Modified, m.Blocked, m.Hits, m.Annotations = 0, 0, 0, 0, 0
	for _, pos := range index.order {
		i, err := s.readIndex(f, pos)
		if err != nil {
			return err
		}
		m.countChecks(i.checks(), 1)
	}
	if m.Ended == 0 {
		m.Ended = stat.ModTime().UnixMilli()
	}
	if m.Issue == "" {
		m.Issue = interruptedCapture
	}
	return nil
}

// Append only changed records. The existing ID order, evicted rows and body
// files are untouched. Look up previous counters only for IDs being replaced.
func (s recordStore) update(rows []Exchange, cache *recordIndexCache) error {
	m, err := s.metadata()
	if err != nil {
		return err
	}
	f, err := os.OpenFile(filepath.Join(s.dir, "traffic"), os.O_RDWR|os.O_APPEND, 0600)
	if err != nil {
		return err
	}
	defer f.Close()
	index, err := cache.snapshot(f)
	if err != nil || index.partial {
		return errRecording
	}
	if m.Ended == 0 || m.Frames != index.frames {
		if err := s.recoverForEdit(f, index, &m); err != nil {
			return err
		}
	}
	seen := make(map[string]diskChecks, len(rows))
	for _, x := range rows {
		if idx, ok := index.byID[x.ID]; ok {
			i, err := s.readIndex(f, index.order[idx])
			if err != nil {
				return err
			}
			seen[x.ID] = i.checks()
		}
	}
	w := recordWriter{recordStore: s, f: f, pos: index.size, seen: seen, meta: m}
	for n, x := range rows {
		if x.Session != m.ID {
			return errRecording
		}
		if err = w.appendRow(x); err != nil {
			w.meta.Missed += len(rows) - n
			w.meta.Issue = "会话更新未能完整保存，请检查存储上限和可用空间"
			break
		}
	}
	if syncErr := f.Sync(); syncErr != nil {
		return syncErr
	}
	if metaErr := s.writeMeta(w.meta); metaErr != nil {
		return metaErr
	}
	return err
}

func (s recordStore) exchange(f *os.File, off int64) (Exchange, error) {
	var x Exchange
	h, err := readFrame(f, off)
	if err != nil || s.readPart(f, h, false, &x) != nil || x.ID != string(h.header[:24]) || x.Session != filepath.Base(s.dir) {
		return Exchange{}, errRecording
	}
	return x, nil
}

// Restore just the recent working set for normal detail, replay and analysis.
// The paged reader can browse the complete history regardless of this limit.
func (e *Engine) openHistory(s recordStore) (any, error) {
	f, err := os.Open(filepath.Join(s.dir, "traffic"))
	if err != nil {
		return nil, errRecording
	}
	defer f.Close()
	index, err := e.recordingIndex.snapshot(f)
	order, partial := index.order, index.partial
	if err != nil {
		return nil, err
	}
	m, err := s.metadata()
	if err != nil {
		partial = true
		m = recordingStatus{ID: filepath.Base(s.dir)}
	}
	var rows []Exchange
	used := 0
	for n := len(order) - 1; n >= 0 && len(rows) < rowLimit; n-- {
		x, err := s.exchange(f, order[n])
		if err != nil {
			partial = true
			continue
		}
		used += x.weight()
		if used > byteLimit {
			break
		}
		rows = append(rows, x)
	}
	if len(rows) == 0 && (partial || m.Count != 0) {
		return nil, errRecording
	}
	slices.Reverse(rows)
	e.mu.Lock()
	defer e.mu.Unlock()
	e.bindHistoryLocked(s)
	for _, x := range rows {
		if _, exists := e.rows[x.ID]; !exists {
			e.putLocked(x)
		}
	}
	if len(m.Moments) > 0 && len(m.Moments) <= maxMoments {
		e.moments[m.ID] = m.Moments
	}
	return map[string]any{"Moments": m.Moments, "Count": len(order), "Partial": partial}, nil
}

// The restore command and the in-memory practice workspace already have
// bounded, trusted rows. External sessions instead feed the same writer
// incrementally and publish just their most recent working set.
func (e *Engine) importRows(root string, rows []Exchange, marks []moment, validate func() error) error {
	if len(rows) == 0 || len(marks) > maxMoments {
		return errRecording
	}
	var temp string
	if root != "" {
		var err error
		temp, err = stageDirectory(root)
		if err != nil {
			return err
		}
		defer os.RemoveAll(temp)
		if err := (recordStore{temp}).writeImport(rows, marks); err != nil {
			return err
		}
	}
	return e.publishImport(root, temp, rows[0].Session, rows, marks, validate)
}

func stageDirectory(root string) (string, error) {
	if !filepath.IsAbs(root) {
		return "", errRecording
	}
	if err := os.MkdirAll(root, 0700); err != nil {
		return "", err
	}
	return os.MkdirTemp(root, ".import-*")
}

// Recheck the approved evictions under the same lock as inserting rows.
// A failed staging write or a stale preview leaves history and memory untouched.
func (e *Engine) publishImport(root, temp, id string, rows []Exchange, marks []moment, validate func() error) (result error) {
	var s recordStore
	if root != "" {
		var err error
		s, err = openStore(root, id)
		if err != nil {
			return err
		}
		e.history.publish.Lock()
		defer e.history.publish.Unlock()
		if err := os.Rename(temp, s.dir); err != nil {
			return err
		}
		// Commit the final directory name (or rollback) after releasing e.mu
		// and before announcing success or allowing another history listing.
		defer func() {
			if syncImportPath(root) != nil {
				result = errUnknown
			}
		}()
	}
	e.mu.Lock()
	if validate != nil {
		if err := validate(); err != nil {
			e.mu.Unlock()
			if root != "" {
				if cleanup := os.RemoveAll(s.dir); cleanup != nil {
					// The session directory may now be visible even though no
					// rows were published. Preserve the uncertainty on retries.
					return errUnknown
				}
			}
			return err
		}
	}
	defer e.mu.Unlock()
	if root != "" {
		e.historyChangedLocked()
		e.bindHistoryLocked(s)
	}
	if len(marks) > 0 && len(e.moments[id]) == 0 && id != e.session {
		e.moments[id] = marks
	}
	for _, x := range rows {
		if _, found := e.rows[x.ID]; !found {
			e.putLocked(x)
		}
	}
	return nil
}

func (s recordStore) importWriter(session string) (*recordWriter, error) {
	f, err := os.OpenFile(filepath.Join(s.dir, "traffic"), os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
	if err != nil {
		return nil, err
	}
	return &recordWriter{recordStore: s, f: f, seen: make(map[string]diskChecks),
		meta: recordingStatus{ID: session, Limit: sessionFileLimit, BodyKiB: maxStoredBody >> 10}}, nil
}

func (w *recordWriter) appendImport(x Exchange) error {
	if x.Session != w.meta.ID {
		return errRecording
	}
	if w.meta.Count == 0 || x.At < w.meta.Started {
		w.meta.Started = x.At
		switch x.Source {
		case "离线明文", harSource, jsonSource:
			w.meta.OfflineTitle = cmp.Or(x.Host, x.IP, "未知目标")
		}
	}
	w.meta.Ended = max(w.meta.Ended, x.At+x.Duration+x.WaitMs)
	x.describeRecord()
	return w.appendRow(x)
}

func (w *recordWriter) finishImport(hosts int, marks []moment) error {
	if err := w.f.Sync(); err != nil {
		return err
	}
	w.meta.HostCount, w.meta.Moments = hosts, marks
	if err := w.writeMeta(w.meta); err != nil {
		return err
	}
	if err := syncImportPath(filepath.Join(w.dir, "info")); err != nil {
		return err
	}
	return syncImportPath(w.dir)
}

func (s recordStore) writeImport(rows []Exchange, marks []moment) error {
	w, err := s.importWriter(rows[0].Session)
	if err != nil {
		return err
	}
	defer w.f.Close()
	hosts := make(map[string]struct{})
	for _, x := range rows {
		if x.Host != "" {
			hosts[x.Host] = struct{}{}
		}
		if err := w.appendImport(x); err != nil {
			return err
		}
	}
	return w.finishImport(len(hosts), marks)
}

func syncImportPath(path string) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer f.Close()
	return f.Sync()
}

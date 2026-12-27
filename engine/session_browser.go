package main

import (
	"context"
	"os"
	"path/filepath"
	"slices"
	"sync"

	"dev.axiomcap/engine/internal/query"
)

// This is a local Android reader. It never populates the working set or
// makes a live file available through the closed-history API. The on-disk
// list fields are optional so old recordings remain readable.
type listFields struct {
	Serial   int64 `json:"serial,omitempty"`
	Duration int64 `json:"duration,omitempty"`
	Revision int64 `json:"-"` // Only meaningful to the active writer.
	HTTP     bool  `json:"http,omitempty"`
	Failure  bool  `json:"failure,omitempty"`
}

func listFieldsOf(x *Exchange) listFields {
	row := query.Row{Method: x.Method, Source: x.Source, State: x.State, Code: x.Code,
		GRPCStatus: x.GRPCStatus, Application: x.Application, DeliveredCode: x.DeliveredCode}
	if row.DeliveredCode == 0 && x.Delivered != nil {
		row.DeliveredCode = x.Delivered.Code
	}
	return listFields{x.firstSeen, x.Duration, x.changedAt, row.HTTP(), row.Outcome().IsFailure}
}

type listStamp struct {
	id               string
	offset, at, size int64
	listFields
}

// One writer. A reader can take a prefix in constant time: published
// entries never change. Pending references are shared with the existing
// bounded recording queue. When that queue drains no bodies stay here.
type listFeed struct {
	mu      sync.Mutex
	log     []listStamp
	pending map[string]*Exchange
}

func (p *listFeed) finish(x *Exchange, start int64, ok bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if ok {
		p.log = append(p.log, listStamp{x.ID, start, x.At, x.Size, listFieldsOf(x)})
	}
	if p.pending[x.ID] == x {
		delete(p.pending, x.ID)
	}
}

type sessionBrowser struct {
	mu   sync.Mutex
	book listBook
}

// Keep compact positions for one session and a few ordered result sets.
// The book has no descriptors, payloads, search terms or excerpts.
type listBook struct {
	dir, version       string
	logged, unreadable int
	slots              []listStamp
	byID               map[string]uint32
	views              []*listView
	// Last committed frame for an ID temporarily covered by a newer,
	// in-memory version. Only the current capture window needs this map.
	covered map[uint32]listStamp
	hot     map[uint32]int64
}

type listSource struct {
	*listBook
	recordStore
	f                    *os.File
	closed               *closedRecording
	live                 *recorder
	memory               map[string]*Exchange
	session              string
	revision, historyRev int64
}

func (s *listSource) close() {
	if s.f != nil {
		s.f.Close()
	}
}

func (s *listSource) check(ctx context.Context) error {
	if s.closed != nil {
		return s.closed.check(ctx)
	}
	return ctx.Err()
}

func (b *listBook) position(id string) uint32 {
	if p, ok := b.byID[id]; ok {
		return p
	}
	p := uint32(len(b.slots))
	b.byID[id] = p
	b.slots = append(b.slots, listStamp{id: id, offset: -1})
	return p
}

func (b *listBook) change(p uint32, stamp listStamp) {
	previous := b.slots[p]
	b.slots[p] = stamp
	// Moving an identical revision from the writer queue to its final
	// position changes the lookup, but no filter or sort criterion.
	if previous.Revision > 0 && stamp.Revision == previous.Revision && previous.offset < 0 && stamp.offset >= 0 {
		return
	}
	for _, v := range b.views {
		v.invalidate(p)
	}
}

// Only the transient window and newly appended frames are merged per
// refresh. Never rescan the whole traffic file on each capture event.
func (s *listSource) merge(log []listStamp, ids []string) {
	b := s.listBook
	for _, row := range log[b.logged:] {
		p := b.position(row.id)
		if row.Serial == 0 {
			row.Serial = b.slots[p].Serial
		}
		if _, ok := b.hot[p]; ok {
			b.covered[p] = row
		} else {
			b.change(p, row)
		}
	}
	b.logged = len(log)
	for p := range b.hot {
		id := b.slots[p].id
		if s.memory[id] != nil {
			continue
		}
		// A failed save must not leave a stale, seemingly readable row.
		b.change(p, b.covered[p])
		delete(b.covered, p)
		delete(b.hot, p)
	}
	for _, id := range ids {
		x := s.memory[id]
		p := b.position(id)
		prev, wasHot := b.hot[p]
		if wasHot && prev == x.changedAt && prev != 0 {
			continue
		}
		if !wasHot {
			b.covered[p] = b.slots[p]
		}
		meta := listFieldsOf(x)
		if stored := b.covered[p]; stored.offset >= 0 && (s.live == nil || meta.Serial == 0) {
			// Reopening a file allocates new engine revisions. Do not
			// change the tie-break order just because a row is resident.
			meta.Serial = stored.Serial
		} else if wasHot && meta.Serial == 0 {
			meta.Serial = b.slots[p].Serial
		}
		b.hot[p] = x.changedAt
		b.change(p, listStamp{id, -1, x.At, x.Size, meta})
	}
}

func (s *listSource) available(p uint32) bool {
	_, hot := s.hot[p]
	return hot || s.slots[p].offset >= 0
}

// Call with browser.mu held. The engine lock only covers copying hot
// references and taking the committed prefix, never I/O or filtering.
func (e *Engine) openList(ctx context.Context, root, id string) (*listSource, error) {
	store, err := openStore(root, id)
	if err != nil {
		return nil, errReadInvalid
	}
	s := &listSource{listBook: &e.browser.book, recordStore: store, session: id, memory: make(map[string]*Exchange)}
	var log []listStamp
	var ids []string
	e.mu.Lock()
	s.revision = e.rev
	s.historyRev = e.history.revision
	s.live = e.recordings[id]
	if s.live != nil && e.history.stores[id].dir != store.dir {
		e.mu.Unlock()
		return nil, errReadMissing
	}
	for _, key := range e.order {
		x := e.rows[key]
		if x.Session == id {
			s.memory[key] = &x
			ids = append(ids, key)
		}
	}
	if s.live != nil {
		// These immutable snapshots are already held by the bounded
		// check queue. Keep them visible until the writer takes over.
		for key, x := range e.passive.detached {
			if x.Session == id && s.memory[key] == nil {
				s.memory[key] = &x
				ids = append(ids, key)
			}
		}
		feed := &s.live.feed
		feed.mu.Lock()
		log = feed.log
		for key, x := range feed.pending {
			if s.memory[key] == nil {
				s.memory[key] = x
				ids = append(ids, key)
			}
		}
		feed.mu.Unlock()
	}
	e.mu.Unlock()
	version := "live"
	if s.live != nil {
		if len(log) > 0 {
			s.f, err = os.Open(filepath.Join(store.dir, "traffic"))
			if err != nil {
				return nil, errReadDamaged
			}
		}
	} else {
		r, err := e.localReader(root).openRecording(ctx, id)
		if err != nil {
			return nil, err
		}
		s.closed, s.f, version = r, r.f, r.version
	}
	b := s.listBook
	// If storage has failed, expired memory-only IDs could otherwise
	// accumulate for the entire remaining capture.
	if b.dir != store.dir || b.version != version || len(b.slots) > maxFrames+4096 {
		*b = listBook{dir: store.dir, version: version, byID: make(map[string]uint32),
			covered: make(map[uint32]listStamp), hot: make(map[uint32]int64)}
		if s.closed != nil {
			if err := s.indexClosed(ctx); err != nil {
				*b = listBook{}
				s.close()
				return nil, err
			}
		}
	}
	s.merge(log, ids)
	return s, nil
}

func (s *listSource) indexClosed(ctx context.Context) error {
	index := s.closed.index
	s.slots = make([]listStamp, 0, len(index.order))
	s.byID = make(map[string]uint32, len(index.order))
	if index.partial {
		s.unreadable++
	}
	for _, off := range index.order {
		if err := ctx.Err(); err != nil {
			return err
		}
		i, err := s.readIndex(s.f, off)
		if err != nil {
			s.unreadable++
			continue
		}
		if i.List == (listFields{}) {
			x, err := s.exchange(s.f, off)
			if err != nil {
				s.unreadable++
				continue
			}
			i.List = listFieldsOf(&x)
		}
		s.byID[i.ID] = uint32(len(s.slots))
		s.slots = append(s.slots, listStamp{i.ID, off, i.At, i.Size, i.List})
	}
	return nil
}

func (s *listSource) read(p uint32) (Exchange, error) {
	entry := s.slots[p]
	if x := s.memory[entry.id]; x != nil {
		value := *x
		value.firstSeen = entry.Serial
		return value, nil
	}
	if s.f == nil || entry.offset < 0 {
		return Exchange{}, errReadMissing
	}
	x, err := s.exchange(s.f, entry.offset)
	if err != nil || x.ID != entry.id || x.Session != s.session {
		return Exchange{}, errReadDamaged
	}
	x.firstSeen = entry.Serial
	x.changedAt = -1 - entry.offset
	return x, nil
}

func (s *listSource) lookup(id string) (Exchange, error) {
	p, ok := s.byID[id]
	if !ok {
		return Exchange{}, errReadMissing
	}
	return s.read(p)
}

func (s *listSource) detail(id string) (any, error) {
	x, err := s.lookup(id)
	if err != nil {
		return nil, err
	}
	x.describeHistory()
	if x.Application == "WebSocket" {
		x.Messages = slices.Clone(x.Messages)
		for i := range x.Messages {
			x.Messages[i].CloseInfo = x.Messages[i].closeInfo()
		}
	}
	return x.localDetail("view"), nil
}

package main

import (
	"context"
	"os"
	"path/filepath"
)

const (
	// One frame is at most 4 MiB. Even the largest row can make progress.
	historyReadBytes = 8 << 20
	historyReadRows  = 1024
)

type closedRecording struct {
	recordStore
	f       *os.File
	stat    os.FileInfo
	index   frameIndex
	meta    recordingStatus
	version string
}

func (c readClient) checkClosed(session string) error {
	e := c.e
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.cfg.Mode == "debug" && e.session == session {
		return errReadActive
	}
	if e.recordings[session] != nil || e.history.pending[session] != nil {
		return errReadClosing
	}
	return nil
}

func (c readClient) openRecording(ctx context.Context, session string) (*closedRecording, error) {
	store, err := openStore(c.root, session)
	if err != nil {
		return nil, errReadMissing
	}
	if err := c.checkClosed(session); err != nil {
		return nil, err
	}
	c.e.history.publish.Lock()
	f, err := os.Open(filepath.Join(store.dir, "traffic"))
	c.e.history.publish.Unlock()
	if err != nil {
		return nil, errReadMissing
	}
	stat, err := f.Stat()
	if err != nil {
		f.Close()
		return nil, errReadDamaged
	}
	index, err := c.e.recordingIndex.snapshotAt(ctx, f, stat)
	if err != nil {
		f.Close()
		return nil, err
	}
	m, err := store.metadata()
	if err != nil {
		m = recordingStatus{}
	}
	version := readDigest(c.e.reads.instance, session, index.version,
		m.Ended, m.Count, m.Frames, m.Missed, m.BodyMisses, m.Issue)
	return &closedRecording{store, f, stat, index, m, version}, nil
}

// An edit appends a replacement frame and a deletion can unlink an open
// file. Never publish a response from two different versions of the store.
func (r *closedRecording) check(ctx context.Context) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if stat, err := os.Stat(r.f.Name()); err != nil || !sameRecording(stat, r.stat) {
		return errReadRevision
	}
	return nil
}

// Empty structs record presence without decoding message contents. A
// delivered message can carry a status even when DeliveredCode is absent.
type storedRecordFacts struct {
	recordFacts
	WaitMs                              int64
	Request, Response, Sent, Simulation *struct{}
	Delivered                           *struct{ Code int }
}

func (r *closedRecording) facts(h recordFrame, session string) (storedRecordFacts, error) {
	var x storedRecordFacts
	if r.readPart(r.f, h, false, &x) != nil || x.ID != string(h.header[:24]) || x.Session != session {
		return storedRecordFacts{}, errReadDamaged
	}
	if x.DeliveredCode <= 0 && x.Delivered != nil {
		x.DeliveredCode = x.Delivered.Code
	}
	return x, nil
}

func (c readClient) historyDetail(ctx context.Context, q recordLookup) (recordDetail, error) {
	if err := c.e.reads.acquire(ctx); err != nil {
		return recordDetail{}, err
	}
	defer c.e.reads.release()
	r, err := c.openRecording(ctx, q.Ref.SessionID)
	if err != nil {
		return recordDetail{}, err
	}
	defer r.f.Close()
	pos, err := r.index.locate(q.Ref.RecordID)
	if err != nil {
		return recordDetail{}, errReadMissing
	}
	if q.Version != "" && q.Version != r.version {
		return recordDetail{}, errReadRevision
	}
	h, err := readFrame(r.f, pos)
	if err != nil {
		return recordDetail{}, errReadDamaged
	}
	x, err := r.facts(h, q.Ref.SessionID)
	if err != nil || x.ID != q.Ref.RecordID {
		return recordDetail{}, errReadDamaged
	}
	if err := r.check(ctx); err != nil {
		return recordDetail{}, err
	}
	return recordDetail{
		recordSummary: x.summary(c.e.reads.instance), Source: closedHistory, Version: r.version,
		WaitMs: x.WaitMs, Simulated: x.Simulation != nil,
		HasRequest: x.Request != nil, HasResponse: x.Response != nil, HasSent: x.Sent != nil, HasDelivered: x.Delivered != nil,
	}, nil
}

func (c readClient) historyPage(ctx context.Context, q recordsQuery) (recordsPage, error) {
	state := &c.e.reads
	if err := state.acquire(ctx); err != nil {
		return recordsPage{}, err
	}
	defer state.release()
	r, err := c.openRecording(ctx, q.SessionID)
	if err != nil {
		return recordsPage{}, err
	}
	defer r.f.Close()
	total := len(r.index.order)
	entry := c.e.recordingIndex.historyScan(c.pageKey(q, r.version), total, q.Cursor != "")
	if entry == nil {
		return recordsPage{}, errReadCursor
	}
	start, err := state.resume(q.Cursor, entry.id)
	if err != nil {
		return recordsPage{}, err
	}
	if !entry.mu.TryLock() {
		return recordsPage{}, errReadBusy
	}
	defer entry.mu.Unlock()
	// Only commit the new prefix after checking cancellation and the file
	// version. The backing array is append-only while this scan is locked.
	scan := entry.scanProgress
	if start > len(scan.hits) {
		return recordsPage{}, errReadCursor
	}
	page := recordsPage{pageInfo: pageInfo{Version: r.version, Total: total}, Source: closedHistory,
		Items: make([]recordSummary, 0, q.size())}
	m := r.meta
	if m.Ended != 0 {
		page.Missed, page.BodyMisses = new(m.Missed), new(m.BodyMisses)
	}
	page.Incomplete = r.index.partial || m.Ended == 0 || m.Frames != r.index.frames || m.Count != total ||
		m.Issue != "" || m.Missed != 0 || m.BodyMisses != 0

	// The legacy disk index has a delivery-first code and no gRPC status.
	// Walk newest observations first, like recordPage. Resume after the last
	// checked frame even when this entire budget produces no matches.
	left := historyReadBytes
	for n := 0; n < historyReadRows && len(page.Items) < q.size(); n++ {
		if err := ctx.Err(); err != nil {
			return recordsPage{}, err
		}
		next := start + len(page.Items)
		cached := next < len(scan.hits)
		i := total - 1 - scan.scanned
		if cached {
			i = int(scan.hits[next])
		} else if i < 0 {
			break
		}
		h, err := readFrame(r.f, r.index.order[i])
		if err == nil && h.payload > left {
			break
		}
		var row storedRecordFacts
		if err == nil {
			left -= h.payload
			row, err = r.facts(h, q.SessionID)
		}
		if !cached {
			scan.scanned++
		}
		if err != nil {
			if cached {
				return recordsPage{}, errReadDamaged
			}
			scan.unreadable++
			continue
		}
		item := row.summary(state.instance)
		if !cached && item.IsFailure == nil {
			scan.unknownFailures++
		}
		if q.Filter.matches(item) {
			if !cached {
				scan.hits = append(scan.hits, uint32(i))
			}
			page.Items = append(page.Items, item)
		} else if cached {
			return recordsPage{}, errReadRevision
		}
	}
	if err := r.check(ctx); err != nil {
		return recordsPage{}, err
	}
	entry.scanProgress = scan
	page.Matched, page.Scanned, page.Unreadable = len(scan.hits), scan.scanned, scan.unreadable
	page.ScanComplete = scan.scanned == total && !r.index.partial && scan.unreadable == 0
	page.UnknownFailures = scan.unknownFailures
	page.Incomplete = page.Incomplete || scan.unreadable != 0 || q.Filter.IsFailure != nil && page.UnknownFailures > 0
	if next := start + len(page.Items); next < page.Matched || scan.scanned < total {
		page.Next = state.next(entry.id, next)
	}
	return page, nil
}

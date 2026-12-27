package main

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"slices"

	"dev.axiomcap/engine/internal/query"
)

const (
	// One frame is at most 4 MiB. Even the largest row can make progress.
	historyReadBytes = 8 << 20
	historyReadRows  = 1024
)

type recordingView struct {
	recordStore
	f       *os.File
	stat    os.FileInfo
	index   frameIndex
	meta    recordingStatus
	version string
	live    *liveSnapshot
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

func (c readClient) openRecording(ctx context.Context, session string) (*recordingView, error) {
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
	return &recordingView{recordStore: store, f: f, stat: stat, index: index, meta: m, version: version}, nil
}

func (r *recordingView) close() {
	if r.f != nil {
		r.f.Close()
	}
}

// An edit appends a replacement frame and a deletion can unlink an open
// file. Never publish a response from two different versions of the store.
func (r *recordingView) check(ctx context.Context) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	if r.live != nil {
		if r.live.writer.stopped.Load() {
			return errReadRevision
		}
		// The device failed to create its archive. The pinned in-memory
		// records remain useful, but coverage must always indicate the gap.
		if r.f == nil {
			return nil
		}
		stat, err := os.Stat(r.f.Name())
		if err != nil || !os.SameFile(stat, r.stat) || stat.Size() < r.index.size {
			return errReadRevision
		}
		return nil
	}
	stat, err := os.Stat(r.f.Name())
	if err != nil || !sameRecording(stat, r.stat) {
		return errReadRevision
	}
	return nil
}

// Project sizes and presence without decoding message contents. A
// delivered message can carry a status even when DeliveredCode is absent.
type storedRecordFacts struct {
	PreparationMs, UpstreamMs int64
	ReadOnly                  bool
	recordFacts
	Hits              []Hit
	Ticket, Note      string
	ScriptRuns        []scriptRun
	Findings          []struct{}
	Request, Response *struct{ Size int64 }
	Sent, Simulation  *struct{}
	Delivered         *struct{ Code int }
}

func (r *recordingView) facts(h recordFrame, session string, plan recordPlan) (storedRecordFacts, error) {
	if h.offset < 0 {
		row := r.live.rows[-1-h.offset]
		r.live.applyStreams(&row)
		x := storedRecordFacts{recordFacts: row.queryFacts(), PreparationMs: row.PreparationMs, UpstreamMs: row.UpstreamMs, ReadOnly: row.ReadOnly}
		if row.Request != nil {
			x.Request = &struct{ Size int64 }{row.Request.Size}
		}
		if row.Response != nil {
			x.Response = &struct{ Size int64 }{row.Response.Size}
		}
		if row.Sent != nil {
			x.Sent = &struct{}{}
		}
		if row.Delivered != nil {
			x.Delivered = &struct{ Code int }{row.Delivered.Code}
		}
		return x, nil
	}
	var x storedRecordFacts
	raw, err := readFramePart(r.f, h, false)
	if err != nil || json.Unmarshal(raw, &x) != nil || x.ID != string(h.header[:24]) || x.Session != session {
		return storedRecordFacts{}, errReadDamaged
	}
	// Older frames may lack derived HTTP fields. Reuse the CRC-checked
	// payload for the same derivation as opening a recording. No second
	// disk read and no body decoding for status-only or cached pages.
	if plan.needsOrigin && x.Origin == "" && x.Method != "" && x.Request != nil ||
		plan.needsMIME && x.ResponseType == "" && (x.Response != nil || x.Delivered != nil) {
		var old Exchange
		if json.Unmarshal(raw, &old) != nil {
			return storedRecordFacts{}, errReadDamaged
		}
		old.describeHistory()
		x.Origin, x.HasParameters, x.ResponseType = old.Origin, old.HasParameters, old.ResponseType
	}
	if r.live != nil && x.State == "传输中" {
		if stream, ok := r.live.streams[x.ID+".res"]; ok {
			x.Size, x.Partial = stream.received, true
		}
	}
	x.Breakpoint = hasBreakpoint(x.Hits)
	x.Pending, x.Simulated = x.Ticket != "", x.Simulation != nil
	x.FindingCount, x.Skipped = len(x.Findings), skippedAction(x.Note, x.ScriptRuns)
	x.LargeBody = x.Request != nil && x.Request.Size > bodyLimit || x.Response != nil && x.Response.Size > bodyLimit
	if x.DeliveredCode <= 0 && x.Delivered != nil {
		x.DeliveredCode = x.Delivered.Code
	}
	return x, nil
}

func (c readClient) historyDetail(ctx context.Context, q detailRequest) (recordDetail, error) {
	if err := c.e.reads.acquire(ctx); err != nil {
		return recordDetail{}, err
	}
	defer c.e.reads.release()
	r, err := c.openHistoryView(ctx, q.Ref.SessionID, q.Source, q.Version, "")
	if err != nil {
		return recordDetail{}, err
	}
	defer r.close()
	pos, err := r.index.locate(q.Ref.RecordID)
	if err != nil {
		return recordDetail{}, errReadMissing
	}
	if q.Version != "" && q.Version != r.version {
		return recordDetail{}, errReadRevision
	}
	h, err := r.frame(pos)
	if err != nil {
		return recordDetail{}, errReadDamaged
	}
	x, err := r.facts(h, q.Ref.SessionID, recordPlan{})
	if err != nil || x.ID != q.Ref.RecordID {
		return recordDetail{}, errReadDamaged
	}
	if err := r.check(ctx); err != nil {
		return recordDetail{}, err
	}
	detail := recordDetail{
		recordSummary: x.summary(c.e.reads.instance), Source: q.Source, Version: r.version,
		WaitMs: x.WaitMs, Simulated: x.Simulated,
		HasRequest: x.Request != nil, HasResponse: x.Response != nil, HasSent: x.Sent != nil, HasDelivered: x.Delivered != nil,
	}
	if q.IncludeContext {
		detail.describe(x.recordFacts, x.PreparationMs, x.UpstreamMs, x.ReadOnly)
	}
	if !c.local {
		reason := "closed_history"
		if r.live != nil {
			reason = "live_history"
		}
		detail.PendingUnavailable, detail.ReplayUnavailable = reason, reason
	}
	detail.Annotation = &annotationView{x.Highlight, x.Comment}
	return detail, nil
}

// Full-text evaluation reads the stored preview only, never the separately
// stored suffix. Cached hits need only the summary projection.
func (r *recordingView) candidate(h recordFrame, session string, plan recordPlan, cached bool) (recordFacts, func(*query.TextQuery) bool, error) {
	if cached {
		plan = recordPlan{}
	}
	if !plan.searches() {
		row, err := r.facts(h, session, plan)
		return row.recordFacts, nil, err
	}
	x, err := r.row(h)
	if err != nil || x.Session != session {
		return recordFacts{}, nil, errReadDamaged
	}
	if plan.needsOrigin || plan.needsMIME {
		x.describeHistory()
	}
	return x.queryFacts(), func(t *query.TextQuery) bool { return plan.find(x, t) }, nil
}

func (c readClient) historyPage(ctx context.Context, q listRequest, plan recordPlan) (recordsPage, error) {
	state := &c.e.reads
	if err := state.acquire(ctx); err != nil {
		return recordsPage{}, err
	}
	defer state.release()
	r, err := c.openHistoryView(ctx, q.SessionID, q.Source, q.Version, q.Cursor)
	if err != nil {
		return recordsPage{}, err
	}
	defer r.close()
	if q.Version != "" && q.Version != r.version {
		return recordsPage{}, errReadRevision
	}
	total := len(r.index.order)
	ordered := orderedHistory(q.Filter)
	entry := c.e.recordingIndex.historyScan(c.listKey(q, r.version), total, q.Cursor != "", ordered)
	if entry == nil {
		return recordsPage{}, errReadCursor
	}
	start, err := state.resume(q.Cursor, entry.id)
	if err != nil {
		return recordsPage{}, err
	}
	// Web, CLI and MCP share the same computer identity and hence the same
	// scan for identical filters. Serialize its bounded prefix updates. The
	// disk slots above already cap readers and no capture lock is held.
	entry.mu.Lock()
	defer entry.mu.Unlock()
	// Only commit the new prefix after checking cancellation and the file
	// version. The backing array is append-only while this scan is locked.
	scan := entry.scanProgress
	if start > len(scan.hits) {
		return recordsPage{}, errReadCursor
	}
	page := recordsPage{recordCoverage: r.coverage(), Items: make([]recordSummary, 0, q.size())}
	// Preserve the streaming traversal for legacy v1 requests.
	// Global ordering must finish the bounded scan before emitting any
	// item. A later frame may precede every hit seen so far.
	left := historyReadBytes
	for n := 0; n < historyReadRows && len(page.Items) < q.size(); n++ {
		if err := ctx.Err(); err != nil {
			return recordsPage{}, err
		}
		next := start + len(page.Items)
		cached := (!ordered || scan.scanned == total) && next < len(scan.hits)
		i := total - 1 - scan.scanned
		if cached {
			if scan.keys != nil {
				// Sorting a private copy keeps earlier progress resumable if
				// this final step is canceled or a cached read fails.
				scan.hits = slices.Clone(scan.hits)
				q.Filter.Sort(scan.hits, scan.keys)
				scan.keys = nil
			}
			i = int(scan.hits[next])
		} else if i < 0 {
			break
		}
		h, err := r.frame(r.index.order[i])
		if err == nil && h.payload > left {
			break
		}
		var row recordFacts
		var search func(*query.TextQuery) bool
		if err == nil {
			left -= h.payload
			row, search, err = r.candidate(h, q.SessionID, plan, cached)
		}
		if cached {
			if err != nil {
				return recordsPage{}, errReadDamaged
			}
			page.Items = append(page.Items, q.summary(row, state.instance))
			continue
		}
		scan.scanned++
		if err != nil {
			scan.unreadable++
			continue
		}
		facts := (*query.Row)(&row)
		outcome := facts.Outcome()
		if !outcome.Known {
			scan.unknownFailures++
		}
		if row.Partial {
			scan.partial++
		}
		if !plan.Match(facts, outcome, search) {
			continue
		}
		scan.hits = append(scan.hits, uint32(i))
		if ordered {
			if scan.keys == nil {
				scan.keys = make([]query.Key, total)
			}
			scan.keys[i] = q.Filter.Key(facts)
		} else {
			page.Items = append(page.Items, q.summary(row, state.instance))
		}
	}
	if err := r.check(ctx); err != nil {
		return recordsPage{}, err
	}
	entry.scanProgress = scan
	page.Matched, page.Scanned, page.Unreadable = len(scan.hits), scan.scanned, scan.unreadable
	page.ScanComplete = scan.scanned == total && !r.index.partial && scan.unreadable == 0
	page.UnknownFailures, page.PartialRecords = scan.unknownFailures, scan.partial
	page.Incomplete = page.Incomplete || scan.unreadable != 0 || q.Filter.NeedsOutcome() && page.UnknownFailures > 0 ||
		plan.searches() && page.PartialRecords > 0
	if next := start + len(page.Items); next < page.Matched || scan.scanned < total {
		page.Next = state.nextVersion(entry.id, next, r.version)
	}
	return page, nil
}

func (r *recordingView) coverage() recordCoverage {
	total := len(r.index.order)
	page := recordCoverage{pageInfo: pageInfo{Version: r.version, Total: total}, Source: closedHistory}
	m := r.meta
	if r.live != nil {
		page.Source, page.SnapshotMs = liveHistory, r.live.at
		page.StreamCount, page.StreamsLimited = len(r.live.streams), r.live.streamsLimited
		page.StoredCount, page.OverlayCount = new(m.Count), new(len(r.live.rows))
		page.Missed, page.BodyMisses = new(m.Missed), new(m.BodyMisses)
		page.Incomplete = r.live.streamsLimited || m.Frames != r.index.frames || m.Issue != "" || m.Missed != 0 || m.BodyMisses != 0
		return page
	}
	if m.Ended != 0 {
		page.Missed, page.BodyMisses = new(m.Missed), new(m.BodyMisses)
	}
	page.Incomplete = r.index.partial || m.Ended == 0 || m.Frames != r.index.frames || m.Count != total ||
		m.Issue != "" || m.Missed != 0 || m.BodyMisses != 0

	return page
}

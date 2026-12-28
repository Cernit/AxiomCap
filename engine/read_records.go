package main

import (
	"context"
	"strings"

	"dev.axiomcap/engine/internal/query"
	"golang.org/x/net/http/httpguts"
)

type recordRef struct {
	InstanceID string `json:"instanceId"`
	SessionID  string `json:"sessionId"`
	RecordID   string `json:"recordId"`
}

type recordFilter = query.Filter

type recordsQuery struct {
	pageRequest
	SessionID string       `json:"sessionId"`
	Source    string       `json:"source"`
	Filter    recordFilter `json:"filter"`
}

func (c readClient) pageKey(q recordsQuery, version string) string {
	return readDigest(c.clientID, c.root, q.SessionID, q.Source, q.Filter, version, q.size())
}

// List-only projection options do not change the matched population.
type listRequest struct {
	recordsQuery
	Version        string `json:"version,omitempty"`
	IncludeContext bool   `json:"includeContext,omitempty"`
}

func (c readClient) listKey(q listRequest, version string) string {
	return readDigest(c.pageKey(q.recordsQuery, version), q.IncludeContext)
}

// Keep the default summary small. The optional display data is bounded
// independently of message size and never carries URL query parameters.
type recordContext struct {
	// The additional protocol and timing data are requested on a single
	// detail, leaving the list projection small even for a page of 80.
	Transport        string       `json:"transport,omitempty"`
	ALPN             string       `json:"alpn,omitempty"`
	UpstreamProtocol string       `json:"upstreamProtocol,omitempty"`
	Connection       string       `json:"connectionId,omitempty"`
	StreamID         string       `json:"streamId,omitempty"`
	CaptureSource    string       `json:"captureSource,omitempty"`
	ResponseType     string       `json:"responseType,omitempty"`
	TLSReason        string       `json:"tlsReason,omitempty"`
	RuleName         string       `json:"ruleName,omitempty"`
	RequestAction    string       `json:"requestAction,omitempty"`
	ResponseAction   string       `json:"responseAction,omitempty"`
	Messages         int          `json:"messageCount,omitempty"`
	Findings         int          `json:"findingCount,omitempty"`
	Timing           *phaseTiming `json:"timing,omitempty"`
	App              string       `json:"app,omitempty"`
	Host             string       `json:"host,omitempty"`
	IP               string       `json:"ip,omitempty"`
	Port             int          `json:"port,omitempty"`
	Path             string       `json:"path,omitempty"`
	Protocol         string       `json:"protocol,omitempty"`
	Application      string       `json:"application,omitempty"`
	State            string       `json:"state,omitempty"`
	Size             int64        `json:"size"`
	Parent           string       `json:"parentId,omitempty"`
	Truncated        bool         `json:"truncated,omitempty"`
}

type phaseTiming struct {
	Preparation int64 `json:"preparationMs"`
	Upstream    int64 `json:"upstreamMs"`
	Transfer    int64 `json:"transferMs"`
}

// Match RequestTiming on the phone. Missing phase measurements, in-flight
// breakpoints and incomplete observer responses have no timing breakdown.
func (d *recordDetail) describe(x recordFacts, prep, upstream int64, readOnly bool) {
	v := x.context()
	d.Context = v
	field := func(s string, limit int) string {
		value := clipMessage(s, limit)
		v.Truncated = v.Truncated || value != s
		return value
	}
	v.Transport, v.ALPN, v.UpstreamProtocol = field(x.Transport, 64), field(x.ALPN, 64), field(x.UpstreamProtocol, 64)
	v.Connection, v.StreamID = field(x.Connection, 128), field(x.StreamID, 64)
	v.CaptureSource, v.ResponseType, v.TLSReason = field(x.Source, 96), field(x.ResponseType, 256), field(x.TLSReason, 256)
	v.RuleName, v.RequestAction, v.ResponseAction = field(x.RuleName, 256), field(x.RequestAction, 96), field(x.ResponseAction, 96)
	v.Messages, v.Findings = x.MessageCount, x.FindingCount
	if d.DurationMs == nil || x.Pending || readOnly && x.Source != jsonSource && x.Code == 0 {
		return
	}
	total := *d.DurationMs
	prep = min(total, max(0, prep))
	upstream = min(total-prep, max(0, upstream))
	if prep+upstream > 0 {
		v.Timing = &phaseTiming{prep, upstream, total - prep - upstream}
	}
}

func (x recordFacts) context() *recordContext {
	var clipped bool
	field := func(s string, n int) string {
		v := clipMessage(s, n)
		clipped = clipped || v != s
		return v
	}
	path, _, _ := strings.Cut(x.Path, "?")
	return &recordContext{App: field(x.App, 256), Host: field(x.Host, 256), IP: field(x.IP, 64), Port: x.Port, Path: field(path, 512),
		Protocol: field(x.Protocol, 64), Application: field(x.Application, 64), State: field(x.State, 128), Size: x.Size, Parent: field(x.Parent, 32), Truncated: clipped}
}

func (q listRequest) summary(x recordFacts, instance string) recordSummary {
	out := x.summary(instance)
	if q.IncludeContext {
		out.Context = x.context()
	}
	return out
}

type recordSummary struct {
	Context      *recordContext `json:"context,omitempty"`
	Revision     string         `json:"revision,omitempty"`
	Ref          recordRef      `json:"ref"`
	AtMs         int64          `json:"atMs"`
	Method       string         `json:"method,omitempty"`
	UpstreamCode int            `json:"upstreamCode,omitempty"`
	ClientCode   int            `json:"clientCode,omitempty"`
	GRPCStatus   *int           `json:"grpcStatus"`
	IsFailure    *bool          `json:"isFailure"`
	DurationMs   *int64         `json:"durationMs"`
	Partial      bool           `json:"partial"`
}

type recordsPage struct {
	recordCoverage
	Items []recordSummary `json:"items"`
}

type recordCoverage struct {
	StreamCount    int  `json:"streamCount,omitempty"`
	StreamsLimited bool `json:"streamsLimited,omitempty"`
	pageInfo
	Source          string `json:"source"`
	Matched         int    `json:"matched"`
	Scanned         int    `json:"scanned"`
	ScanComplete    bool   `json:"scanComplete"`
	Evicted         *int   `json:"evicted,omitempty"`
	Missed          *int   `json:"recordingMissed,omitempty"`
	BodyMisses      *int   `json:"bodyMisses,omitempty"`
	Incomplete      bool   `json:"incomplete"`
	Unreadable      int    `json:"unreadable"`
	UnknownFailures int    `json:"unknownFailures"`
	PartialRecords  int    `json:"partialRecords"`
	SnapshotMs      int64  `json:"snapshotMs,omitempty"`
	StoredCount     *int   `json:"storedCount,omitempty"`
	OverlayCount    *int   `json:"overlayCount,omitempty"`
}

type recordLookup struct {
	Ref     recordRef `json:"ref"`
	Source  string    `json:"source"`
	Version string    `json:"version,omitempty"`
}

type detailRequest struct {
	recordLookup
	IncludeContext bool `json:"includeContext,omitempty"`
}

type recordDetail struct {
	PendingUnavailable string          `json:"pendingUnavailable,omitempty"`
	ReplayUnavailable  string          `json:"replayUnavailable,omitempty"`
	Pending            *pendingView    `json:"pending,omitempty"`
	ReplayVariants     []string        `json:"replayVariants,omitempty"`
	Annotation         *annotationView `json:"annotation,omitempty"`
	recordSummary
	Source       string `json:"source"`
	Version      string `json:"version"`
	WaitMs       int64  `json:"waitMs"`
	Simulated    bool   `json:"simulated"`
	HasRequest   bool   `json:"hasRequest"`
	HasResponse  bool   `json:"hasResponse"`
	HasSent      bool   `json:"hasSent"`
	HasDelivered bool   `json:"hasDelivered"`
}

// History decodes the same projection without materializing message bodies.
type recordFacts query.Row

func (x *Exchange) queryFacts() recordFacts {
	var row query.Row
	x.fillQueryRow(&row)
	return recordFacts(row)
}

// Fill the reader's own slot directly. This keeps the capture lock from
// covering another copy of the exchange and the full projected row.
func (x *Exchange) fillQueryRow(row *query.Row) {
	delivered := x.DeliveredCode
	if delivered <= 0 && x.Delivered != nil {
		delivered = x.Delivered.Code
	}
	*row = query.Row{
		ID: x.ID, Session: x.Session, Method: x.Method, State: x.State, Application: x.Application,
		GRPCStatus: x.GRPCStatus, Source: x.Source, Code: x.Code, DeliveredCode: delivered,
		At: x.At, Duration: x.Duration, TimingMissing: x.TimingMissing, Partial: x.Partial,
		Parent: x.Parent, App: x.App, IP: x.IP, Host: x.Host, Protocol: x.Protocol, Path: x.Path,
		RuleName: x.RuleName, RequestAction: x.RequestAction, ResponseAction: x.ResponseAction,
		Connection: x.Connection, Transport: x.Transport, ALPN: x.ALPN, UpstreamProtocol: x.UpstreamProtocol,
		StreamID: x.StreamID, Comment: x.Comment, Highlight: x.Highlight, ResponseType: x.ResponseType,
		Origin: x.Origin, Size: x.Size, CanReplay: x.CanReplay, HasParameters: x.HasParameters,
		Breakpoint: hasBreakpoint(x.Hits), Port: x.Port, TLSReason: x.TLSReason, WaitMs: x.WaitMs,
		Pending: x.Ticket != "", Simulated: x.Simulation != nil, MessageCount: x.MessageCount,
		FindingCount: len(x.Findings), Skipped: skippedAction(x.Note, x.ScriptRuns),
		LargeBody: x.hasLargeBody(),
	}
}

func skippedAction(note string, runs []scriptRun) bool {
	if strings.Contains(note, "跳过") {
		return true
	}
	for _, run := range runs {
		if strings.Contains(run.Result, "跳过") {
			return true
		}
	}
	return false
}

func hasBreakpoint(hits []Hit) bool {
	for _, hit := range hits {
		if hit.Action == "request" || hit.Action == "response" {
			return true
		}
	}
	return false
}

func publicMethod(method string) bool {
	return len(method) <= 64 && httpguts.ValidHeaderFieldName(method)
}

func (x recordFacts) summary(instance string) recordSummary {
	row := (*query.Row)(&x)
	outcome := row.Outcome()
	r := recordSummary{Ref: recordRef{instance, x.Session, x.ID}, AtMs: x.At, Partial: x.Partial,
		UpstreamCode: max(0, x.Code), ClientCode: max(0, row.ClientCode())}
	if outcome.HasGRPCStatus {
		r.GRPCStatus = new(outcome.GRPCStatus)
	}
	if outcome.Known {
		r.IsFailure = new(outcome.IsFailure)
	}
	if publicMethod(x.Method) {
		r.Method = x.Method
	}
	if !x.TimingMissing && x.Source != "离线明文" && x.Duration >= 0 {
		r.DurationMs = new(x.Duration)
	}
	return r
}

func (c readClient) listRecords(ctx context.Context, q recordsQuery) (recordsPage, error) {
	return c.listPage(ctx, listRequest{recordsQuery: q})
}

func (c readClient) listPage(ctx context.Context, q listRequest) (recordsPage, error) {
	if err := ctx.Err(); err != nil {
		return recordsPage{}, err
	}
	if !c.visible(q.SessionID) {
		return recordsPage{}, errReadMissing
	}
	if !q.valid() {
		return recordsPage{}, errReadInvalid
	}
	plan, err := c.compileFilter(q.Filter)
	if err != nil {
		return recordsPage{}, err
	}
	switch q.Source {
	case workingSet:
		return c.workingPage(ctx, q, plan)
	case closedHistory, liveHistory:
		return c.historyPage(ctx, q, plan)
	default:
		return recordsPage{}, errReadScope
	}
}

type workingView struct {
	exists    bool
	marks     []moment
	revisions []int64
	rows      []query.Row
	exchanges []Exchange
	version   string
	evicted   *int
}

// Keep at most two empty scratch arrays, never exchanges, rows or client state.
// A reader owns its array until it has materialized its independent page.
// Never wait for a buffer or clear its references under the capture lock.
func (s *readState) releaseRows(rows []query.Row) {
	if cap(rows) == 0 || cap(rows) > rowLimit {
		return
	}
	clear(rows)
	select {
	case s.buffers <- rows[:0]:
	default:
	}
}

// changedAt increases on inserts and updates. Include the full sequence
// for this session so that removing an older row also invalidates a page.
// Detail lookups put just the requested records into exchanges, in argument
// order. List and analysis readers don't reserve space for full exchanges
// unless they search content.
func (c readClient) workingRows(session string, search bool, ids ...string) workingView {
	e := c.e
	var view workingView
	if len(ids) > 0 {
		view.exchanges = make([]Exchange, len(ids))
	} else {
		select {
		case view.rows = <-e.reads.buffers:
		default:
		}
	}
	e.mu.Lock()
	if session == e.lastCapture {
		view.evicted = new(e.captureDropped)
	}
	if len(ids) == 0 {
		if cap(view.rows) < len(e.order) {
			view.rows = make([]query.Row, 0, len(e.order))
		}
		if search {
			view.exchanges = make([]Exchange, 0, len(e.order))
		}
	}
	revisions := make([]int64, 0, len(e.order))
	for _, id := range e.order {
		x := e.rows[id]
		if x.Session == session {
			revisions = append(revisions, x.changedAt)
			if len(ids) == 0 {
				// Capacity was reserved for all IDs in e.order above.
				i := len(view.rows)
				view.rows = view.rows[:i+1]
				x.fillQueryRow(&view.rows[i])
				if search {
					view.exchanges = append(view.exchanges, x)
				}
			} else {
				for i, key := range ids {
					if x.ID == key {
						view.exchanges[i] = x
					}
				}
			}
		}
	}
	view.marks = e.moments[session]
	view.exists = len(revisions) > 0 || (e.cfg.Mode == "debug" && e.session == session)
	e.mu.Unlock()
	view.revisions = revisions
	view.version = readDigest(e.reads.instance, session, revisions, view.evicted, view.marks)
	return view
}

func (c readClient) workingPage(ctx context.Context, q listRequest, plan recordPlan) (recordsPage, error) {
	var search func(int, *query.TextQuery) bool
	if plan.searches() {
		if err := c.e.reads.acquire(ctx); err != nil {
			return recordsPage{}, err
		}
		defer c.e.reads.release()
	}
	view := c.workingRows(q.SessionID, plan.searches())
	defer c.e.reads.releaseRows(view.rows)
	if q.Version != "" && q.Version != view.version {
		return recordsPage{}, errReadRevision
	}
	key := c.listKey(q, view.version)
	start, err := c.e.reads.resume(q.Cursor, key)
	if err != nil {
		return recordsPage{}, err
	}
	if plan.searches() {
		search = func(i int, text *query.TextQuery) bool { return plan.find(view.exchanges[i], text) }
	}
	selection, err := plan.Select(ctx, view.rows, q.SessionID, search)
	if err != nil {
		return recordsPage{}, err
	}
	page := recordsPage{Items: make([]recordSummary, 0, q.size()), recordCoverage: recordCoverage{
		pageInfo: pageInfo{Version: view.version, Total: len(view.rows)}, Source: workingSet, Evicted: view.evicted,
		Scanned: len(view.rows), ScanComplete: true,
		Matched: len(selection.Positions), UnknownFailures: selection.UnknownFailures, PartialRecords: selection.Partial,
	}}
	if start > page.Matched {
		return recordsPage{}, errReadCursor
	}
	end := min(start+q.size(), page.Matched)

	for _, pos := range selection.Positions[start:end] {
		summary := q.summary(recordFacts(view.rows[pos]), c.e.reads.instance)
		summary.Revision = c.rowRevision(q.SessionID, summary.Ref.RecordID, view.revisions[pos])
		page.Items = append(page.Items, summary)
	}
	page.Incomplete = view.evicted != nil && *view.evicted > 0 || q.Filter.NeedsOutcome() && page.UnknownFailures > 0 ||
		plan.searches() && page.PartialRecords > 0
	if end < page.Matched {
		page.Next = c.e.reads.next(key, end)
	}
	return page, nil
}

func (c readClient) getRecord(ctx context.Context, q recordLookup) (recordDetail, error) {
	return c.recordDetails(ctx, detailRequest{recordLookup: q})
}

func (c readClient) recordDetails(ctx context.Context, q detailRequest) (recordDetail, error) {
	if err := ctx.Err(); err != nil {
		return recordDetail{}, err
	}
	ref := q.Ref
	if ref.InstanceID != c.e.reads.instance || !c.visible(ref.SessionID) || ref.RecordID == "" {
		return recordDetail{}, errReadMissing
	}
	switch q.Source {
	case closedHistory, liveHistory:
		return c.historyDetail(ctx, q)
	case workingSet:
		view := c.workingRows(ref.SessionID, false, ref.RecordID)
		x := view.exchanges[0]
		if x.ID == "" {
			return recordDetail{}, errReadMissing
		}
		if q.Version != "" && q.Version != view.version {
			return recordDetail{}, errReadRevision
		}
		detail := recordDetail{
			recordSummary: x.queryFacts().summary(c.e.reads.instance), Source: workingSet, Version: view.version,
			WaitMs: x.WaitMs, Simulated: x.Simulation != nil,
			HasRequest: x.Request != nil, HasResponse: x.Response != nil, HasSent: x.Sent != nil, HasDelivered: x.Delivered != nil,
		}
		if q.IncludeContext {
			detail.describe(x.queryFacts(), x.PreparationMs, x.UpstreamMs, x.ReadOnly)
		}
		detail.Revision = c.rowRevision(x.Session, x.ID, x.changedAt)
		detail.Annotation = &annotationView{x.Highlight, x.Comment}
		if !c.local {
			detail.Pending, detail.PendingUnavailable = c.e.waitingOffer(x)
			for _, variant := range []string{"request", "sent"} {
				if _, err := x.replayVariant(variant); err == nil {
					detail.ReplayVariants = append(detail.ReplayVariants, variant)
				}
			}
			if len(detail.ReplayVariants) == 0 {
				detail.ReplayUnavailable = x.replayUnavailable()
				if detail.ReplayUnavailable == "" {
					detail.ReplayUnavailable = "unsupported_scope"
				}
			}
		}
		return detail, nil
	default:
		return recordDetail{}, errReadScope
	}
}

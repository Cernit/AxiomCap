package main

import (
	"cmp"
	"context"
	"slices"
	"strconv"
	"strings"

	"golang.org/x/net/http/httpguts"
)

type recordRef struct {
	InstanceID string `json:"instanceId"`
	SessionID  string `json:"sessionId"`
	RecordID   string `json:"recordId"`
}

// Nil is distinct from an explicit zero gRPC status or a non-failure filter.
type recordFilter struct {
	UpstreamCode *int  `json:"upstreamCode,omitempty"`
	ClientCode   *int  `json:"clientCode,omitempty"`
	GRPCStatus   *int  `json:"grpcStatus,omitempty"`
	IsFailure    *bool `json:"isFailure,omitempty"`
	SinceMs      int64 `json:"sinceMs,omitempty"`
	UntilMs      int64 `json:"untilMs,omitempty"`
}

func (f recordFilter) valid() bool {
	code := func(n *int) bool { return n == nil || *n >= 100 && *n <= 599 }
	return code(f.UpstreamCode) && code(f.ClientCode) &&
		(f.GRPCStatus == nil || *f.GRPCStatus >= 0 && *f.GRPCStatus <= 16) &&
		f.SinceMs >= 0 && (f.UntilMs == 0 || f.UntilMs > f.SinceMs)
}

func (f recordFilter) matches(x recordSummary) bool {
	return (f.UpstreamCode == nil || *f.UpstreamCode == x.UpstreamCode) &&
		(f.ClientCode == nil || *f.ClientCode == x.ClientCode) &&
		(f.GRPCStatus == nil || x.GRPCStatus != nil && *f.GRPCStatus == *x.GRPCStatus) &&
		(f.IsFailure == nil || x.IsFailure != nil && *f.IsFailure == *x.IsFailure) &&
		x.AtMs >= f.SinceMs && (f.UntilMs == 0 || x.AtMs < f.UntilMs)
}

type recordsQuery struct {
	pageRequest
	SessionID string       `json:"sessionId"`
	Source    string       `json:"source"`
	Filter    recordFilter `json:"filter"`
}

func (c readClient) pageKey(q recordsQuery, version string) string {
	return readDigest(c.grant, c.root, q.SessionID, q.Source, q.Filter, version, q.size())
}

type recordSummary struct {
	Ref          recordRef `json:"ref"`
	AtMs         int64     `json:"atMs"`
	Method       string    `json:"method,omitempty"`
	UpstreamCode int       `json:"upstreamCode,omitempty"`
	ClientCode   int       `json:"clientCode,omitempty"`
	GRPCStatus   *int      `json:"grpcStatus"`
	IsFailure    *bool     `json:"isFailure"`
	DurationMs   *int64    `json:"durationMs"`
	Partial      bool      `json:"partial"`
}

type recordsPage struct {
	pageInfo
	Source          string          `json:"source"`
	Items           []recordSummary `json:"items"`
	Matched         int             `json:"matched"`
	Scanned         int             `json:"scanned"`
	ScanComplete    bool            `json:"scanComplete"`
	Evicted         *int            `json:"evicted,omitempty"`
	Missed          *int            `json:"recordingMissed,omitempty"`
	BodyMisses      *int            `json:"bodyMisses,omitempty"`
	Incomplete      bool            `json:"incomplete"`
	Unreadable      int             `json:"unreadable"`
	UnknownFailures int             `json:"unknownFailures"`
}

type recordLookup struct {
	Ref     recordRef `json:"ref"`
	Source  string    `json:"source"`
	Version string    `json:"version,omitempty"`
}

type recordDetail struct {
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

// Both sources project just these scalar fields. On disk, decoding into
// this shape skips the messages (including all base64 bodies) and headers.
type recordFacts struct {
	ID, Session, Method, State, Application, GRPCStatus, Source string
	Code, DeliveredCode                                         int
	At, Duration                                                int64
	TimingMissing, Partial                                      bool
}

func factsFor(x Exchange) recordFacts {
	delivered := x.DeliveredCode
	if delivered <= 0 && x.Delivered != nil {
		delivered = x.Delivered.Code
	}
	return recordFacts{
		ID: x.ID, Session: x.Session, Method: x.Method, State: x.State, Application: x.Application,
		GRPCStatus: x.GRPCStatus, Source: x.Source, Code: x.Code, DeliveredCode: delivered,
		At: x.At, Duration: x.Duration, TimingMissing: x.TimingMissing, Partial: x.Partial,
	}
}

func (x recordFacts) summary(instance string) recordSummary {
	r := recordSummary{Ref: recordRef{instance, x.Session, x.ID}, AtMs: x.At, Partial: x.Partial}
	if len(x.Method) <= 64 && httpguts.ValidHeaderFieldName(x.Method) {
		r.Method = x.Method
	}
	if !x.TimingMissing && x.Source != "离线明文" && x.Duration >= 0 {
		r.DurationMs = new(x.Duration)
	}
	if x.Code > 0 {
		r.UpstreamCode = x.Code
	}
	r.ClientCode = r.UpstreamCode
	if x.DeliveredCode > 0 {
		r.ClientCode = x.DeliveredCode
	}
	if x.GRPCStatus != "" {
		if n, err := strconv.ParseInt(x.GRPCStatus, 10, 32); err == nil {
			r.GRPCStatus = new(int(n))
		}
	}
	// Match Filter.kt, not diskIndex.matches("errors"). Absence of an
	// outcome (or an undecodable RPC status) is not evidence of success.
	failed := x.Code >= 400 && x.Code <= 599 || r.GRPCStatus != nil && *r.GRPCStatus != 0 ||
		strings.HasSuffix(x.State, "失败") || x.State == "请求不完整" || x.State == "响应不完整" ||
		x.State == "交付中断" || x.State == "请求无效"
	rpc := x.Application == "gRPC" || x.Application == "gRPC-Web" || x.GRPCStatus != ""
	if failed || r.GRPCStatus != nil || !rpc && r.ClientCode >= 100 && r.ClientCode <= 599 {
		r.IsFailure = &failed
	}
	return r
}

func (c readClient) listRecords(ctx context.Context, q recordsQuery) (recordsPage, error) {
	if err := ctx.Err(); err != nil {
		return recordsPage{}, err
	}
	if !c.visible(q.SessionID) {
		return recordsPage{}, errReadMissing
	}
	if !q.valid() || !q.Filter.valid() {
		return recordsPage{}, errReadInvalid
	}
	switch q.Source {
	case workingSet:
		return c.workingPage(q)
	case closedHistory:
		return c.historyPage(ctx, q)
	default:
		return recordsPage{}, errReadScope
	}
}

type workingView struct {
	rows    []recordFacts
	version string
	evicted *int
	detail  Exchange
}

// changedAt increases on inserts and updates. Include the full sequence
// for this session so that removing an older row also invalidates a page.
// A detail lookup needs the version, but not the other records' fields.
func (c readClient) workingRows(session, detailID string) workingView {
	e := c.e
	var view workingView
	e.mu.Lock()
	if session == e.lastCapture {
		view.evicted = new(e.captureDropped)
	}
	if detailID == "" {
		view.rows = make([]recordFacts, 0, len(e.order))
	}
	revisions := make([]int64, 0, len(e.order))
	for i := len(e.order) - 1; i >= 0; i-- {
		x := e.rows[e.order[i]]
		if x.Session == session {
			revisions = append(revisions, x.changedAt)
			if detailID == "" {
				view.rows = append(view.rows, factsFor(x))
			} else if x.ID == detailID {
				view.detail = x
			}
		}
	}
	e.mu.Unlock()
	view.version = readDigest(e.reads.instance, session, revisions, view.evicted)
	return view
}

func (c readClient) workingPage(q recordsQuery) (recordsPage, error) {
	view := c.workingRows(q.SessionID, "")
	key := c.pageKey(q, view.version)
	start, err := c.e.reads.resume(q.Cursor, key)
	if err != nil {
		return recordsPage{}, err
	}
	// CapApp.refresh starts with reverse insertion order, then sorts stably.
	rows := view.rows
	slices.SortStableFunc(rows, func(a, b recordFacts) int { return cmp.Compare(b.At, a.At) })
	page := recordsPage{
		pageInfo: pageInfo{Version: view.version, Total: len(rows)}, Source: workingSet, Evicted: view.evicted,
		Scanned: len(rows), ScanComplete: true, Items: make([]recordSummary, 0, q.size()),
	}
	for _, x := range rows {
		r := x.summary(c.e.reads.instance)
		if r.IsFailure == nil {
			page.UnknownFailures++
		}
		if q.Filter.matches(r) {
			if page.Matched >= start && len(page.Items) < q.size() {
				page.Items = append(page.Items, r)
			}
			page.Matched++
		}
	}
	page.Incomplete = view.evicted != nil && *view.evicted > 0 || q.Filter.IsFailure != nil && page.UnknownFailures > 0
	if end := start + len(page.Items); end < page.Matched {
		page.Next = c.e.reads.next(key, end)
	}
	return page, nil
}

func (c readClient) getRecord(ctx context.Context, q recordLookup) (recordDetail, error) {
	if err := ctx.Err(); err != nil {
		return recordDetail{}, err
	}
	ref := q.Ref
	if ref.InstanceID != c.e.reads.instance || !c.visible(ref.SessionID) || ref.RecordID == "" {
		return recordDetail{}, errReadMissing
	}
	switch q.Source {
	case closedHistory:
		return c.historyDetail(ctx, q)
	case workingSet:
		view := c.workingRows(ref.SessionID, ref.RecordID)
		x := view.detail
		if x.ID == "" {
			return recordDetail{}, errReadMissing
		}
		if q.Version != "" && q.Version != view.version {
			return recordDetail{}, errReadRevision
		}
		return recordDetail{
			recordSummary: factsFor(x).summary(c.e.reads.instance), Source: workingSet, Version: view.version,
			WaitMs: x.WaitMs, Simulated: x.Simulation != nil,
			HasRequest: x.Request != nil, HasResponse: x.Response != nil, HasSent: x.Sent != nil, HasDelivered: x.Delivered != nil,
		}, nil
	default:
		return recordDetail{}, errReadScope
	}
}

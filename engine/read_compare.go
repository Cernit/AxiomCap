package main

import (
	"context"
	"strconv"

	"dev.axiomcap/engine/internal/inspect"
)

// Each selected session is pinned to a specific source and version.
type messageQueryOptions struct {
	pageRequest
	Source    string `json:"source"`
	Version   string `json:"version"`
	Direction string `json:"direction"`
	Part      string `json:"part"`
}

type inspectQuery struct {
	messageQueryOptions
	Ref    recordRef `json:"ref"`
	Actual bool      `json:"actual,omitempty"`
}

type compareQuery struct {
	RightSource  string `json:"rightSource,omitempty"`
	RightVersion string `json:"rightVersion,omitempty"`
	messageQueryOptions
	Left        recordRef `json:"left"`
	Right       recordRef `json:"right"`
	LeftActual  bool      `json:"leftActual,omitempty"`
	RightActual bool      `json:"rightActual,omitempty"`
	OnlyChanged bool      `json:"onlyChanged,omitempty"`
}

type selectedMessage struct {
	recordSummary
	WaitMs         int64  `json:"waitMs"`
	Simulated      bool   `json:"simulated"`
	Message        string `json:"message"`
	Code           int    `json:"code,omitempty"`
	Size           *int64 `json:"size,omitempty"`
	RetainedBytes  int    `json:"retainedBytes"`
	MessagePartial bool   `json:"messagePartial"`
	Decoded        bool   `json:"decoded"`
	Decompressed   bool   `json:"decompressed"`
}

type messagePage struct {
	pageInfo
	Source    string `json:"source"`
	Direction string `json:"direction"`
	Part      string `json:"part"`
	Truncated bool   `json:"truncated"`
}

type inspectionPage struct {
	messagePage
	Record selectedMessage `json:"record"`
	inspect.Document
}

type comparisonPage struct {
	RightSource  string `json:"rightSource,omitempty"`
	RightVersion string `json:"rightVersion,omitempty"`
	messagePage
	Left            selectedMessage `json:"left"`
	Right           selectedMessage `json:"right"`
	DurationDeltaMs *int64          `json:"durationDeltaMs"`
	Changed         int             `json:"changed"`
	inspect.Differences
}

func (c readClient) validateMessage(q messageQueryOptions, comparison bool) error {
	if !q.valid() || q.Version == "" || q.Direction != "request" && q.Direction != "response" ||
		q.Direction == "response" && (q.Part == "query" || q.Part == "form") {
		return errReadInvalid
	}
	switch q.Part {
	case "summary":
		if comparison {
			return nil
		}
	case "query", "headers", "body", "bytes", "form":
		return nil
	}
	return errReadInvalid
}

// Both records must come from one revision. Capture only holds its lock
// while copying the two exchanges and the session revision sequence. An
// archive operation opens one index, reads at most two checked frames and
// never imports them into the working set.
func (c readClient) messageRows(ctx context.Context, q messageQueryOptions, left, right recordRef) (a, b Exchange, incomplete bool, err error) {
	if left.InstanceID != c.e.reads.instance || !c.visible(left.SessionID) || left.RecordID == "" ||
		right.InstanceID != left.InstanceID || right.SessionID != left.SessionID || right.RecordID == "" {
		return a, b, false, errReadMissing
	}
	session := left.SessionID
	switch q.Source {
	case workingSet:
		view := c.workingRows(session, false, left.RecordID, right.RecordID)
		if q.Version != view.version {
			return a, b, false, errReadRevision
		}
		if view.exchanges[0].ID == "" || view.exchanges[1].ID == "" {
			return a, b, false, errReadMissing
		}
		return view.exchanges[0], view.exchanges[1], view.evicted != nil && *view.evicted > 0, ctx.Err()
	case closedHistory, liveHistory:
		r, err := c.openHistoryView(ctx, session, q.Source, q.Version, "")
		if err != nil {
			return a, b, false, err
		}
		defer r.close()
		if q.Version != r.version {
			return a, b, false, errReadRevision
		}
		a, err = r.lookup(left.RecordID)
		if err != nil {
			return a, b, false, err
		}
		b = a
		if left != right {
			b, err = r.lookup(right.RecordID)
			if err != nil {
				return a, b, false, err
			}
		}
		return a, b, r.coverage().Incomplete, r.check(ctx)
	default:
		return a, b, false, errReadScope
	}
}

func (q messageQueryOptions) selectMessage(x *Exchange, instance string, actual bool) (selectedMessage, *inspect.Message) {
	response := q.Direction == "response"
	key, m := x.message(response, actual)
	s := describeMessage(m, key, response)
	s.recordSummary, s.WaitMs, s.Simulated = x.queryFacts().summary(instance), x.WaitMs, x.Simulation != nil
	view := inspectionMessage(m, q.Part)
	if m != nil {
		s.RetainedBytes, s.MessagePartial = len(view.Raw), view.Partial
		s.Decoded, s.Decompressed = m.Decoded, view.Decoded != nil
	}
	return s, view
}

func describeMessage(m *Message, key string, response bool) selectedMessage {
	var s selectedMessage
	if m != nil {
		s.Message = key
		if response && m.Code > 0 {
			s.Code = m.Code
		}
		if m.Size >= 0 {
			s.Size = new(m.Size)
		}
	}
	return s
}

func durationDelta(a, b *int64) *int64 {
	if a == nil || b == nil || *a < 0 || *b < 0 {
		return nil
	}
	return new(*b - *a)
}

func (q messageQueryOptions) page(total int) messagePage {
	return messagePage{pageInfo: pageInfo{Version: q.Version, Total: total}, Source: q.Source, Direction: q.Direction, Part: q.Part}
}

func (c readClient) inspectRecord(ctx context.Context, q inspectQuery) (inspectionPage, error) {
	var page inspectionPage
	if err := c.validateMessage(q.messageQueryOptions, false); err != nil {
		return page, err
	}
	state := &c.e.reads
	if err := state.acquire(ctx); err != nil {
		return page, err
	}
	defer state.release()
	token := q.Cursor
	q.Cursor = ""
	key := readDigest(c.clientID, c.root, "inspect", q)
	start, err := state.resume(token, key)
	if err != nil {
		return page, err
	}
	x, _, gap, err := c.messageRows(ctx, q.messageQueryOptions, q.Ref, q.Ref)
	if err != nil {
		return page, err
	}
	record, m := q.selectMessage(&x, state.instance, q.Actual)
	window := inspect.Window{Offset: start, Limit: q.size()}
	doc, total := window.Inspect(m, q.Part, q.Direction == "response")
	page = inspectionPage{q.page(total), record, doc}
	page.Incomplete = page.Incomplete || gap || record.Partial || record.MessagePartial
	page.Fields, err = messageFields(ctx, state, &page.messagePage, key, start, total, doc.Fields, clipField)
	return page, err
}

func (c readClient) compareRecords(ctx context.Context, q compareQuery) (comparisonPage, error) {
	var page comparisonPage
	if err := c.validateMessage(q.messageQueryOptions, true); err != nil {
		return page, err
	}
	state := &c.e.reads
	if err := state.acquire(ctx); err != nil {
		return page, err
	}
	defer state.release()
	token := q.Cursor
	q.Cursor = ""
	key := readDigest(c.clientID, c.root, "compare", q)
	start, err := state.resume(token, key)
	if err != nil {
		return page, err
	}
	var a, b Exchange
	var gap bool
	switch {
	case q.RightSource == "" && q.RightVersion == "":
		a, b, gap, err = c.messageRows(ctx, q.messageQueryOptions, q.Left, q.Right)
	case q.RightSource == "" || q.RightVersion == "":
		return page, errReadInvalid
	default:
		// Reuse the same-epoch lookup on each side. Never silently select
		// a newer version for the second session.
		a, _, gap, err = c.messageRows(ctx, q.messageQueryOptions, q.Left, q.Left)
		if err == nil {
			right := messageQueryOptions{Source: q.RightSource, Version: q.RightVersion}
			var rightGap bool
			b, _, rightGap, err = c.messageRows(ctx, right, q.Right, q.Right)
			gap = gap || rightGap
			page.RightSource, page.RightVersion = q.RightSource, q.RightVersion
		}
	}
	if err != nil {
		return page, err
	}
	left, am := q.selectMessage(&a, state.instance, q.LeftActual)
	right, bm := q.selectMessage(&b, state.instance, q.RightActual)
	page.Left, page.Right = left, right
	page.DurationDeltaMs = durationDelta(left.DurationMs, right.DurationMs)
	window := inspect.Window{Offset: start, Limit: q.size(), OnlyChanged: q.OnlyChanged}
	var counts inspect.Counts
	if q.Part == "summary" {
		page.Differences = compareSummary(left, right, q.Direction == "response")
		counts = window.Select(&page.Differences)
	} else {
		page.Differences, counts, err = window.Compare(ctx, am, bm, q.Part)
		if err != nil {
			return comparisonPage{}, err
		}
	}
	page.Incomplete = page.Incomplete || gap || left.Partial || right.Partial || left.MessagePartial || right.MessagePartial
	page.messagePage, page.Changed = q.page(counts.Total), counts.Changed
	page.Fields, err = messageFields(ctx, state, &page.messagePage, key, start, counts.Visible(q.OnlyChanged), page.Fields, clipDiff)
	return page, err
}

func compareSummary(a, b selectedMessage, response bool) inspect.Differences {
	d := inspect.Differences{Kind: "summary", Incomplete: a.Message == "" || b.Message == ""}
	number := func(n *int64) *string {
		if n == nil {
			return nil
		}
		return new(strconv.FormatInt(*n, 10))
	}
	code := func(code int) *string {
		if code <= 0 {
			return nil
		}
		return new(strconv.Itoa(code))
	}
	if response {
		d.Add("状态码", code(a.Code), code(b.Code))
	}
	d.Add("耗时（ms）", number(a.DurationMs), number(b.DurationMs))
	d.Add("大小（B）", number(a.Size), number(b.Size))
	return d
}

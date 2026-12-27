package main

import (
	"context"
	"maps"
	"net/http"
	"slices"
	"strings"

	"dev.axiomcap/engine/internal/inspect"
)

func (x *Exchange) versions() inspect.Versions {
	return inspect.Choices(x.Request != nil, x.Sent != nil, x.Response != nil, x.Delivered != nil)
}

// The workspace keeps the actual selected messages across rotation and
// eviction. Send all four choices with the existing local detail lookup,
// without adding derived fields to the exchange, replay or archive format.
func (x Exchange) localDetail(action string) any {
	if action != "view" {
		return x
	}
	query := func(m *Message) *inspect.QueryPreview {
		if m == nil {
			return nil
		}
		return new(inspect.PreviewQuery(m.URL))
	}
	reason := x.replayUnavailable()
	if x.changedAt == 0 {
		reason = "closed_history"
	}
	x.CanReplay = reason == ""
	repeaterReason := x.repeaterUnavailable()
	return struct {
		Exchange
		ReplayUnavailable       string `json:",omitempty"`
		RowVersion              int64
		RepeaterEditable        bool
		RepeaterUnavailable     string `json:",omitempty"`
		Versions                inspect.Versions
		RequestQuery, SentQuery *inspect.QueryPreview `json:",omitempty"`
	}{x, reason, x.changedAt, repeaterReason == "", repeaterReason,
		x.versions(), query(x.Request), query(x.Sent)}
}

func (x *Exchange) message(response, actual bool) (string, *Message) {
	version := x.versions().Select(response, actual)
	switch version {
	case "Request":
		return version, x.Request
	case "Sent":
		return version, x.Sent
	case "Response":
		return version, x.Response
	case "Delivered":
		return version, x.Delivered
	}
	return "", nil
}

// A declared length can be the only indication of truncation in an older
// recording. Never change the published message, even its Partial flag.
func (m *Message) retainedPreview() *Message {
	if m == nil || len(m.Body) <= bodyLimit && (m.Partial || m.Size <= int64(len(m.Body))) {
		return m
	}
	view := *m
	view.Partial = true
	view.Body = view.Body[:min(len(view.Body), bodyLimit)]
	return &view
}

func (x Exchange) retainedOriginals() Exchange {
	x.Request = x.Request.retainedPreview()
	x.Response = x.Response.retainedPreview()
	x.Partial = x.Partial || x.Request != nil && x.Request.Partial || x.Response != nil && x.Response.Partial
	return x
}

// Decode the retained preview only. Archive suffixes are not part of it.
func inspectionMessage(m *Message, part string) *inspect.Message {
	if m == nil {
		return nil
	}
	m = m.retainedPreview()
	view := &inspect.Message{
		Method: m.Method, URL: m.URL, Headers: m.Headers, Trailers: m.Trailers,
		Raw: m.Body, Partial: m.Partial,
	}
	if part != "body" && part != "form" && part != "parameters" && part != "inspector" {
		return view
	}
	// Imported keys can differ in case. Prefer the canonical spelling of
	// Content-Type, and keep the order of individual encoding lines.
	headers := m.Headers
	var encoding []string
	for _, k := range slices.Sorted(maps.Keys(headers)) {
		if strings.EqualFold(k, "Content-Type") && len(headers[k]) > 0 && (view.Media == "" || k == "Content-Type") {
			media, _, _ := strings.Cut(headers[k][0], ";")
			view.Media = strings.ToLower(strings.TrimSpace(media))
		}
		if !m.Decoded && strings.EqualFold(k, "Content-Encoding") {
			encoding = append(encoding, headers[k]...)
		}
	}
	if len(encoding) > 0 && (part == "body" || part == "inspector" || view.Media == "application/x-www-form-urlencoded") {
		preview := bodyPreview(&Message{Body: view.Raw, Headers: http.Header{"Content-Encoding": encoding}})
		view.Decoded, view.Issue = preview.Body, preview.Notice
	}
	return view
}

// These two commands are JNI-only. The inputs are frozen previews already
// displayed by Android, including comparisons across loaded sessions. HTTP
// accepts only references, never an exchange or user-supplied body.
type inspectInput struct {
	Request  *Message `json:"request"`
	Response *Message `json:"response"`
}

func inspectSnapshot(ctx context.Context, q inspectInput) (inspect.Inspector, error) {
	if q.Request == nil {
		return inspect.Inspector{}, errReadInvalid
	}
	result := inspect.InspectPair(inspectionMessage(q.Request, "inspector"), inspectionMessage(q.Response, "inspector"))
	return result, ctx.Err()
}

type compareInput struct {
	A     *Message       `json:"a"`
	B     *Message       `json:"b"`
	Part  string         `json:"part"`
	Times *snapshotTimes `json:"times,omitempty"`
}

type snapshotTimes struct {
	A *int64 `json:"a"`
	B *int64 `json:"b"`
}

type snapshotComparison struct {
	inspect.Differences
	Summary         *inspect.Differences `json:"summary,omitempty"`
	DurationDeltaMs *int64               `json:"durationDeltaMs,omitempty"`
}

func compareSnapshot(ctx context.Context, q compareInput) (snapshotComparison, error) {
	switch q.Part {
	case "parameters", "headers", "body", "bytes":
	default:
		return snapshotComparison{}, errReadInvalid
	}
	diff, err := inspect.Compare(ctx, inspectionMessage(q.A, q.Part), inspectionMessage(q.B, q.Part), q.Part)
	result := snapshotComparison{Differences: diff}
	// Android displays the response summary alongside the body in one
	// batch. Compare exact quantities before the UI formats KiB or MiB.
	if q.Times != nil && q.Part == "body" {
		a, b := describeMessage(q.A, "Response", true), describeMessage(q.B, "Response", true)
		a.DurationMs, b.DurationMs = q.Times.A, q.Times.B
		result.Summary = new(compareSummary(a, b, true))
		result.DurationDeltaMs = durationDelta(a.DurationMs, b.DurationMs)
	}
	return result, err
}

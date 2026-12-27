package main

import (
	"context"
	"encoding/json"
	"regexp"
	"slices"
	"time"

	"dev.axiomcap/engine/internal/query"
)

const extensionExamples = 10

type extensionQuery struct {
	recordsQuery
	Version string `json:"version"`
}
type streamQuery struct {
	extensionQuery
	Protocol      string `json:"protocol,omitempty"`
	Direction     string `json:"direction,omitempty"`
	Kind          string `json:"kind,omitempty"`
	Term          string `json:"term,omitempty"`
	CaseSensitive bool   `json:"caseSensitive,omitempty"`
	Regex         bool   `json:"regex,omitempty"`
	Oldest        bool   `json:"oldest,omitempty"`
}
type tagsQuery struct {
	extensionQuery
	Tags          *query.TagFilter `json:"tags,omitempty"`
	Term          string           `json:"term,omitempty"`
	CaseSensitive bool             `json:"caseSensitive,omitempty"`
	Regex         bool             `json:"regex,omitempty"`
	Negative      bool             `json:"negative,omitempty"`
}

type streamItem struct {
	ID       string `json:"id"`
	Index    int    `json:"index"`
	At       int64  `json:"atMs"`
	Size     int64  `json:"size"`
	Protocol string `json:"protocol"`
	Kind     string `json:"kind"`
	Topic    string `json:"topic,omitempty"`
	Preview  string `json:"preview"`
	Outgoing bool   `json:"outgoing"`
	Partial  bool   `json:"partial"`
}
type streamReport struct {
	Connections int          `json:"connections"`
	Total       int          `json:"total"`
	Retained    int          `json:"retained"`
	Count       int          `json:"count"`
	Truncated   bool         `json:"truncated"`
	Items       []streamItem `json:"items"`
}
type extensionPage struct {
	recordCoverage
	InstanceID string        `json:"instanceId"`
	SessionID  string        `json:"sessionId"`
	Messages   *streamReport `json:"messages,omitempty"`
	Checks     *checkReport  `json:"checks,omitempty"`
	Fields     *fieldReport  `json:"fields,omitempty"`
	Tags       *tagReport    `json:"tags,omitempty"`
}

// Consume each cursor once. A concurrent replay cannot mutate a scan or
// splice two versions. No file, VM, compiled expression or body is parked.
type extensionScan struct {
	token, key, clientID string
	expires              time.Time
	timer                *time.Timer
	coverage             recordCoverage
	offset               int
	feed                 *messageFeed
	checks               *checkReport
	tags                 *tagReport
	fields               *fieldReport
}

func (s *readState) takeExtension(token, key string) (*extensionScan, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i, scan := range s.extensions {
		if scan.token == token && scan.key == key && time.Now().Before(scan.expires) {
			scan.timer.Stop()
			s.extensions = slices.Delete(s.extensions, i, i+1)
			return scan, nil
		}
	}
	return nil, errReadCursor
}

func (s *readState) saveExtension(scan *extensionScan) string {
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.extensions) >= 3 {
		s.extensions[0].timer.Stop()
		s.extensions = slices.Delete(s.extensions, 0, 1)
	}
	if scan.feed != nil {
		scan.feed.pattern = nil
		scan.feed.kind = ""
	}
	token := uid()
	scan.token = token
	scan.expires = time.Now().Add(cursorTTL)
	scan.timer = time.AfterFunc(cursorTTL, func() {
		s.mu.Lock()
		defer s.mu.Unlock()
		s.extensions = slices.DeleteFunc(s.extensions, func(p *extensionScan) bool { return p.token == token })
	})
	s.extensions = append(s.extensions, scan)
	return token
}

type extensionPlan struct {
	schema                   *protoSchema
	schemaVersion, fieldName string
	kind                     string
	feed                     *messageFeed
	oldest                   bool
	plugins                  tagPlan
	tags                     *query.Plan
	text                     *regexp.Regexp
	negative                 bool
}

func (c readClient) readMessages(ctx context.Context, q streamQuery) (extensionPage, error) {
	feed, err := newMessageFeed(messageQuery{Protocol: q.Protocol, Direction: q.Direction, Kind: q.Kind,
		Search: searchOptions{Term: q.Term, Regex: q.Regex, CaseSensitive: q.CaseSensitive}})
	if err != nil || q.Term == "" && (q.Regex || q.CaseSensitive) {
		return extensionPage{}, errReadInvalid
	}
	key := q
	key.Cursor = ""
	return c.extensions(ctx, q.extensionQuery, readDigest(key), extensionPlan{kind: "messages", feed: feed, oldest: q.Oldest})
}

func (c readClient) readChecks(ctx context.Context, q extensionQuery) (extensionPage, error) {
	return c.extensions(ctx, q, "", extensionPlan{kind: "checks"})
}

func (c readClient) readTags(ctx context.Context, q tagsQuery) (extensionPage, error) {
	p := extensionPlan{kind: "tags", plugins: c.e.plugins.tagPlan(), negative: q.Negative}
	if q.Tags != nil {
		for _, k := range q.Tags.Keys {
			if k.PluginID == "" || k.Text == "" {
				return extensionPage{}, errReadInvalid
			}
		}
		var err error
		p.tags, err = query.Compile(query.Filter{Tags: q.Tags}, query.Results{})
		if err != nil {
			return extensionPage{}, errReadInvalid
		}
	}
	if q.Term != "" {
		var err error
		p.text, err = (searchOptions{Term: q.Term, Regex: q.Regex, CaseSensitive: q.CaseSensitive, Scope: "tags"}).compile()
		if err != nil {
			return extensionPage{}, errReadInvalid
		}
	} else if q.Negative || q.Regex || q.CaseSensitive {
		return extensionPage{}, errReadInvalid
	}
	key := q
	key.Cursor = ""
	return c.extensions(ctx, q.extensionQuery, readDigest(key, p.plugins.version), p)
}

func (c readClient) extensions(ctx context.Context, q extensionQuery, options string, p extensionPlan) (extensionPage, error) {
	if !c.visible(q.SessionID) {
		return extensionPage{}, errReadMissing
	}
	if !q.valid() || q.Version == "" {
		return extensionPage{}, errReadInvalid
	}
	filter, err := c.compileFilter(q.Filter)
	if err != nil {
		return extensionPage{}, err
	}
	if q.Source != workingSet && q.Source != closedHistory && q.Source != liveHistory {
		return extensionPage{}, errReadScope
	}
	s := &c.e.reads
	if err := s.acquire(ctx); err != nil {
		return extensionPage{}, err
	}
	defer s.release()
	var view workingView
	var history *recordingView
	var coverage recordCoverage
	if q.Source == workingSet {
		view = c.workingRows(q.SessionID, true)
		defer s.releaseRows(view.rows)
		coverage = recordCoverage{pageInfo: pageInfo{Version: view.version, Total: len(view.rows)}, Source: workingSet,
			Evicted: view.evicted, Incomplete: view.evicted != nil && *view.evicted > 0}
	} else {
		history, err = c.openHistoryView(ctx, q.SessionID, q.Source, q.Version, "")
		if err != nil {
			return extensionPage{}, err
		}
		defer history.close()
		coverage = history.coverage()
	}
	if q.Version != coverage.Version {
		return extensionPage{}, errReadRevision
	}
	key := readDigest(p.kind, options, c.pageKey(q.recordsQuery, q.Version))
	scan := &extensionScan{key: key, clientID: c.clientID, coverage: coverage}
	if q.Cursor != "" {
		scan, err = s.takeExtension(q.Cursor, key)
		if err != nil {
			return extensionPage{}, err
		}
		if p.feed != nil {
			scan.feed.pattern = p.feed.pattern
			scan.feed.kind = p.feed.kind
		}
	} else {
		switch p.kind {
		case "messages":
			scan.feed = p.feed
		case "fields":
			scan.fields = &fieldReport{SchemaVersion: p.schemaVersion, seen: make(map[fieldKey]int)}
		case "checks":
			scan.checks = &checkReport{}
		case "tags":
			scan.tags = &tagReport{}
		}
	}
	if scan.coverage.Scanned < coverage.Total || q.Cursor == "" {
		run := func(ctx context.Context) error { return scan.collect(ctx, c, p, filter, q, view.exchanges, history) }
		if p.kind == "tags" {
			err = c.e.tagJobs.run(ctx, "", run)
		} else {
			err = run(ctx)
		}
		if err != nil {
			return extensionPage{}, err
		}
	}
	page := extensionPage{recordCoverage: scan.coverage, InstanceID: s.instance, SessionID: q.SessionID}
	more := page.Scanned < page.Total
	if !more {
		more, err = scan.page(ctx, &page, q.size(), view.exchanges, history)
		if err != nil {
			return extensionPage{}, err
		}
	}
	if history != nil {
		if err := history.check(ctx); err != nil {
			return extensionPage{}, err
		}
	}
	if p.kind == "fields" && c.e.schemas.active.Load() != p.schema {
		return extensionPage{}, errReadRevision
	}
	if p.kind == "tags" && c.e.plugins.currentTags() != p.plugins.version {
		return extensionPage{}, errReadRevision
	}
	if err := ctx.Err(); err != nil {
		return extensionPage{}, err
	}
	if more {
		page.Next = s.saveExtension(scan)
		if ctx.Err() != nil {
			_, _ = s.takeExtension(page.Next, key)
			return extensionPage{}, ctx.Err()
		}
	}
	return page, nil
}

// The projections walk the same authorized population in first
// observation order. Apply the record predicate before invoking a plugin.
func (scan *extensionScan) collect(ctx context.Context, c readClient, p extensionPlan, filter recordPlan, q extensionQuery, rows []Exchange, r *recordingView) error {
	v := &scan.coverage
	left := historyReadBytes
	until := time.Now().Add(600 * time.Millisecond)
	legacyOrder := r != nil && !orderedHistory(q.Filter)
	for n := 0; n < historyReadRows && v.Scanned < v.Total; n++ {
		if err := ctx.Err(); err != nil {
			return err
		}
		if n > 0 && time.Now().After(until) {
			break
		}
		pos := v.Scanned
		var x Exchange
		if r == nil {
			x = rows[pos]
		} else {
			h, err := r.frame(r.index.order[pos])
			if err == nil {
				if h.payload > left {
					break
				}
				left -= h.payload
			}
			if err == nil {
				x, err = r.row(h)
			}
			if err != nil || x.Session != q.SessionID {
				v.Scanned++
				v.Unreadable++
				v.Incomplete = true
				continue
			}
			if filter.needsMIME || filter.needsOrigin {
				x.describeHistory()
			}
		}
		v.Scanned++
		facts := x.queryFacts()
		row := (*query.Row)(&facts)
		outcome := row.Outcome()
		if !outcome.Known {
			v.UnknownFailures++
		}
		if row.Partial {
			v.PartialRecords++
		}
		if !filter.Match(row, outcome, func(t *query.TextQuery) bool { return filter.find(x, t) }) {
			continue
		}
		v.Matched++
		ref := example{id: x.ID, rank: exampleRank{q.Filter.Key(row), uint32(pos), q.Filter.Order == "oldest"}}
		if legacyOrder {
			// Legacy archive lists use reverse observation order regardless of At.
			ref.rank.key = query.Key{}
		}
		switch p.kind {
		case "messages":
			scan.feed.add(pos, &x, false)
		case "fields":
			scan.fields.add(&x, p)
		case "checks":
			scan.checks.add(ref, x.Host, x.IP, x.Scan, x.Partial, x.Findings, true)
		case "tags":
			enabled := len(p.plugins.plugins) > 0
			var value query.RowTags
			if enabled {
				var err error
				value, err = c.e.rowTags(ctx, p.plugins, x)
				if err != nil {
					return err
				}
			}
			selected := enabled && (p.tags == nil || p.tags.MatchesTags(value, enabled))
			if p.text != nil && selected {
				hit := findInExchange(x, "tags", p.text, tagTexts(value)) != nil
				selected = hit != p.negative && (!p.negative || !value.Failed)
			}
			scan.tags.add(ref, value, enabled, selected)
		}
	}
	v.Incomplete = v.Incomplete || q.Filter.NeedsOutcome() && v.UnknownFailures > 0 || filter.searches() && v.PartialRecords > 0
	if v.Scanned == v.Total {
		v.ScanComplete = v.Unreadable == 0 && (r == nil || !r.index.partial)
		switch p.kind {
		case "messages":
			scan.feed.finish(p.oldest)
			v.Incomplete = v.Incomplete || scan.feed.partial || scan.feed.truncated
		case "fields":
			g := scan.fields
			g.finish()
			v.Incomplete = v.Incomplete || g.Truncated || g.Partial > 0 || g.Missing > 0
		case "checks":
			s := scan.checks
			s.finish()
			v.Incomplete = v.Incomplete || s.Truncated || s.Incomplete+s.Unscanned+s.Limited+s.Pending > 0
		case "tags":
			t := scan.tags
			t.finish()
			v.Incomplete = v.Incomplete || t.Truncated || t.Unscanned.Count+t.Failed.Count > 0 || v.PartialRecords > 0
		}
	}
	return ctx.Err()
}

func groupPage[T any](items []T, offset *int, limit int) []T {
	out := []T{}
	left := messagePageBytes
	for *offset < len(items) && len(out) < limit {
		item := items[*offset]
		data, _ := json.Marshal(item)
		if len(data) > left {
			break
		}
		out = append(out, item)
		left -= len(data) + 1
		*offset++
	}
	return out
}

func (scan *extensionScan) page(ctx context.Context, out *extensionPage, limit int, rows []Exchange, r *recordingView) (bool, error) {
	if scan.fields != nil {
		report := *scan.fields
		report.Items = groupPage(report.Items, &scan.offset, limit)
		out.Fields = &report
		return scan.offset < report.Groups, nil
	}
	if scan.checks != nil {
		report := *scan.checks
		report.Items = groupPage(report.Items, &scan.offset, limit)
		out.Checks = &report
		return scan.offset < report.Groups, nil
	}
	if scan.tags != nil {
		report := *scan.tags
		report.Counts = groupPage(report.Counts, &scan.offset, limit)
		out.Tags = &report
		return scan.offset < report.Groups, nil
	}
	f := scan.feed
	result := &streamReport{f.Connections, f.Total, f.Retained, f.Count, f.truncated, []streamItem{}}
	out.Messages = result
	left, wire := historyReadBytes, messagePageBytes
	last := int32(-1)
	var x Exchange
	for scan.offset < len(f.matches) && len(result.Items) < limit {
		if err := ctx.Err(); err != nil {
			return false, err
		}
		pos := f.matches[scan.offset]
		if r == nil {
			x = rows[pos.row]
		} else if last != pos.row {
			x = Exchange{}
			h, err := r.frame(r.index.order[pos.row])
			if err == nil && h.payload > left {
				break
			}
			if err == nil {
				x, err = r.row(h)
			}
			if err != nil || x.Session != out.SessionID {
				return false, errReadDamaged
			}
			last = pos.row
			left -= h.payload
		}
		if int(pos.offset) >= len(x.Messages) {
			return false, errReadDamaged
		}
		m := summarizeMessage(&x, int(pos.offset), f.pattern)
		item := streamItem{x.ID, m.Index, m.At, m.Size, streamProtocol(&x), clipMessage(m.Kind, 128), m.Topic, clipMessage(m.Preview, 256), m.Outgoing, m.Partial}
		data, _ := json.Marshal(item)
		if len(data) > wire {
			break
		}
		wire -= len(data) + 1
		result.Items = append(result.Items, item)
		scan.offset++
	}
	return scan.offset < len(f.matches), nil
}

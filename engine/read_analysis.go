package main

import (
	"context"
	"slices"
	"sync"
	"time"

	"dev.axiomcap/engine/internal/query"
)

// Limit bounds each list of examples. It never bounds the population.
// References in the result share the instanceId and sessionId envelope.
type analysisQuery struct {
	recordsQuery
	IncludeContext bool       `json:"includeContext,omitempty"`
	Version        string     `json:"version,omitempty"`
	Ref            *recordRef `json:"ref,omitempty"`
}

type analysisPage struct {
	recordCoverage
	InstanceID        string          `json:"instanceId"`
	SessionID         string          `json:"sessionId"`
	Report            *analysisReport `json:"report,omitempty"`
	IncompleteReasons []string        `json:"incompleteReasons,omitempty"`
}

// Outcomes cover only matches. Partial content and encrypted connections
// can overlap any of the three outcome groups.
type analysisOutcomes struct {
	ConfirmedFailures    int `json:"confirmedFailures"`
	KnownNonFailures     int `json:"knownNonFailures"`
	Unknown              int `json:"unknown"`
	PartialRecords       int `json:"partialRecords"`
	EncryptedConnections int `json:"encryptedConnections"`
}

type analysisReport struct {
	Outcomes  analysisOutcomes   `json:"outcomes"`
	HTTP      int                `json:"http"`
	Failures  int                `json:"failures"`
	Messages  *int               `json:"messages,omitempty"`
	Findings  int                `json:"findings"`
	Start     int64              `json:"startMs"`
	Span      int64              `json:"spanMs"`
	Latency   query.Latency      `json:"latency"`
	Ranked    []query.Ranked     `json:"ranked"`
	Diagnosis query.Diagnosis    `json:"diagnosis"`
	Sites     *query.SiteSummary `json:"sites,omitempty"`
	Relations *query.Relations   `json:"relations,omitempty"`
}

type analysisProgress struct {
	recordCoverage
	outcomes analysisOutcomes
	samples  []*query.Sample
	links    []*query.Link
}

func (c readClient) analyzeRecords(ctx context.Context, q analysisQuery) (analysisPage, error) {
	if err := ctx.Err(); err != nil {
		return analysisPage{}, err
	}
	if !c.visible(q.SessionID) {
		return analysisPage{}, errReadMissing
	}
	if !q.valid() || q.Limit > 20 {
		return analysisPage{}, errReadInvalid
	}
	if q.Limit == 0 {
		q.Limit = 10
	}
	if q.Ref != nil {
		if q.Ref.InstanceID != c.e.reads.instance || q.Ref.SessionID != q.SessionID || q.Ref.RecordID == "" {
			return analysisPage{}, errReadMissing
		}
	}
	plan, err := c.compileFilter(q.Filter)
	if err != nil {
		return analysisPage{}, err
	}
	plan.needsOrigin = true
	if err := c.e.reads.acquire(ctx); err != nil {
		return analysisPage{}, err
	}
	defer c.e.reads.release()
	switch q.Source {
	case workingSet:
		if q.Cursor != "" {
			return analysisPage{}, errReadCursor
		}
		view := c.workingRows(q.SessionID, plan.searches())
		defer c.e.reads.releaseRows(view.rows)
		if q.Version != "" && q.Version != view.version {
			return analysisPage{}, errReadRevision
		}
		p := analysisProgress{recordCoverage: recordCoverage{
			pageInfo: pageInfo{Version: view.version, Total: len(view.rows)}, Source: workingSet, Evicted: view.evicted,
			Incomplete: view.evicted != nil && *view.evicted > 0, ScanComplete: true,
		}}
		for i := range view.rows {
			if err := ctx.Err(); err != nil {
				return analysisPage{}, err
			}
			var search func(*query.TextQuery) bool
			if plan.searches() {
				search = func(t *query.TextQuery) bool { return plan.find(view.exchanges[i], t) }
			}
			p.add(&view.rows[i], plan, search, q.Ref != nil)
		}
		page, err := c.report(ctx, q, p, plan.searches())
		if err == nil && q.IncludeContext {
			err = page.describeSites(ctx, view.rows, nil)
		}
		return page, err
	case closedHistory, liveHistory:
		return c.historyAnalysis(ctx, q, plan)
	default:
		return analysisPage{}, errReadScope
	}
}

func (p *analysisProgress) add(row *query.Row, plan recordPlan, search func(*query.TextQuery) bool, links bool) {
	p.Scanned++
	outcome := row.Outcome()
	if !outcome.Known {
		p.UnknownFailures++
	}
	if row.Partial {
		p.PartialRecords++
	}
	// Relationships span this session, even when the list selected only failures.
	if links {
		p.links = append(p.links, row.Link())
	}
	if plan.Match(row, outcome, search) {
		p.samples = append(p.samples, row.AnonymousSample(true))
		p.Matched++
		if !outcome.Known {
			p.outcomes.Unknown++
		}
		if row.Partial {
			p.outcomes.PartialRecords++
		}
		if row.Encrypted() {
			p.outcomes.EncryptedConnections++
		}
	}
}

// Preserve the original scan-wide coverage semantics, including the
// distinction between a partial preview and an incomplete text search.
func (p *analysisProgress) incompleteReasons(search bool) []string {
	var reasons []string
	if p.Incomplete {
		if p.Evicted != nil && *p.Evicted > 0 {
			reasons = append(reasons, "evicted")
		}
		if p.Missed != nil && *p.Missed > 0 {
			reasons = append(reasons, "recordingMissed")
		}
		if p.BodyMisses != nil && *p.BodyMisses > 0 {
			reasons = append(reasons, "bodyMisses")
		}
		if p.StreamsLimited {
			reasons = append(reasons, "streamsLimited")
		}
		if len(reasons) == 0 {
			reasons = append(reasons, "sourceGap")
		}
	}
	if p.Unreadable > 0 {
		reasons = append(reasons, "unreadable")
	}
	if p.UnknownFailures > 0 {
		reasons = append(reasons, "unknownOutcome")
	}
	if search && p.PartialRecords > 0 {
		reasons = append(reasons, "partialSearch")
	}
	return reasons
}

func (c readClient) report(ctx context.Context, q analysisQuery, p analysisProgress, search bool) (analysisPage, error) {
	page := analysisPage{recordCoverage: p.recordCoverage, InstanceID: c.e.reads.instance, SessionID: q.SessionID}
	page.IncompleteReasons = p.incompleteReasons(search)
	page.Incomplete = len(page.IncompleteReasons) != 0
	if p.Scanned < p.Total {
		return page, nil
	}
	rows := query.OrderSamples(p.samples, q.Filter)
	if err := ctx.Err(); err != nil {
		return analysisPage{}, err
	}
	overview := query.Summarize(rows, false, false, q.Limit)
	p.outcomes.ConfirmedFailures = overview.Failures
	p.outcomes.KnownNonFailures = p.Matched - overview.Failures - p.outcomes.Unknown
	out := &analysisReport{Outcomes: p.outcomes, HTTP: overview.HTTP, Failures: overview.Failures, Findings: overview.Findings,
		Start: overview.Start, Span: overview.Span, Latency: overview.Latency, Ranked: overview.Ranked, Diagnosis: query.Diagnose(rows, q.Limit)}
	out.Messages = &overview.Messages
	sites, err := query.GroupSites(ctx, rows, q.Limit)
	if err != nil {
		return analysisPage{}, err
	}
	out.Sites = &sites
	if q.Ref != nil {
		links, ok := query.Related(p.links, q.Ref.RecordID, q.Limit, true)
		if !ok {
			return analysisPage{}, errReadMissing
		}
		out.Relations = &links
	}
	page.Report = out
	return page, ctx.Err()
}

// Only unfinished archive scans survive a request. Keep at most three,
// jointly capped at maxFrames source positions, with no open files, raw
// targets, query text, bodies or references back into an Exchange.
type analysisScan struct {
	mu                   sync.Mutex
	key, token, clientID string
	total                int
	expires              time.Time
	timer                *time.Timer
	analysisProgress
}

func (s *readState) resumeAnalysis(key, token, clientID string) (*analysisScan, error) {
	if token == "" {
		return &analysisScan{key: key, clientID: clientID}, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, scan := range s.analyses {
		if scan.key == key && scan.token == token && time.Now().Before(scan.expires) {
			return scan, nil
		}
	}
	return nil, errReadCursor
}

func (s *readState) dropAnalysisToken(token string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.analyses = slices.DeleteFunc(s.analyses, func(scan *analysisScan) bool { return scan.token == token })
}

func (s *readState) dropAnalyses(clientID string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.dropLiveLocked(func(v *liveSnapshot) bool { return v.owner == clientID })
	s.extensions = slices.DeleteFunc(s.extensions, func(scan *extensionScan) bool {
		if scan.clientID != clientID {
			return false
		}
		scan.timer.Stop()
		return true
	})
	s.analyses = slices.DeleteFunc(s.analyses, func(scan *analysisScan) bool {
		if scan.clientID != clientID {
			return false
		}
		scan.timer.Stop()
		return true
	})
}

func (s *readState) saveAnalysis(scan *analysisScan, progress analysisProgress) string {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.analyses = slices.DeleteFunc(s.analyses, func(other *analysisScan) bool { return scan == other })
	if scan.timer != nil {
		scan.timer.Stop()
	}
	scan.token = ""
	if progress.Scanned == progress.Total {
		return ""
	}
	scan.analysisProgress = progress
	scan.total = progress.Total
	scan.token = uid()
	scan.expires = time.Now().Add(cursorTTL)
	token := scan.token
	scan.timer = time.AfterFunc(cursorTTL, func() { s.dropAnalysisToken(token) })
	total := scan.total
	for _, entry := range s.analyses {
		total += entry.total
	}
	for len(s.analyses) >= 3 || total > maxFrames && len(s.analyses) > 0 {
		oldest := s.analyses[0]
		oldest.timer.Stop()
		total -= oldest.total
		s.analyses = slices.Delete(s.analyses, 0, 1)
	}
	s.analyses = append(s.analyses, scan)
	return token
}

func (c readClient) historyAnalysis(ctx context.Context, q analysisQuery, plan recordPlan) (analysisPage, error) {
	r, err := c.openHistoryView(ctx, q.SessionID, q.Source, q.Version, q.Cursor)
	if err != nil {
		return analysisPage{}, err
	}
	defer r.close()
	if q.Version != "" && q.Version != r.version {
		return analysisPage{}, errReadRevision
	}
	key := readDigest("analysis", c.pageKey(q.recordsQuery, r.version), q.Ref, q.IncludeContext)
	state := &c.e.reads
	scan, err := state.resumeAnalysis(key, q.Cursor, c.clientID)
	if err != nil {
		return analysisPage{}, err
	}
	if !scan.mu.TryLock() {
		return analysisPage{}, errReadBusy
	}
	defer scan.mu.Unlock()
	if scan.token != q.Cursor {
		return analysisPage{}, errReadCursor
	}
	p := scan.analysisProgress
	if q.Cursor == "" {
		p.recordCoverage = r.coverage()
	}
	left := historyReadBytes
	for n := 0; n < historyReadRows && p.Scanned < p.Total; n++ {
		if err := ctx.Err(); err != nil {
			return analysisPage{}, err
		}
		h, err := r.frame(r.index.order[p.Scanned])
		if err == nil && h.payload > left {
			break
		}
		var row recordFacts
		var search func(*query.TextQuery) bool
		if err == nil {
			left -= h.payload
			row, search, err = r.candidate(h, q.SessionID, plan, false)
		}
		if err != nil {
			p.Scanned++
			p.Unreadable++
			continue
		}
		p.add((*query.Row)(&row), plan, search, q.Ref != nil)
	}
	p.ScanComplete = p.Scanned == p.Total && !r.index.partial && p.Unreadable == 0
	page, err := c.report(ctx, q, p, plan.searches())
	if err != nil {
		return analysisPage{}, err
	}
	if q.IncludeContext && page.Report != nil {
		if err := page.describeSites(ctx, nil, r); err != nil {
			return analysisPage{}, err
		}
	}
	if err := r.check(ctx); err != nil {
		return analysisPage{}, err
	}
	page.Next = state.saveAnalysis(scan, p)
	if err := ctx.Err(); err != nil {
		if page.Next != "" {
			state.dropAnalysisToken(page.Next)
		}
		return analysisPage{}, err
	}
	return page, nil
}

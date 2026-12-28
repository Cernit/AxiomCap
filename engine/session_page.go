package main

import (
	"context"
	"reflect"
	"regexp"
	"slices"
	"strings"
	"time"

	"dev.axiomcap/engine/internal/query"
)

const (
	listPageLimit = 120
	listViews     = 4
)
const (
	listMatch byte = 1 << iota
	listUnreadable
	listTagFailure
	listPartial
	listDirty
)

// Focus can be an absolute position (fast flings) or an ID (a reader
// staying on the same request while new requests are inserted above it).
type listQuery struct {
	Filter  query.Filter `json:"filter"`
	Through int64        `json:"through"`
	Focus   int          `json:"focus"`
	Anchor  string       `json:"anchor"`
	Limit   int          `json:"limit"`
	Exclude string       `json:"exclude"`
	Picker  bool         `json:"picker"`
	Within  string       `json:"within"`
	Options bool         `json:"options"`
}

type listRow struct {
	androidSummary
	Excerpt *searchHit `json:",omitempty"`
	Labels  []query.Tag
}

type listPage struct {
	Total, Failures, Matched, Scanned, Unreadable, TagFailures, Partial int
	Start, Focus, Newest                                                int
	Through                                                             int64
	More                                                                bool
	Rows                                                                []listRow
	IDs                                                                 []string            `json:",omitempty"`
	Choices                                                             map[string][]string `json:",omitempty"`
}

type listView struct {
	key                              string
	hits                             []uint32
	flags                            []byte
	dirty                            []uint32
	unreadable, tagFailures, partial int
	choices                          map[string]map[string]bool
	labels                           map[uint32]query.RowTags
}

func (v *listView) invalidate(pos uint32) {
	if int(pos) >= len(v.flags) || v.flags[pos]&listDirty != 0 {
		return
	}
	v.flags[pos] |= listDirty
	v.dirty = append(v.dirty, pos)
}

func (b *listBook) view(key string) *listView {
	var v *listView
	for i, old := range b.views {
		if old.key == key {
			v = old
			b.views = slices.Delete(b.views, i, i+1)
			break
		}
	}
	if v == nil {
		v = &listView{key: key, flags: make([]byte, 0, len(b.slots)), hits: make([]uint32, 0, len(b.slots))}
		if len(b.views) >= listViews {
			b.views = slices.Delete(b.views, 0, 1)
		}
	}
	b.views = append(b.views, v)
	return v
}

type listPlan struct {
	listQuery
	plan, within     *query.Plan
	labels           map[string]query.RowTags
	plugins          tagPlan
	simple, needTags bool
	inline, text     *regexp.Regexp
}

func (e *Engine) listPlan(q listQuery) (listPlan, error) {
	p := listPlan{listQuery: q, plugins: e.plugins.tagPlan(), labels: make(map[string]query.RowTags)}
	f := q.Filter
	if q.Limit < 0 || q.Limit > listPageLimit || q.Focus < 0 || q.Through < 0 || len(q.Within) > 1024 {
		return p, errReadInvalid
	}
	// The four sort orders and tabs use only numeric index keys.
	basic := f
	basic.Category, basic.Order = "", ""
	if len(basic.Methods) == 0 {
		basic.Methods = nil
	}
	if len(basic.Protocols) == 0 {
		basic.Protocols = nil
	}
	p.simple = reflect.ValueOf(basic).IsZero() && q.Within == "" && !q.Picker && !q.Options
	var err error
	p.plan, err = query.Compile(f, query.Results{Tags: p.labels})
	if err != nil {
		return p, errReadInvalid
	}
	if q.Within != "" {
		p.within, err = query.Compile(query.Filter{Query: q.Within}, query.Results{Tags: p.labels})
		if err != nil {
			return p, errReadInvalid
		}
	}
	if f.Inline {
		p.inline, err = (searchOptions{Term: strings.TrimSpace(f.Query), Scope: "all"}).compile()
		if err != nil {
			return p, err
		}
	}
	if t := f.Text; t != nil {
		p.text, err = (searchOptions{Term: t.Term, Scope: t.Scope, CaseSensitive: t.CaseSensitive, Regex: t.Regex}).compile()
		if err != nil {
			return p, err
		}
	}
	p.needTags = len(p.plugins.plugins) > 0 && (f.Tags != nil || f.Query != "" || q.Within != "" ||
		f.Text != nil && (f.Text.Scope == "tags" || f.Text.Scope == "all"))
	return p, nil
}

func (p *listPlan) key() string {
	return readDigest(p.Filter, p.Through, p.Within, p.Exclude, p.Picker, p.Options, p.plugins.version)
}

func (p *listPlan) test(x Exchange, tags query.RowTags) bool {
	if p.Picker && x.Ticket != "" {
		return false
	}
	row := query.Row(x.queryFacts())
	if p.needTags {
		p.labels[row.ID] = tags
		defer delete(p.labels, row.ID)
	}
	if p.within != nil && !p.within.Match(&row, row.Outcome(), nil) {
		return false
	}
	if t := p.Filter.Text; t != nil && t.Negative && tags.Failed && (t.Scope == "all" || t.Scope == "tags") {
		return false
	}
	return p.plan.Match(&row, row.Outcome(), func(t *query.TextQuery) bool {
		if t == nil {
			return findInExchange(x, "all", p.inline, nil) != nil
		}
		return findInExchange(x, t.Scope, p.text, tagTexts(tags)) != nil
	})
}

func (p *listPlan) excerpt(x Exchange, tags query.RowTags) *searchHit {
	if t := p.Filter.Text; t != nil && !t.Negative {
		if hit := findInExchange(x, t.Scope, p.text, tagTexts(tags)); hit != nil {
			return hit
		}
	}
	if p.inline != nil {
		return findInExchange(x, "all", p.inline, tagTexts(tags))
	}
	return nil
}

func (v *listView) addChoice(name, value string) {
	if value == "" {
		return
	}
	if v.choices == nil {
		v.choices = make(map[string]map[string]bool)
	}
	if v.choices[name] == nil {
		v.choices[name] = make(map[string]bool)
	}
	choices := v.choices[name]
	if len(choices) < 512 && len(value) <= 256 {
		choices[value] = true
	}
}

func (s *listSource) evaluate(ctx context.Context, e *Engine, p *listPlan, v *listView, pos uint32) (byte, int, error) {
	m := s.slots[pos]
	if !s.available(pos) || p.Through != 0 && m.Serial > p.Through || m.id == p.Exclude {
		return 0, 0, nil
	}
	if p.simple {
		if p.Filter.Category == "http" && !m.HTTP || p.Filter.Category == "connections" && m.HTTP ||
			p.Filter.Category == "failures" && !m.Failure {
			return 0, 0, nil
		}
		return listMatch, 0, nil
	}
	x, err := s.read(pos)
	if err != nil {
		return listUnreadable, 0, nil
	}
	if x.Origin == "" && x.Request != nil || x.ResponseType == "" && x.Response != nil {
		x.describeHistory()
	}
	if p.Options {
		v.addChoice("apps", x.App)
		v.addChoice("methods", x.Method)
		v.addChoice("mime", x.ResponseType)
		row := query.Row(x.queryFacts())
		for _, tag := range row.Protocols() {
			v.addChoice("protocols", tag)
		}
	}
	var tags query.RowTags
	var flags byte
	if p.needTags {
		tags, err = e.rowTags(ctx, p.plugins, x)
		if err != nil {
			return 0, 0, err
		}
		if tags.Failed {
			flags |= listTagFailure
		}
	}
	if x.Partial {
		flags |= listPartial
	}
	delete(v.labels, pos)
	if p.test(x, tags) {
		flags |= listMatch
		// Reuse recent results for snippets without caching every label in
		// a long session. Visible rows outside this cache load asynchronously.
		if p.needTags {
			if len(v.labels) >= 2*listPageLimit {
				clear(v.labels)
			}
			if v.labels == nil {
				v.labels = make(map[uint32]query.RowTags)
			}
			v.labels[pos] = tags
		}
	}
	return flags, x.weight(), nil
}

func (v *listView) account(flags byte, delta int) {
	if flags&listUnreadable != 0 {
		v.unreadable += delta
	}
	if flags&listTagFailure != 0 {
		v.tagFailures += delta
	}
	if flags&listPartial != 0 {
		v.partial += delta
	}
}

func (m listStamp) key(order string) query.Key {
	k := query.Key{At: m.at}
	if order == "size" {
		k.Value = m.size
	} else if order == "duration" {
		k.Value = m.Duration
	}
	return k
}

func (s *listSource) sort(v *listView, order string) {
	slices.SortFunc(v.hits, func(a, b uint32) int {
		x, y := s.slots[a], s.slots[b]
		ka, kb := x.key(order), y.key(order)
		if ka == kb && x.Serial != y.Serial {
			if (x.Serial < y.Serial) == (order == "oldest") {
				return -1
			}
			return 1
		}
		return ka.Compare(kb, a, b, order == "oldest")
	})
}

// One slice of an expensive search at a time. The caller may switch
// conditions or abandon a search between calls. Keep only matching
// positions. Recover excerpts for the requested page, never all hits.
func (s *listSource) scan(ctx context.Context, e *Engine, p *listPlan, v *listView) error {
	changed := len(v.dirty) > 0
	if changed {
		v.hits = slices.DeleteFunc(v.hits, func(i uint32) bool { return v.flags[i]&listDirty != 0 })
	}
	before := len(v.hits)
	defer func() {
		if changed || len(v.hits) > before {
			s.sort(v, p.Filter.Order)
		}
	}()
	stop := time.Now().Add(90 * time.Millisecond)
	used, steps := 0, 0
	for len(v.dirty) > 0 || len(v.flags) < len(s.slots) {
		if err := ctx.Err(); err != nil {
			return err
		}
		if !p.simple && steps > 0 && (used >= historyReadBytes || steps >= historyReadRows || time.Now().After(stop)) {
			break
		}
		pos := uint32(len(v.flags))
		// Alternate updates with unscanned positions so a stream of
		// progress events cannot starve older search results.
		dirty := len(v.dirty) > 0 && (int(pos) == len(s.slots) || steps%2 == 1)
		if dirty {
			pos = v.dirty[0]
		}
		flags, cost, err := s.evaluate(ctx, e, p, v, pos)
		if err != nil {
			return err
		}
		if dirty {
			v.account(v.flags[pos], -1)
			v.dirty = v.dirty[1:]
			v.flags[pos] = flags
		} else {
			v.flags = append(v.flags, flags)
		}
		v.account(flags, 1)
		if flags&listMatch != 0 {
			v.hits = append(v.hits, pos)
		}
		used += cost
		steps++
	}
	return nil
}

func (s *listSource) page(ctx context.Context, e *Engine, p *listPlan, ids bool) (listPage, error) {
	result := listPage{Through: s.revision, Unreadable: s.unreadable, Rows: []listRow{}}
	q := p.listQuery
	v := s.view(p.key())
	if err := s.scan(ctx, e, p, v); err != nil {
		return result, err
	}
	result.Scanned = len(v.flags) - len(v.dirty)
	result.More = result.Scanned < len(s.slots)
	result.Matched = len(v.hits)
	result.Unreadable += v.unreadable
	result.Partial, result.TagFailures = v.partial, v.tagFailures
	for i, m := range s.slots {
		if m.offset < 0 && !s.available(uint32(i)) {
			continue
		}
		if q.Through > 0 && m.Serial > q.Through {
			continue
		}
		result.Total++
		if m.Failure {
			result.Failures++
		}
	}
	if q.Options {
		result.Choices = make(map[string][]string)
		for k, values := range v.choices {
			for value := range values {
				result.Choices[k] = append(result.Choices[k], value)
			}
			slices.Sort(result.Choices[k])
		}
	}
	if ids {
		if result.More {
			return result, nil
		}
		for _, pos := range v.hits {
			result.IDs = append(result.IDs, s.slots[pos].id)
		}
		return result, nil
	}
	if q.Limit == 0 || len(v.hits) == 0 {
		return result, nil
	}
	switch q.Filter.Order {
	case "oldest":
		result.Newest = len(v.hits) - 1
	case "duration", "size":
		for i, pos := range v.hits {
			first := v.hits[result.Newest]
			x, y := s.slots[pos], s.slots[first]
			if x.at > y.at || x.at == y.at && (x.Serial > y.Serial || x.Serial == y.Serial && pos > first) {
				result.Newest = i
			}
		}
	}
	result.Focus = min(q.Focus, len(v.hits)-1)
	if pos, ok := s.byID[q.Anchor]; ok {
		if i := slices.Index(v.hits, pos); i >= 0 {
			result.Focus = i
		}
	}
	result.Start = max(0, min(result.Focus-q.Limit/3, len(v.hits)-q.Limit))
	end := min(result.Start+q.Limit, len(v.hits))
	for _, pos := range v.hits[result.Start:end] {
		if err := ctx.Err(); err != nil {
			return result, err
		}
		x, err := s.read(pos)
		if err != nil {
			result.Unreadable++
			result.Rows = append(result.Rows, listRow{androidSummary: androidSummary{Summary: Summary{
				ID: s.slots[pos].id, Session: s.session, At: s.slots[pos].at, State: "记录损坏", Partial: true}}})
			continue
		}
		if x.Origin == "" && x.Request != nil || x.ResponseType == "" && x.Response != nil {
			x.describeHistory()
		}
		facts := query.Row(x.queryFacts())
		x.DeliveredCode = facts.DeliveredCode
		row := listRow{androidSummary: androidSummary{x.changedAt, x.Summary, facts.Protocols(), facts.HTTP(), facts.Outcome().IsFailure, facts.Encrypted()}}
		tags := v.labels[pos]
		row.Labels = tags.Labels
		row.Excerpt = p.excerpt(x, tags)
		result.Rows = append(result.Rows, row)
	}
	if e.plugins.currentTags() != p.plugins.version {
		return result, errReadRevision
	}
	return result, nil
}

func (e *Engine) browseSession(cmd command) (any, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if cmd.Op == "sessionDetail" || cmd.Op == "sessionTargets" {
		return e.readList(ctx, cmd, nil)
	}
	var q listQuery
	if !decodeBounded(cmd.Read, &q, maxLocalQuery) {
		return nil, errReadInvalid
	}
	p, err := e.listPlan(q)
	if err != nil {
		return nil, err
	}
	if !p.needTags {
		return e.readList(ctx, cmd, &p)
	}
	// Wait for the plugin slot outside the browser lock. Other tag
	// scans must not stall opening a detail or scrolling a plain list.
	var out any
	err = e.tagJobs.run(ctx, "", func(ctx context.Context) error {
		var readErr error
		out, readErr = e.readList(ctx, cmd, &p)
		return readErr
	})
	return out, err
}

func (e *Engine) readList(ctx context.Context, cmd command, plan *listPlan) (any, error) {
	e.browser.mu.Lock()
	defer e.browser.mu.Unlock()
	s, err := e.openList(ctx, cmd.Path, cmd.Session)
	if err != nil {
		return nil, err
	}
	defer s.close()
	var out any
	if cmd.Op == "sessionTargets" {
		out, err = s.targets(cmd.Read)
	} else if cmd.Op == "sessionDetail" {
		out, err = s.detail(cmd.ID)
	} else {
		out, err = s.page(ctx, e, plan, cmd.Op == "sessionIDs")
	}
	if err == nil {
		err = s.check(ctx)
	}
	return out, err
}

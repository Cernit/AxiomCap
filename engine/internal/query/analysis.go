package query

import (
	"cmp"
	"context"
	"crypto/sha256"
	"slices"
	"strings"
	"unicode/utf16"
)

// Sample retains no payload, notes, tickets or script output. For paged
// analysis even the site keys are fixed-size, opaque equality keys.
type Sample struct {
	ID                          string
	site                        Site
	at, duration, elapsed, size int64
	code, messages, findings    int
	http, failure, measured     bool
	groups                      uint32
}

// Only these fixed names may be reported. An arbitrary TLS reason from an
// imported record must never become a public field name.
var recordGroups = [...]string{"captured", "parsed", "https", "http", "failure", "unknownApp", "partial", "skipped", "tls"}
var tlsReasons = [...]string{
	"handshake", "ca", "owner", "sni", "alpn", "scope", "excluded", "bypass", "auto_bypass", "target", "readonly", "otherTLS",
}

var groups = slices.Concat(recordGroups[:], tlsReasons[:])

func (r *Row) diagnosis(http, failure bool) uint32 {
	if IsReplay(r.Parent, r.Source) {
		return 0
	}
	var mask uint32
	for i, yes := range [len(recordGroups)]bool{true, http, http && strings.HasPrefix(r.Protocol, "HTTPS/"),
		http && strings.HasPrefix(r.Protocol, "HTTP/"), failure && r.TLSReason != "handshake",
		r.App == "", r.Partial, r.Skipped, r.TLSReason != ""} {
		if yes {
			mask |= 1 << i
		}
	}
	if r.TLSReason != "" {
		i := slices.Index(tlsReasons[:], r.TLSReason)
		if i < 0 {
			i = len(tlsReasons) - 1
		}
		mask |= 1 << (len(recordGroups) + i)
	}
	return mask
}

func (r *Row) Measured() bool {
	return !r.TimingMissing && r.Source != "离线明文" && !r.Simulated && !r.Pending &&
		r.Code >= 200 && (r.State == "已完成" || r.State == "已修改") && r.Duration >= 0
}

func (r *Row) Sample() *Sample {
	http, failure := r.HTTP(), r.Outcome().IsFailure
	s := Sample{ID: r.ID, at: r.At, size: r.Size, duration: r.Duration, elapsed: max(0, r.Duration) + max(0, r.WaitMs),
		code: r.ClientCode(), messages: r.MessageCount, findings: r.FindingCount, http: http,
		failure: failure, measured: r.Measured(), groups: r.diagnosis(http, failure)}
	if r.Origin != "" && r.Method != "" {
		path, _, _ := strings.Cut(r.Path, "?")
		s.site = Site{r.Origin, r.Method, path}
	}
	return &s
}

func digest(s string) string {
	h := sha256.Sum256([]byte(s))
	return string(h[:16])
}

// Remote grants allow equality testing, never disclosure of a path, origin
// or even their hashes. Only a representative record ID identifies a group.
func (r *Row) AnonymousSample(targets bool) *Sample {
	s := r.Sample()
	if !targets {
		s.site = Site{}
	} else if s.site.Origin != "" {
		s.site = Site{Origin: digest(s.site.Origin), Path: digest(digest(s.site.Method) + s.site.Path)}
	}
	return s
}

// Both sources supply first-observation order before applying the same
// ordering rules as records_list. Sort positions to avoid moving large rows.
func OrderSamples(rows []*Sample, f Filter) []*Sample {
	keys := make([]Key, len(rows))
	positions := make([]uint32, len(rows))
	for i := range rows {
		positions[i] = uint32(i)
		keys[i] = f.Key(&Row{At: rows[i].at, Duration: rows[i].duration, Size: rows[i].size})
	}
	f.Sort(positions, keys)
	out := make([]*Sample, len(rows))
	for i, pos := range positions {
		out[i] = rows[pos]
	}
	return out
}

type Latency struct {
	Count   int    `json:"count"`
	P50     *int64 `json:"p50Ms"`
	P95     *int64 `json:"p95Ms"`
	Longest *int64 `json:"longestMs"`
}

// Nearest rank on the full multiset, including zeroes and repeated values.
func latency(n int, at func(int) int64) Latency {
	if n == 0 {
		return Latency{}
	}
	return Latency{n, new(at((n*50+99)/100 - 1)), new(at((n*95+99)/100 - 1)), new(at(n - 1))}
}

type Group struct {
	Count int      `json:"count"`
	IDs   []string `json:"ids"`
}

func (g *Group) add(id string, limit int) {
	g.Count++
	if len(g.IDs) < limit {
		g.IDs = append(g.IDs, id)
	}
}

type Diagnosis map[string]Group

func Diagnose(rows []*Sample, limit int) Diagnosis {
	d := make(Diagnosis)
	for i := range rows {
		for j, name := range groups {
			if rows[i].groups&(1<<j) != 0 {
				g := d[name]
				g.add(rows[i].ID, limit)
				d[name] = g
			}
		}
	}
	return d
}

type Ranked struct {
	ID       string `json:"id"`
	Duration int64  `json:"durationMs"`
}

type Overview struct {
	HTTP     int      `json:"http"`
	Failures int      `json:"failures"`
	Messages int      `json:"messages"`
	Findings int      `json:"findings"`
	Start    int64    `json:"startMs"`
	Span     int64    `json:"spanMs"`
	Latency  Latency  `json:"latency"`
	Ranked   []Ranked `json:"ranked"`
	Timeline []string `json:"timeline,omitempty"`
}

// Overview includes every HTTP row. The detailed waterfall historically
// requires an identified origin and method; it ranks ties in waterfall order.
// Both orderings preserve the input order for identical keys.
func Summarize(rows []*Sample, waterfall, timeline bool, limit int) Overview {
	out := Overview{Ranked: []Ranked{}}
	order := make([]int, 0, len(rows))
	for i := range rows {
		r := rows[i]
		if waterfall && r.site.Origin == "" {
			continue
		}
		if r.failure {
			out.Failures++
		}
		out.Messages += r.messages
		out.Findings += r.findings
		if waterfall || r.http {
			if len(order) == 0 || r.at < out.Start {
				out.Start = r.at
			}
			order = append(order, i)
		}
	}
	out.HTTP = len(order)
	if timeline {
		slices.SortFunc(order, func(a, b int) int { return cmp.Or(cmp.Compare(rows[a].at, rows[b].at), cmp.Compare(a, b)) })
		out.Timeline = make([]string, 0, len(order))
	}
	measured := order[:0]
	for _, i := range order {
		r := rows[i]
		out.Span = max(out.Span, r.at-out.Start+r.elapsed)
		if timeline {
			out.Timeline = append(out.Timeline, r.ID)
		}
		if r.measured {
			measured = append(measured, i)
		}
	}
	slices.SortFunc(measured, func(a, b int) int {
		if n := cmp.Compare(rows[b].duration, rows[a].duration); n != 0 {
			return n
		}
		if waterfall && rows[a].at != rows[b].at {
			return cmp.Compare(rows[a].at, rows[b].at)
		}
		return cmp.Compare(a, b)
	})
	n := len(measured)
	out.Latency = latency(n, func(i int) int64 { return rows[measured[n-1-i]].duration })
	for _, i := range measured[:min(n, limit)] {
		out.Ranked = append(out.Ranked, Ranked{rows[i].ID, rows[i].duration})
	}
	return out
}

type Route struct {
	Group
	Failures int     `json:"failures"`
	Slowest  int64   `json:"slowestMs"`
	Codes    []int   `json:"codes"`
	Latency  Latency `json:"latency"`
	Scope    Site    `json:"scope"`
}

type Origin struct {
	Count    int     `json:"count"`
	Failures int     `json:"failures"`
	Routes   []Route `json:"routes"`
	origin   string
}

// String.compareTo on Android compares UTF-16 code units.
func lexical(a, b string) int {
	if a == b {
		return 0
	}
	if strings.IndexFunc(a, func(r rune) bool { return r > 0xffff }) < 0 && strings.IndexFunc(b, func(r rune) bool { return r > 0xffff }) < 0 {
		return cmp.Compare(a, b)
	}
	return slices.Compare(utf16.Encode([]rune(a)), utf16.Encode([]rune(b)))
}

func summarizeRoute(rows []*Sample, indices []int, limit int, codes bool) Route {
	var scratch [16]int64
	route := Route{Scope: rows[indices[0]].site, Slowest: rows[indices[0]].duration, Codes: []int{}}
	times := scratch[:0]
	for _, i := range indices {
		r := rows[i]
		route.add(r.ID, limit)
		if r.failure {
			route.Failures++
		}
		if r.measured {
			times = append(times, r.duration)
		}
		route.Slowest = max(route.Slowest, r.duration)
		if codes && r.code > 0 {
			route.Codes = append(route.Codes, r.code)
		}
	}
	slices.Sort(route.Codes)
	route.Codes = slices.Compact(route.Codes)
	slices.Sort(times)
	route.Latency = latency(len(times), func(i int) int64 { return times[i] })
	return route
}

// Site search applies to a route as a whole. Only '?' separates the path;
// encoded slashes, repeated separators, trailing slashes and ports survive.
func Sites(ctx context.Context, rows []*Sample, term string, errorsFirst bool, limit int) ([]Origin, error) {
	term = fold(strings.TrimSpace(term))
	bySite := make(map[Site][]int)
	for i := range rows {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		key := rows[i].site
		if key.Origin != "" {
			bySite[key] = append(bySite[key], i)
		}
	}
	origins := make(map[string]int)
	sites := []Origin{}
	for key, indices := range bySite {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if term != "" && !strings.Contains(fold(key.Origin), term) && !strings.Contains(fold(key.Method+" "+key.Path), term) {
			continue
		}
		route := summarizeRoute(rows, indices, limit, true)
		pos, ok := origins[key.Origin]
		if !ok {
			pos = len(sites)
			origins[key.Origin] = pos
			sites = append(sites, Origin{origin: key.Origin})
		}
		site := &sites[pos]
		site.Count += route.Count
		site.Failures += route.Failures
		site.Routes = append(site.Routes, route)
	}
	counts := func(af, bf, ac, bc int) int {
		if errorsFirst && af != bf {
			return cmp.Compare(bf, af)
		}
		return cmp.Compare(bc, ac)
	}
	for i := range sites {
		slices.SortFunc(sites[i].Routes, func(a, b Route) int {
			if n := counts(a.Failures, b.Failures, a.Count, b.Count); n != 0 {
				return n
			}
			if n := lexical(a.Scope.Path, b.Scope.Path); n != 0 {
				return n
			}
			return lexical(a.Scope.Method, b.Scope.Method)
		})
	}
	slices.SortFunc(sites, func(a, b Origin) int {
		if n := counts(a.Failures, b.Failures, a.Count, b.Count); n != 0 {
			return n
		}
		return lexical(a.origin, b.origin)
	})
	return sites, ctx.Err()
}

func ByLatency(sites []Origin) []Route {
	routes := []Route{}
	for _, site := range sites {
		routes = append(routes, site.Routes...)
	}
	slices.SortStableFunc(routes, func(a, b Route) int {
		p95 := func(r Route) int64 {
			if r.Latency.P95 == nil {
				return -1
			}
			return *r.Latency.P95
		}
		return cmp.Or(cmp.Compare(p95(b), p95(a)), cmp.Compare(b.Count, a.Count))
	})
	return routes
}

// A large archive may contain a distinct route per request. Keep only the
// leading groups and a permutation, not a tree with a slice per URL.
type OriginSummary struct {
	ID       string `json:"id"`
	Count    int    `json:"count"`
	Failures int    `json:"failures"`
	Routes   int    `json:"routes"`
	Host     string `json:"host,omitempty"`
}
type RouteSummary struct {
	ID        string  `json:"id"`
	OriginID  string  `json:"originId"`
	Count     int     `json:"count"`
	Failures  int     `json:"failures"`
	Latency   Latency `json:"latency"`
	Host      string  `json:"host,omitempty"`
	Method    string  `json:"method,omitempty"`
	Path      string  `json:"path,omitempty"`
	Masked    bool    `json:"masked,omitempty"`
	Truncated bool    `json:"truncated,omitempty"`
}
type SiteSummary struct {
	ContextIncomplete bool            `json:"contextIncomplete,omitempty"`
	Origins           int             `json:"origins"`
	Routes            int             `json:"routes"`
	TopSites          []OriginSummary `json:"topSites"`
	TopRoutes         []RouteSummary  `json:"topRoutes"`
}

func leading[T any](items []T, item T, limit int, compare func(T, T) int) []T {
	i, _ := slices.BinarySearchFunc(items, item, compare)
	if i >= limit {
		return items
	}
	if len(items) == limit {
		items = items[:limit-1]
	}
	return slices.Insert(items, i, item)
}

func GroupSites(ctx context.Context, rows []*Sample, limit int) (SiteSummary, error) {
	out := SiteSummary{TopSites: []OriginSummary{}, TopRoutes: []RouteSummary{}}
	order := make([]int, 0, len(rows))
	for i := range rows {
		if rows[i].site.Origin != "" {
			order = append(order, i)
		}
	}
	slices.SortFunc(order, func(a, b int) int {
		x, y := rows[a].site, rows[b].site
		return cmp.Or(cmp.Compare(x.Origin, y.Origin), cmp.Compare(x.Path, y.Path), cmp.Compare(x.Method, y.Method), cmp.Compare(a, b))
	})
	for len(order) > 0 {
		key := rows[order[0]].site.Origin
		site := OriginSummary{ID: rows[order[0]].ID}
		for len(order) > 0 && rows[order[0]].site.Origin == key {
			if err := ctx.Err(); err != nil {
				return SiteSummary{}, err
			}
			end := 1
			for end < len(order) && rows[order[end]].site == rows[order[0]].site {
				end++
			}
			route := summarizeRoute(rows, order[:end], 1, false)
			site.Count += route.Count
			site.Failures += route.Failures
			site.Routes++
			item := RouteSummary{ID: route.IDs[0], OriginID: site.ID, Count: route.Count, Failures: route.Failures, Latency: route.Latency}
			out.TopRoutes = leading(out.TopRoutes, item, limit, func(a, b RouteSummary) int {
				return cmp.Or(cmp.Compare(b.Count, a.Count), cmp.Compare(a.ID, b.ID))
			})
			order = order[end:]
		}
		out.Origins++
		out.Routes += site.Routes
		out.TopSites = leading(out.TopSites, site, limit, func(a, b OriginSummary) int {
			return cmp.Or(cmp.Compare(b.Count, a.Count), cmp.Compare(a.ID, b.ID))
		})
	}
	return out, ctx.Err()
}

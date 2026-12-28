package query

import (
	"bytes"
	"cmp"
	"context"
	"errors"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

// Row contains only immutable query inputs. It never owns headers, bodies,
// engine tickets or references to an exchange.
type Row struct {
	ID, Session, Parent, Source, App, IP, Host, Protocol, Method, Path string
	State, RuleName, RequestAction, ResponseAction, Connection         string
	Transport, Application, ALPN, UpstreamProtocol, StreamID           string
	GRPCStatus, Comment, Highlight, ResponseType, Origin               string
	Code, DeliveredCode                                                int
	At, Duration, Size                                                 int64
	TimingMissing, Partial, CanReplay, HasParameters, Breakpoint       bool
	Port, MessageCount, FindingCount                                   int
	TLSReason                                                          string
	WaitMs                                                             int64
	Pending, Simulated, Skipped, LargeBody                             bool
}

// The first request composed in Repeater has no captured parent, but
// belongs to the same filter and statistics as subsequent sends.
const RepeaterSource = "重发器"

func IsReplay(parent, source string) bool { return parent != "" || source == RepeaterSource }

func (r *Row) HTTP() bool {
	return strings.TrimSpace(r.Method) != "" || r.Source == "离线明文"
}

func (r *Row) Encrypted() bool {
	return !r.HTTP() && (r.Protocol == "TLS" || r.Protocol == "DTLS" || r.Protocol == "QUIC")
}

// Protocols reports all layers, in display order, including aliases used by
// older recordings. HTTP/3 with DoH belongs to five different filters.
func (r *Row) Protocols() []string {
	return r.appendProtocols(nil)
}

func (r *Row) hasProtocol(match func(string) bool) bool {
	// At most five tags for HTTP/3 + QUIC + DoH + DNS. Reuse stack
	// storage when the tags are tested but do not leave the scan.
	var tags [5]string
	return slices.ContainsFunc(r.appendProtocols(tags[:0]), match)
}

func (r *Row) appendProtocols(tags []string) []string {
	add := func(value string) {
		if strings.TrimSpace(value) != "" && !slices.Contains(tags, value) {
			tags = append(tags, value)
		}
	}
	proto, version, _ := strings.Cut(r.Protocol, "/")
	if r.HTTP() {
		add("HTTP")
		major, _, _ := strings.Cut(version, ".")
		switch major {
		case "1":
			add("HTTP/1.x")
		case "2":
			add("HTTP/2")
		case "3":
			add("HTTP/3")
			add("QUIC")
		}
	} else {
		add(proto)
	}
	add(r.Application)
	for _, tag := range tags {
		switch tag {
		case "DoH", "DoT", "DoQ", "mDNS", "LLMNR":
			add("DNS")
			return tags
		}
	}
	return tags
}

func (r *Row) ClientCode() int {
	if r.DeliveredCode > 0 {
		return r.DeliveredCode
	}
	return r.Code
}

type Outcome struct {
	GRPCStatus    int
	HasGRPCStatus bool
	IsFailure     bool
	Known         bool
}

// The delivery class and the upstream failure predicate are independent.
// A missing outcome is neither a confirmed success nor a failure.
func (r *Row) Outcome() Outcome {
	var o Outcome
	if r.GRPCStatus != "" {
		if n, err := strconv.ParseInt(r.GRPCStatus, 10, 32); err == nil {
			o.GRPCStatus, o.HasGRPCStatus = int(n), true
		}
	}
	o.IsFailure = r.Code >= 400 && r.Code <= 599 || o.GRPCStatus != 0 ||
		strings.HasSuffix(r.State, "失败") || r.State == "请求不完整" || r.State == "响应不完整" ||
		r.State == "交付中断" || r.State == "请求无效"
	rpc := r.Application == "gRPC" || r.Application == "gRPC-Web" || r.GRPCStatus != ""
	o.Known = o.IsFailure || o.HasGRPCStatus || !rpc && r.ClientCode() >= 100 && r.ClientCode() <= 599
	return o
}

type Site struct {
	Origin string `json:"origin"`
	Method string `json:"method,omitempty"`
	Path   string `json:"path,omitempty"`
}

func (s Site) matches(r *Row, path string) bool {
	if s.Origin != r.Origin {
		return false
	}
	if s.Method == "" {
		return strings.HasPrefix(path, s.Path)
	}
	return s.Method == r.Method && s.Path == path
}

type TagKey struct {
	PluginID string `json:"pluginId"`
	Text     string `json:"text"`
}

type Tag struct {
	TagKey
	Source string `json:"source"`
	Color  string `json:"color,omitempty"`
}

type RowTags struct {
	Labels []Tag `json:"labels"`
	Failed bool  `json:"failed"`
}

type TagFilter struct {
	Keys   []TagKey `json:"keys,omitempty"`
	Tagged bool     `json:"tagged"`
}

type TextQuery struct {
	Term          string `json:"term"`
	Scope         string `json:"scope"`
	CaseSensitive bool   `json:"caseSensitive,omitempty"`
	Regex         bool   `json:"regex,omitempty"`
	Negative      bool   `json:"negative,omitempty"`
}

// Filter is the common, serializable definition. Nil scope means no scope
// filter, whereas an explicitly empty list has no active rules and matches
// nothing. Relative windows require a caller-supplied, stable clock.
type Filter struct {
	UpstreamCode   *int       `json:"upstreamCode,omitempty"`
	ClientCode     *int       `json:"clientCode,omitempty"`
	GRPCStatus     *int       `json:"grpcStatus,omitempty"`
	IsFailure      *bool      `json:"isFailure,omitempty"`
	SinceMs        int64      `json:"sinceMs,omitempty"`
	UntilMs        int64      `json:"untilMs,omitempty"`
	Minutes        int        `json:"minutes,omitempty"`
	NowMs          int64      `json:"nowMs,omitempty"`
	TimeZone       string     `json:"timeZone,omitempty"`
	Category       string     `json:"category,omitempty"`
	Order          string     `json:"order,omitempty"`
	Query          string     `json:"query,omitempty"`
	Target         string     `json:"target,omitempty"`
	Host           string     `json:"host,omitempty"`
	ExactHost      bool       `json:"exactHost,omitempty"`
	Methods        []string   `json:"methods,omitempty"`
	Protocols      []string   `json:"protocols,omitempty"`
	Status         int        `json:"status,omitempty"`
	Content        string     `json:"content,omitempty"`
	Breakpoint     bool       `json:"breakpoint,omitempty"`
	Annotation     string     `json:"annotation,omitempty"`
	Mime           string     `json:"mime,omitempty"`
	Site           *Site      `json:"site,omitempty"`
	Scope          *[]Rule    `json:"scope,omitempty"`
	WithResponse   bool       `json:"withResponse,omitempty"`
	WithParameters bool       `json:"withParameters,omitempty"`
	HideStatic     bool       `json:"hideStatic,omitempty"`
	MinMillis      int64      `json:"minMillis,omitempty"`
	MinBytes       int64      `json:"minBytes,omitempty"`
	Tags           *TagFilter `json:"tags,omitempty"`
	Text           *TextQuery `json:"text,omitempty"`
	Inline         bool       `json:"inline,omitempty"`
}

// Results are point-in-time evidence supplied by the local workspace. Nil
// TextIDs means no fixed search. An empty set MUST remain a restriction.
// Inline hits only extend keyword matching. None bypass other predicates.
type Results struct {
	WithinIDs []string           `json:"withinIds"`
	TextIDs   []string           `json:"textIds"`
	InlineIDs []string           `json:"inlineIds"`
	Tags      map[string]RowTags `json:"tags"`
}

// A Plan belongs to one scan. Its small origin cache is never shared with
// another client or retained as part of a cursor.
type Plan struct {
	filter               Filter
	scope                *scope
	term, host           string
	clock                *time.Location
	methods              map[string]bool
	protocols            map[string]bool
	keys                 map[TagKey]bool
	within, text, inline map[string]bool
	tags                 map[string]RowTags
}

func set[T comparable](values []T) map[T]bool {
	if values == nil {
		return nil
	}
	out := make(map[T]bool, len(values))
	for _, v := range values {
		out[v] = true
	}
	return out
}

var (
	errFilter = errors.New("查询条件无效")
	// The positions are also used by existing Android presets.
	categories = []string{"all", "http", "connections", "failures"}
	contents   = []string{"", "replayable", "partial", "encrypted", "modified", "replay", "blocked", "large", "findings"}
)

// Kotlin's ignoreCase compares the lower case of the upper case of each
// character. Lowercasing alone misses, for example, Greek final sigma.
func foldRune(c rune) rune { return unicode.ToLower(unicode.ToUpper(c)) }
func fold(s string) string { return strings.Map(foldRune, s) }

func Compile(f Filter, results Results) (*Plan, error) {
	code := func(n *int) bool { return n == nil || *n >= 100 && *n <= 599 }
	if !code(f.UpstreamCode) || !code(f.ClientCode) ||
		f.GRPCStatus != nil && (*f.GRPCStatus < 0 || *f.GRPCStatus > 16) ||
		f.SinceMs < 0 || f.UntilMs != 0 && f.UntilMs <= f.SinceMs ||
		f.Minutes < 0 || f.Minutes > 525600 || f.NowMs < 0 || f.Minutes != 0 && f.NowMs == 0 ||
		f.MinMillis < 0 || f.MinBytes < 0 || f.Status < 0 || f.Status > 5 ||
		slices.Contains(f.Methods, "") || slices.Contains(f.Protocols, "") ||
		f.Category != "" && !slices.Contains(categories, f.Category) ||
		!slices.Contains([]string{"", "newest", "oldest", "duration", "size"}, f.Order) ||
		!slices.Contains(contents, f.Content) ||
		!slices.Contains([]string{"", "any", "note", "color", "orange", "red", "green", "blue", "purple"}, f.Annotation) ||
		f.Site != nil && (f.Site.Origin == "" || strings.Contains(f.Site.Path, "?")) ||
		f.Inline && strings.TrimSpace(f.Query) == "" {
		return nil, errFilter
	}
	p := &Plan{
		filter: f, term: fold(strings.TrimSpace(f.Query)), host: fold(f.Host),
		methods: set(f.Methods), protocols: set(f.Protocols), tags: results.Tags,
		within: set(results.WithinIDs), text: set(results.TextIDs), inline: set(results.InlineIDs),
	}
	if f.Minutes > 0 {
		p.filter.SinceMs = max(f.SinceMs, f.NowMs-int64(f.Minutes)*60000)
	}
	if f.Tags != nil {
		p.keys = set(f.Tags.Keys)
	}
	if f.Scope != nil {
		var err error
		if p.scope, err = compileScope(*f.Scope); err != nil {
			return nil, err
		}
	}
	if p.term != "" && strings.Trim(p.term, "0123456789- :") == "" {
		if len(f.TimeZone) > 128 || f.TimeZone == "Local" {
			return nil, errFilter
		}
		var err error
		if p.clock, err = time.LoadLocation(f.TimeZone); err != nil {
			// Android also returns fixed-offset zone IDs, e.g. GMT+05:30.
			// They have no entry in the IANA database.
			offset := f.TimeZone
			if strings.HasPrefix(offset, "GMT") || strings.HasPrefix(offset, "UTC") {
				offset = offset[3:]
			}
			parsed, parseErr := time.Parse("-07:00", offset)
			if parseErr != nil || parsed.Format("-07:00") != offset {
				return nil, errFilter
			}
			_, seconds := parsed.Zone()
			if seconds < -18*3600 || seconds > 18*3600 {
				return nil, errFilter
			}
			p.clock = time.FixedZone(f.TimeZone, seconds)
		}
	}
	return p, nil
}

func (f Filter) NeedsOutcome() bool { return f.IsFailure != nil || f.Category == "failures" }

func (p *Plan) MatchesTags(tags RowTags, scanned bool) bool {
	if !scanned {
		return false
	}
	if len(p.keys) != 0 {
		return slices.ContainsFunc(tags.Labels, func(t Tag) bool { return p.keys[t.TagKey] })
	}
	if p.filter.Tags.Tagged {
		return len(tags.Labels) > 0
	}
	return len(tags.Labels) == 0 && !tags.Failed
}

func static(path string) bool {
	dot := strings.LastIndexByte(path, '.')
	if dot < 0 {
		return false
	}
	switch strings.ToLower(path[dot+1:]) {
	case "css", "js", "mjs", "map", "jpg", "jpeg", "png", "webp", "svg", "avif", "gif", "ico", "woff", "woff2", "ttf", "eot", "otf":
		return true
	}
	return false
}

func (p *Plan) keyword(r *Row) bool {
	// Reuse one small buffer for the common short fields and numeric
	// codes. Long paths and notes still use the full string, untruncated.
	var scratch [128]byte
	term := []byte(p.term)
	contains := func(s string) bool {
		if s == "" {
			return false
		}
		if len(s) > len(scratch) {
			return strings.Contains(fold(s), p.term)
		}
		v := scratch[:0]
		for _, c := range s {
			v = utf8.AppendRune(v, foldRune(c))
		}
		return bytes.Contains(v, term)
	}
	code := func(n int) bool { return bytes.Contains(strconv.AppendInt(scratch[:0], int64(n), 10), term) }
	for _, tag := range p.tags[r.ID].Labels {
		if contains(tag.Text) || contains(tag.Source) {
			return true
		}
	}
	for _, field := range [...]string{r.App, r.Host, r.IP, r.Path, r.Method, r.Protocol, r.Source, r.Connection,
		r.RuleName, r.State, r.Transport, r.Application, r.ALPN, r.UpstreamProtocol, r.StreamID,
		r.GRPCStatus, r.Comment, r.ResponseType, r.Origin} {
		if contains(field) {
			return true
		}
	}
	return code(r.Code) || r.hasProtocol(contains) ||
		r.DeliveredCode > 0 && r.DeliveredCode != r.Code && code(r.DeliveredCode) ||
		p.clock != nil && contains(time.UnixMilli(r.At).In(p.clock).Format("01-02 15:04:05"))
}

// Match evaluates cheap conditions before calling the optional full-text
// matcher. A nil argument asks for an inline keyword hit. A non-nil argument
// asks for a separate full-text predicate, combined with frozen results by AND.
func (p *Plan) Match(r *Row, outcome Outcome, search func(*TextQuery) bool) bool {
	f := &p.filter
	code := r.ClientCode()
	if f.SinceMs != 0 && r.At < f.SinceMs || f.UntilMs != 0 && r.At >= f.UntilMs ||
		f.Category == "http" && !r.HTTP() || f.Category == "connections" && r.HTTP() ||
		f.Category == "failures" && !outcome.IsFailure ||
		f.UpstreamCode != nil && r.Code != *f.UpstreamCode || f.ClientCode != nil && code != *f.ClientCode ||
		f.GRPCStatus != nil && (!outcome.HasGRPCStatus || outcome.GRPCStatus != *f.GRPCStatus) ||
		f.IsFailure != nil && (!outcome.Known || outcome.IsFailure != *f.IsFailure) ||
		f.Status != 0 && code/100 != f.Status || f.WithResponse && code <= 0 ||
		f.WithParameters && !r.HasParameters || f.Breakpoint && !r.Breakpoint ||
		f.MinMillis > 0 && r.Duration < f.MinMillis || f.MinBytes > 0 && r.Size < f.MinBytes ||
		f.Target != "" && r.App != f.Target || f.Mime != "" && r.ResponseType != f.Mime ||
		len(p.methods) != 0 && !p.methods[r.Method] || p.text != nil && !p.text[r.ID] {
		return false
	}
	if f.Tags != nil {
		tags, ok := p.tags[r.ID]
		if !p.MatchesTags(tags, ok) {
			return false
		}
	}
	if f.Host != "" {
		host := fold(r.Host)
		if f.ExactHost && p.host != host ||
			!f.ExactHost && !strings.Contains(host, p.host) && !strings.Contains(fold(r.IP), p.host) {
			return false
		}
	}
	if p.scope != nil || f.Site != nil || f.HideStatic {
		path, _, _ := strings.Cut(r.Path, "?")
		if p.scope != nil && !p.scope.contains(r.Origin, path) || f.Site != nil && !f.Site.matches(r, path) || f.HideStatic && static(path) {
			return false
		}
	}
	if len(p.protocols) != 0 && !r.hasProtocol(func(t string) bool { return p.protocols[t] }) {
		return false
	}
	switch f.Annotation {
	case "":
	case "any":
		if r.Highlight == "" && r.Comment == "" {
			return false
		}
	case "note":
		if r.Comment == "" {
			return false
		}
	case "color":
		if r.Highlight == "" {
			return false
		}
	default:
		if r.Highlight != f.Annotation {
			return false
		}
	}
	if f.Content == "replayable" && !r.CanReplay || f.Content == "partial" && !r.Partial ||
		f.Content == "encrypted" && !r.Encrypted() ||
		f.Content == "modified" && r.RequestAction != "修改放行" && r.ResponseAction != "修改放行" ||
		f.Content == "replay" && !IsReplay(r.Parent, r.Source) || f.Content == "blocked" && r.State != "已阻断" ||
		f.Content == "large" && !r.LargeBody || f.Content == "findings" && r.FindingCount == 0 {
		return false
	}
	if p.term != "" && !p.inline[r.ID] && !p.keyword(r) && !(f.Inline && search != nil && search(nil)) {
		return false
	}
	return f.Text == nil || search != nil && search(f.Text) != f.Text.Negative
}

// Key is all that is needed to order a hit. The source position is the
// first insertion/observation ordinal, unaffected by subsequent updates.
type Key struct{ At, Value int64 }

func (f Filter) Key(r *Row) Key {
	k := Key{At: r.At}
	switch f.Order {
	case "duration":
		k.Value = r.Duration
	case "size":
		k.Value = r.Size
	}
	return k
}

// Sort globally, never within a page. Oldest reverses the entire newest
// order. Equal durations or sizes preserve newest-first order.
func (f Filter) Sort(hits []uint32, keys []Key) {
	slices.SortFunc(hits, func(a, b uint32) int {
		return keys[a].Compare(keys[b], a, b, f.Order == "oldest")
	})
}

// Compare also ranks bounded samples while their source is still streaming.
func (x Key) Compare(y Key, a, b uint32, oldest bool) int {
	if n := cmp.Compare(y.Value, x.Value); n != 0 {
		return n
	}
	n := cmp.Or(cmp.Compare(y.At, x.At), cmp.Compare(b, a))
	if oldest {
		return -n
	}
	return n
}

// Selection refers to positions in one immutable, first-observation-ordered
// source. Only selected rows need to be projected onto the wire.
type Selection struct {
	Positions                []uint32
	UnknownFailures, Partial int
}

func (p *Plan) Select(ctx context.Context, rows []Row, session string, search func(int, *TextQuery) bool) (Selection, error) {
	keys := make([]Key, len(rows))
	result := Selection{Positions: make([]uint32, 0, len(rows))}
	for i := range rows {
		if err := ctx.Err(); err != nil {
			return Selection{}, err
		}
		r := &rows[i]
		if session != "" && r.Session != session || p.within != nil && !p.within[r.ID] {
			continue
		}
		outcome := r.Outcome()
		if !outcome.Known {
			result.UnknownFailures++
		}
		if r.Partial {
			result.Partial++
		}
		var find func(*TextQuery) bool
		if search != nil {
			find = func(text *TextQuery) bool { return search(i, text) }
		}
		if p.Match(r, outcome, find) {
			keys[i] = p.filter.Key(r)
			result.Positions = append(result.Positions, uint32(i))
		}
	}
	p.filter.Sort(result.Positions, keys)
	return result, ctx.Err()
}

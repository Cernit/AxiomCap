package main

import (
	"bytes"
	"errors"
	"fmt"
	"net/http"
	"regexp"
	"regexp/syntax"
	"slices"
	"strconv"
	"strings"
	"unicode/utf8"
)

type searchOptions struct {
	Term, Scope          string
	Regex, CaseSensitive bool
	// Supplied only for a tag-aware search. This ephemeral snapshot is never
	// attached to the exchanges or persisted with an archive.
	Tags map[string][]string
}

// Return at most one bounded excerpt per record. The Android list can then
// intersect the IDs with the existing filters without pulling bodies over JNI.
type searchHit struct {
	ID, Area, Before, Match, After string
	Tab                            int
	MessageIndex                   int    `json:",omitempty"`
	Version                        string `json:",omitempty"`
	Field                          string `json:",omitempty"`
}

type searchResult struct {
	Matches   []searchHit
	Unmatched []string
	Count     int
	Partial   int
}

func (o searchOptions) compile() (*regexp.Regexp, error) {
	switch o.Scope {
	case "all", "request", "response", "headers", "requestBody", "responseBody", "messages", "comment", "tags":
	default:
		return nil, errors.New("请选择搜索范围")
	}
	if o.Term == "" || utf8.RuneCountInString(o.Term) > 256 {
		return nil, errors.New("搜索内容须为 1 到 256 个字符")
	}
	term := o.Term
	if !o.Regex {
		term = regexp.QuoteMeta(term)
	}
	if !o.CaseSensitive {
		term = "(?i)" + term
	}
	if o.Regex {
		// Go's regexp engine is linear in input length. Also bound compiled
		// repetitions so a short pattern cannot create a huge program.
		re, err := syntax.Parse(term, syntax.Perl)
		if err != nil {
			return nil, fmt.Errorf("正则表达式无效：%v", err)
		}
		prog, err := syntax.Compile(re.Simplify())
		if err != nil || len(prog.Inst) > 512 {
			return nil, errors.New("正则表达式过于复杂，请缩短或减少重复次数")
		}
	}
	return regexp.Compile(term)
}

func (e *Engine) search(session string, o searchOptions) (searchResult, error) {
	pattern, err := o.compile()
	if err != nil {
		return searchResult{}, err
	}
	// Like detail and archive, read immutable message snapshots. Never hold
	// the engine lock while decompressing bodies or matching the expression.
	e.mu.Lock()
	rows := make([]Exchange, 0, len(e.order))
	for _, id := range e.order {
		if x := e.rows[id]; x.Session == session {
			// Do not treat arrivals after the tag scan as untagged in a negative search.
			if _, ok := o.Tags[id]; o.Tags != nil && !ok && (o.Scope == "tags" || o.Scope == "all") {
				continue
			}
			rows = append(rows, x)
		}
	}
	e.mu.Unlock()
	out := searchResult{Matches: []searchHit{}, Count: len(rows)}
	for _, x := range rows {
		if x.Partial {
			out.Partial++
		}
		if hit := findInExchange(x, o.Scope, pattern, o.Tags[x.ID]); hit != nil {
			out.Matches = append(out.Matches, *hit)
		} else {
			// Negative search must exclude rows that arrived after this snapshot.
			out.Unmatched = append(out.Unmatched, x.ID)
		}
	}
	return out, nil
}

func excerpt(id, area string, tab int, text string, loc []int) *searchHit {
	start, end := loc[0], loc[1]
	before, match, after := text[:start], text[start:end], text[end:]
	take := func(s string, n int) string {
		for i := range s {
			if n == 0 {
				return s[:i] + "…"
			}
			n--
		}
		return strings.Clone(s)
	}
	i := len(before)
	for n := 0; n < 32 && i > 0; n++ {
		_, width := utf8.DecodeLastRuneInString(before[:i])
		i -= width
	}
	before = strings.Clone(before[i:])
	if i > 0 {
		before = "…" + before
	}
	return &searchHit{ID: id, Area: area, Before: before, Match: take(match, 64), After: take(after, 48), Tab: tab}
}

func maskedHeader(name string) bool {
	switch strings.ToLower(name) {
	case "authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key", "x-auth-token":
		return true
	}
	return false
}

func findInExchange(x Exchange, scope string, pattern *regexp.Regexp, tags []string) *searchHit {
	var hit *searchHit
	find := func(area string, tab int, s string) bool {
		if s == "" {
			return false
		}
		if loc := pattern.FindStringIndex(s); loc != nil {
			hit = excerpt(x.ID, area, tab, s, loc)
			return true
		}
		return false
	}
	text := func(area string, tab int, b []byte) bool {
		return len(b) > 0 && !bytes.ContainsRune(b, 0) && utf8.Valid(b) && find(area, tab, string(b))
	}
	if scope == "tags" || scope == "all" {
		for _, tag := range tags {
			if find("插件标签", 0, tag) {
				hit.Field = "tags"
				return hit
			}
		}
		if scope == "tags" {
			return nil
		}
	}
	if scope == "all" || scope == "comment" {
		if find("备注", 0, x.Comment) {
			hit.Field = "comment"
			return hit
		}
	}
	if scope == "all" {
		for _, s := range []string{x.Host, x.IP, x.App, x.Method, x.Path, x.Protocol, x.Application, x.State} {
			if find("概览", 0, s) {
				return hit
			}
		}
		if x.DNS != nil {
			for _, s := range append([]string{x.DNS.Name, x.DNS.Type, x.DNS.Code}, x.DNS.Answers...) {
				if find("DNS", 0, s) {
					return hit
				}
			}
		}
	}
	for _, part := range []struct {
		message              *Message
		side, version, label string
		tab                  int
	}{
		{x.Request, "request", "Request", "请求", 1},
		{x.Sent, "request", "Sent", "修改后请求", 1},
		{x.Response, "response", "Response", "响应", 2},
		{x.Delivered, "response", "Delivered", "交付响应", 2},
	} {
		m := part.message
		if m == nil || scope != "all" && scope != part.side && scope != "headers" && scope != part.side+"Body" {
			continue
		}
		// An unparsed offline fragment could itself contain raw credential headers.
		if x.Source == "离线明文" && x.Method == "" {
			continue
		}
		if scope == "all" || scope == part.side {
			if find(part.label+"地址", part.tab, m.URL) || find(part.label+"方法", part.tab, m.Method) ||
				m.Code != 0 && find(part.label+"状态", part.tab, strconv.Itoa(m.Code)) {
				hit.Version = part.version
				return hit
			}
		}
		if scope != part.side+"Body" {
			for i, fields := range []http.Header{m.Headers, m.Trailers} {
				keys := make([]string, 0, len(fields))
				for k := range fields {
					keys = append(keys, k)
				}
				slices.Sort(keys)
				for _, k := range keys {
					area := part.label + []string{"头", "尾部字段"}[i]
					if maskedHeader(k) {
						if find(area, part.tab, k+": ••••••") {
							hit.Version, hit.Field = part.version, "headers"
							return hit
						}
						continue
					}
					for _, value := range fields[k] {
						if find(area, part.tab, k+": "+value) {
							hit.Version, hit.Field = part.version, "headers"
							return hit
						}
					}
				}
			}
		}
		if scope == "headers" || len(m.Body) == 0 {
			continue
		}
		data := m.Body
		if !m.Decoded && m.Headers.Get("Content-Encoding") != "" {
			view := bodyPreview(m)
			if view.Body == nil && view.Notice != "" {
				continue
			}
			if view.Body != nil {
				data = view.Body
			}
		}
		if text(part.label+"正文", part.tab, data) {
			hit.Version, hit.Field = part.version, "body"
			return hit
		}
	}
	if scope == "all" || scope == "messages" {
		for i, m := range x.Messages {
			index := x.MessageCount - len(x.Messages) + i + 1
			area := "消息 #" + strconv.Itoa(index)
			if find(area+" · 主题", 3, m.Topic) || find(area, 3, string(m.searchableBody())) {
				hit.MessageIndex = index
				return hit
			}
		}
	}
	return nil
}

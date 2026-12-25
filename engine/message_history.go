package main

import (
	"bytes"
	"cmp"
	"errors"
	"regexp"
	"slices"
	"strings"
	"unicode/utf8"
)

// The feed contains only small summaries. Full payloads stay in the bounded
// exchange and are fetched by the original per-connection sequence number.
const messagePageSize = 100

type messageQuery struct {
	IDs                       []string
	Direction, Kind, Protocol string
	Search                    searchOptions
	Page                      int
	Oldest                    bool
}

type messageSummary struct {
	ID, Kind, Topic, Preview string
	Index                    int
	At, Size                 int64
	Outgoing, Partial        bool
}

type messageResults struct {
	Items                               []messageSummary
	Kinds                               map[string][]string
	Connections                         int
	Total, Retained, Count, Page, Pages int
}

func clipMessage(s string, limit int) string {
	for i := range s {
		if limit == 0 {
			return s[:i] + "…"
		}
		limit--
	}
	return s
}

func (e *Engine) messageHistory(session string, q messageQuery) (messageResults, error) {
	feed, err := newMessageFeed(q)
	if err != nil {
		return messageResults{}, err
	}
	ids := make(map[string]bool, len(q.IDs))
	for _, id := range q.IDs {
		ids[id] = true
	}
	// addMessage always publishes a new slice. Snapshot references only and
	// release the capture lock before searching/sorting up to 500 * 64 items.
	e.mu.Lock()
	var rows []Exchange
	for _, id := range e.order {
		x := e.rows[id]
		if x.Session == session && x.MessageCount > 0 && (q.IDs == nil || ids[id]) {
			rows = append(rows, x)
		}
	}
	e.mu.Unlock()

	for i := range rows {
		feed.add(i, &rows[i], true)
	}
	feed.finish(q.Oldest)
	out := feed.messageResults
	out.Pages = (out.Count + messagePageSize - 1) / messagePageSize
	out.Page = max(0, min(q.Page, out.Pages-1))
	start := out.Page * messagePageSize
	for _, pos := range feed.matches[start:min(start+messagePageSize, out.Count)] {
		out.Items = append(out.Items, summarizeMessage(&rows[pos.row], int(pos.offset), feed.pattern))
	}
	return out, nil
}

// Retain sortable positions only. Even an archive scan never pins a body
// or a connection for the lifetime of a cursor.
type messagePosition struct {
	at          int64
	row, offset int32
}

type messageFeed struct {
	messageResults
	pattern                   *regexp.Regexp
	protocol, direction, kind string
	kinds                     map[[2]string]bool
	matches                   []messagePosition
	partial, truncated        bool
}

func newMessageFeed(q messageQuery) (*messageFeed, error) {
	if q.Protocol != "" && q.Protocol != "WebSocket" && q.Protocol != "MQTT" {
		return nil, errors.New("请选择消息协议")
	}
	if q.Direction != "" && q.Direction != "out" && q.Direction != "in" {
		return nil, errors.New("请选择消息方向")
	}
	f := &messageFeed{protocol: q.Protocol, direction: q.Direction, kind: q.Kind}
	if q.Search.Term != "" {
		q.Search.Scope = "messages"
		pattern, err := q.Search.compile()
		if err != nil {
			return nil, err
		}
		f.pattern = pattern
	}
	f.Items = []messageSummary{}
	f.Kinds = make(map[string][]string)
	f.kinds = make(map[[2]string]bool)
	return f, nil
}

func (f *messageFeed) addKind(protocol, kind string) {
	key := [2]string{protocol, kind}
	if !f.kinds[key] {
		f.kinds[key] = true
		f.Kinds[protocol] = append(f.Kinds[protocol], kind)
	}
}

func streamProtocol(x *Exchange) string {
	if x.Application == "WebSocket" {
		return "WebSocket"
	}
	if strings.HasPrefix(x.Protocol, "MQTT") {
		return "MQTT"
	}
	return ""
}

func (f *messageFeed) add(pos int, x *Exchange, choices bool) {
	if x.MessageCount <= 0 {
		return
	}
	protocol := streamProtocol(x)
	include := f.protocol == "" || protocol == f.protocol
	if include {
		f.Connections++
		f.Total += x.MessageCount
		f.Retained += len(x.Messages)
		f.partial = f.partial || x.MessageCount != len(x.Messages)
	}
	for j, m := range x.Messages {
		if choices {
			f.addKind("", m.Kind)
			f.addKind(protocol, m.Kind)
		}
		if !include || f.kind != "" && m.Kind != f.kind || f.direction == "out" && !m.Outgoing || f.direction == "in" && m.Outgoing {
			continue
		}
		f.partial = f.partial || m.Partial
		if f.pattern != nil && !(m.Topic != "" && f.pattern.MatchString(m.Topic)) {
			if body := m.searchableBody(); len(body) == 0 || !f.pattern.Match(body) {
				continue
			}
		}
		f.Count++
		if len(f.matches) >= maxFrames {
			f.truncated = true
			continue
		}
		f.matches = append(f.matches, messagePosition{m.At, int32(pos), int32(j)})
	}
}

func (f *messageFeed) finish(oldest bool) {
	for _, list := range f.Kinds {
		slices.Sort(list)
	}
	slices.SortStableFunc(f.matches, func(a, b messagePosition) int { return cmp.Compare(a.at, b.at) })
	if !oldest {
		slices.Reverse(f.matches)
	}
}

func summarizeMessage(x *Exchange, offset int, pattern *regexp.Regexp) messageSummary {
	m := x.Messages[offset]
	summary := messageSummary{
		ID: x.ID, Index: x.MessageCount - len(x.Messages) + offset + 1,
		At: m.At, Size: m.Size, Kind: m.Kind, Outgoing: m.Outgoing,
		Partial: m.Partial,
	}
	preview := func(s string, maxRunes int) string {
		if pattern != nil {
			if loc := pattern.FindStringIndex(s); loc != nil {
				hit := excerpt("", "", 0, s, loc)
				return hit.Before + hit.Match + hit.After
			}
		}
		return clipMessage(s, maxRunes)
	}
	if m.Topic != "" {
		summary.Topic = preview(m.Topic, 80)
	}
	body := m.searchableBody()
	switch {
	case len(body) > 0:
		summary.Preview = preview(strings.TrimSpace(string(body)), 120)
	case m.Encoding != "":
		summary.Preview = "压缩数据 · " + m.Encoding
	case len(m.Body) > 0:
		summary.Preview = "二进制消息"
	case m.Size > 0:
		summary.Preview = "仅记录类型与长度"
	default:
		summary.Preview = "空消息"
	}
	return summary
}

func (m StreamMessage) searchableBody() []byte {
	if m.Kind == "Close" {
		return []byte(m.closeInfo())
	}
	if m.Encoding != "" || bytes.ContainsRune(m.Body, 0) || !utf8.Valid(m.Body) {
		return nil
	}
	return m.Body
}

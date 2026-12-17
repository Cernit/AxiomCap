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
	out := messageResults{Items: []messageSummary{}, Kinds: make(map[string][]string)}
	if q.Protocol != "" && q.Protocol != "WebSocket" && q.Protocol != "MQTT" {
		return out, errors.New("请选择消息协议")
	}
	if q.Direction != "" && q.Direction != "out" && q.Direction != "in" {
		return out, errors.New("请选择消息方向")
	}
	var pattern *regexp.Regexp
	if q.Search.Term != "" {
		q.Search.Scope = "messages"
		var err error
		if pattern, err = q.Search.compile(); err != nil {
			return out, err
		}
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

	type location struct{ row, offset int }
	var matches []location
	kinds := map[[2]string]bool{}
	addKind := func(protocol, kind string) {
		key := [2]string{protocol, kind}
		if !kinds[key] {
			kinds[key] = true
			out.Kinds[protocol] = append(out.Kinds[protocol], kind)
		}
	}
	for i := range rows {
		x := &rows[i]
		protocol := ""
		if x.Application == "WebSocket" {
			protocol = "WebSocket"
		} else if strings.HasPrefix(x.Protocol, "MQTT") {
			protocol = "MQTT"
		}
		include := q.Protocol == "" || protocol == q.Protocol
		if include {
			out.Connections++
			out.Total += x.MessageCount
			out.Retained += len(x.Messages)
		}
		for j, m := range x.Messages {
			addKind("", m.Kind)
			addKind(protocol, m.Kind)
			if !include || q.Kind != "" && m.Kind != q.Kind || q.Direction == "out" && !m.Outgoing || q.Direction == "in" && m.Outgoing {
				continue
			}
			if pattern != nil && !(m.Topic != "" && pattern.MatchString(m.Topic)) {
				if body := m.searchableBody(); len(body) == 0 || !pattern.Match(body) {
					continue
				}
			}
			matches = append(matches, location{i, j})
		}
	}
	for _, list := range out.Kinds {
		slices.Sort(list)
	}
	slices.SortStableFunc(matches, func(a, b location) int {
		return cmp.Compare(rows[a.row].Messages[a.offset].At, rows[b.row].Messages[b.offset].At)
	})
	if !q.Oldest {
		slices.Reverse(matches)
	}
	out.Count = len(matches)
	out.Pages = (out.Count + messagePageSize - 1) / messagePageSize
	out.Page = max(0, min(q.Page, out.Pages-1))
	start := out.Page * messagePageSize
	for _, pos := range matches[start:min(start+messagePageSize, out.Count)] {
		x := &rows[pos.row]
		m := x.Messages[pos.offset]
		summary := messageSummary{
			ID: x.ID, Index: x.MessageCount - len(x.Messages) + pos.offset + 1,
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
		out.Items = append(out.Items, summary)
	}
	return out, nil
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

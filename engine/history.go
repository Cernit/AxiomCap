package main

import (
	"errors"
	"net/url"
	"strings"
	"unicode/utf8"
)

// Use the original HTTP authority, not the socket destination (which can be
// shared by many sites). Recompute these fields for older archives as well.
func (x *Exchange) describeHistory() {
	x.Origin, x.ResponseType = "", ""
	x.HasParameters = false
	if x.Request != nil && x.Method != "" {
		if u, err := url.Parse(x.Request.URL); err == nil && u.Hostname() != "" &&
			(u.Scheme == "http" || u.Scheme == "https") {
			authority := strings.ToLower(u.Host)
			if u.Scheme == "https" && u.Port() == "443" || u.Scheme == "http" && u.Port() == "80" {
				authority = strings.TrimSuffix(authority, ":"+u.Port())
			}
			x.Origin = u.Scheme + "://" + authority
			x.HasParameters = u.RawQuery != "" || (len(x.Request.Body) > 0 &&
				mediaTypeOf(x.Request.Headers) == "application/x-www-form-urlencoded")
		}
	}
	response := x.Delivered
	if response == nil {
		response = x.Response
	}
	if response != nil {
		x.ResponseType = mediaTypeOf(response.Headers)
	}
}

func validHighlight(highlight string) bool {
	switch highlight {
	case "", "orange", "red", "green", "blue", "purple":
		return true
	default:
		return false
	}
}

// Comments are bounded metadata like Note, independent of the wire body
// budget. A label change must never evict a row or alter a waiting ticket.
func (e *Engine) annotate(session, id, highlight, comment string) error {
	if !validHighlight(highlight) {
		return errors.New("不支持的标记颜色")
	}
	comment = strings.TrimSpace(comment)
	if !utf8.ValidString(comment) || utf8.RuneCountInString(comment) > 500 {
		return errors.New("备注最多 500 个字符")
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	x, ok := e.rows[id]
	if !ok || session == "" || session != x.Session {
		return errors.New("记录已移出内存")
	}
	if x.Highlight != highlight || x.Comment != comment {
		x.Highlight, x.Comment = highlight, comment
		e.rev++
		x.changedAt = e.rev
		e.rows[id] = x
		if x.Session == e.session && e.cfg.Mode == "debug" {
			e.writeRecordLocked(x)
		} else {
			e.queueChangeLocked(x)
		}
	}
	return nil
}

// Validate the entire selection while holding the same lock as eviction.
// Never read-modify-write stale comments from a UI snapshot.
func (e *Engine) markRecords(session string, ids []string, highlight string) (int, error) {
	if session == "" || len(ids) == 0 || len(ids) > rowLimit || !validHighlight(highlight) {
		return 0, errors.New("请检查会话、已选记录和颜色")
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	for _, id := range ids {
		if x, ok := e.rows[id]; !ok || x.Session != session {
			return 0, errors.New("部分记录已移出内存，未更改任何标记")
		}
	}
	changed := 0
	for _, id := range ids {
		x := e.rows[id]
		if x.Highlight == highlight {
			continue
		}
		if changed == 0 {
			e.rev++
		}
		changed++
		x.Highlight = highlight
		x.changedAt = e.rev
		e.rows[id] = x
		if x.Session == e.session && e.cfg.Mode == "debug" {
			e.writeRecordLocked(x)
		} else {
			e.queueChangeLocked(x)
		}
	}
	return changed, nil
}

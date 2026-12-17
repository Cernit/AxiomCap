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
	if x.Request != nil && x.Method != "" {
		if u, err := url.Parse(x.Request.URL); err == nil && u.Hostname() != "" &&
			(u.Scheme == "http" || u.Scheme == "https") {
			authority := strings.ToLower(u.Host)
			if u.Scheme == "https" && u.Port() == "443" || u.Scheme == "http" && u.Port() == "80" {
				authority = strings.TrimSuffix(authority, ":"+u.Port())
			}
			x.Origin = u.Scheme + "://" + authority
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

// Comments are bounded metadata like Note, independent of the wire body
// budget. A label change must never evict a row or alter a waiting ticket.
func (e *Engine) annotate(session, id, highlight, comment string) error {
	switch highlight {
	case "", "orange", "red", "green", "blue", "purple":
	default:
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
	}
	return nil
}

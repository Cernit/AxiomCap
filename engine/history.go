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
	_, err := e.annotateLocked(readClient{}, session, []recordTarget{{ID: id}}, &highlight, &comment)
	return err
}

// Legacy in-process callers preserve their old result shape. There is only
// one writer for all annotation changes.
func (e *Engine) markRecords(session string, ids []string, highlight string) (int, error) {
	if session == "" || len(ids) == 0 || len(ids) > rowLimit || !validHighlight(highlight) {
		return 0, errors.New("请检查会话、已选记录和颜色")
	}
	targets := make([]recordTarget, len(ids))
	for i, id := range ids {
		targets[i].ID = id
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.annotateLocked(readClient{}, session, targets, &highlight, nil)
}

// Check the entire selection under the same lock as eviction. A missing
// field means preserve, an explicit empty string means clear.
func (e *Engine) annotateLocked(c readClient, session string, targets []recordTarget, highlight, comment *string) (int, error) {
	for _, target := range targets {
		x, ok := e.rows[target.ID]
		if !ok || session == "" || x.Session != session {
			return 0, errReadMissing
		}
		if c.e != nil && target.Revision != c.rowRevision(session, x.ID, x.changedAt) {
			return 0, errReadRevision
		}
	}
	changed := 0
	for _, target := range targets {
		x := e.rows[target.ID]
		if (highlight == nil || x.Highlight == *highlight) && (comment == nil || x.Comment == *comment) {
			continue
		}
		if changed == 0 {
			e.rev++
		}
		changed++
		if highlight != nil {
			x.Highlight = *highlight
		}
		if comment != nil {
			x.Comment = *comment
		}
		x.changedAt = e.rev
		e.rows[x.ID] = x
		if x.Session == e.session && e.cfg.Mode == "debug" {
			e.writeRecordLocked(x)
		} else {
			e.queueChangeLocked(x)
		}
	}
	return changed, nil
}

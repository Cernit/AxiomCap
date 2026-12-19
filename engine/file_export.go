package main

import (
	"encoding/json"
	"errors"
	"os"
	"strings"
)

// Both formats take an explicit selection or a complete session. A missing
// selection is distinct from an empty list. Never widen a stale selection.
type fileOptions struct {
	importConfirmation
	IDs                                                            []string
	IncludeSensitive, IncludeQuery, IncludeBodies, IncludeComments bool
	Actual                                                         bool // HAR can carry only one version of an exchange.
	OmitMoments                                                    bool // A view with only part of a saved session loaded.
}

// Path can refer to a legacy single-file archive or to the directory
// holding the append-only session histories. Empty paths use live rows.
func (cmd command) isHistory() bool {
	if cmd.Path == "" {
		return false
	}
	info, err := os.Stat(cmd.Path)
	return err == nil && info.IsDir()
}

// Copy exchange values under the same lock as their session markers. Nested
// messages are immutable and are copied only when a writer changes them.
func (e *Engine) exportSource(cmd command, options fileOptions) (archiveData, error) {
	var a archiveData
	if cmd.Path != "" {
		f, err := os.Open(cmd.Path)
		if err != nil {
			return a, err
		}
		defer f.Close()
		if json.NewDecoder(f).Decode(&a) != nil {
			return a, errors.New("无法读取已有存档")
		}
	} else {
		e.mu.Lock()
		for _, id := range e.order {
			if x := e.rows[id]; x.Session == cmd.Session {
				a.Rows = append(a.Rows, x)
			}
		}
		a.Moments = e.moments[cmd.Session]
		e.mu.Unlock()
		a.Version = 1
	}
	for i := range a.Rows {
		if a.Rows[i].Session != cmd.Session {
			return archiveData{}, errors.New("记录不属于所选会话")
		}
	}
	if options.IDs != nil {
		ids := make(map[string]bool, len(options.IDs))
		for _, id := range options.IDs {
			ids[id] = true
		}
		selected := a.Rows[:0]
		for _, x := range a.Rows {
			if ids[x.ID] {
				selected = append(selected, x)
				delete(ids, x.ID)
			}
		}
		if len(ids) != 0 {
			return archiveData{}, errors.New("部分记录已移出内存，请重新选择")
		}
		if len(selected) < len(a.Rows) {
			a.Moments = nil
		}
		a.Rows = selected
	}
	if options.OmitMoments {
		a.Moments = nil
	}
	return a, nil
}

// Redirects and referrers can repeat a query or credentials. Opting in to
// query strings alone must not expose authentication data.
func (o fileOptions) shareHeader(key, value string) (string, bool) {
	name := strings.ToLower(key)
	switch name {
	case "location", "content-location", "referer", "refresh", "link":
		if !o.IncludeQuery && strings.ContainsAny(value, "?#") || !o.IncludeSensitive && strings.Contains(value, "@") {
			return "••••••", false
		}
		return value, false
	case "x-csrf-token", "x-xsrf-token", "x-access-token", "x-api-token", "api-key":
	default:
		if !maskedHeader(name) {
			return value, false
		}
	}
	if !o.IncludeSensitive {
		return "••••••", true
	}
	return value, true
}

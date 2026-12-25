package main

import (
	"encoding/json"
	"errors"
	"os"
)

// Both formats take an explicit selection or a complete session. A missing
// selection is distinct from an empty list. Never widen a stale selection.
type fileOptions struct {
	importConfirmation
	IDs                            []string
	IncludeQuery                   bool // Request URL and path only. Headers are always preserved.
	IncludeBodies, IncludeComments bool
	Actual                         bool // HAR can carry only one version of an exchange.
	OmitMoments                    bool // A view with only part of a saved session loaded.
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
		if len(options.IDs) == 0 || len(options.IDs) > rowLimit {
			return archiveData{}, errReadInvalid
		}
		// Use the same order as a disk selection. Removing each consumed
		// key also rejects duplicate IDs instead of silently shrinking it.
		positions := make(map[string]int, len(a.Rows))
		for i := range a.Rows {
			positions[a.Rows[i].ID] = i
		}
		selected := make([]Exchange, len(options.IDs))
		for i, id := range options.IDs {
			pos, found := positions[id]
			if !found {
				return archiveData{}, errors.New("部分记录已移出内存或重复，请重新选择")
			}
			selected[i] = a.Rows[pos]
			delete(positions, id)
		}
		// Legacy complete-session copies can pass every ID and still
		// expect archive order and marks. Explicit selection plans always
		// set OmitMoments, even when all visible IDs happen to be selected.
		if options.OmitMoments || len(selected) < len(a.Rows) {
			a.Rows, a.Moments = selected, nil
		}
	}
	if options.OmitMoments {
		a.Moments = nil
	}
	return a, nil
}

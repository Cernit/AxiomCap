package main

import (
	"os"
	"path/filepath"
	"strings"
)

// Repeater history is a local read-only view of an existing recording.
// Return a small projection, never messages or editable working-set versions.
// Old recordings contain the tab and parent IDs in the frame payload only.
type repeaterArchiveRow struct {
	ID, Session, Parent, RepeaterID, Source string
	Method, Protocol, Origin, Path, State   string
	Offset, At, Duration, Size              int64
	Code, DeliveredCode                     int
}

func (s recordStore) repeaterPage(f *os.File, cmd command, cache *recordIndexCache) (any, error) {
	var positions []int64
	var next int
	var partial bool
	if len(cmd.Read) > 0 {
		// Originals explicitly opened in Repeater may never have been sent.
		// Resolve only these IDs, including any outside the current window.
		var q struct{ IDs []string }
		if !decodeRead(cmd.Read, &q) || len(q.IDs) > recordingPageSize || cmd.Rev != 0 {
			return nil, errRecording
		}
		index, err := cache.snapshot(f)
		if err != nil {
			return nil, err
		}
		partial = index.partial
		for _, id := range q.IDs {
			pos, err := index.locate(id)
			if err != nil {
				partial = true
				continue
			}
			positions = append(positions, pos)
		}
	} else {
		// Reuse the cached replay filter so subsequent pages don't rescan
		// unrelated captured requests. The cursor counts all independent
		// replays, even those without a tab identifier.
		result, err := s.page(f, command{Action: "replay", Rev: cmd.Rev}, cache)
		if err != nil {
			return nil, err
		}
		partial = result.partial
		for _, entry := range result.rows {
			positions = append(positions, entry.Offset)
		}
		if end := int(cmd.Rev) + recordingPageSize; end < result.matches {
			next = end
		}
	}
	rows := make([]repeaterArchiveRow, 0, len(positions))
	for _, pos := range positions {
		// Validate the complete frame, but skip decoding request and
		// response bodies, headers and other payloads into memory.
		var frame struct {
			repeaterArchiveRow
			RepeaterTemporary bool
			Request           *struct{ URL string }
		}
		h, err := readFrame(f, pos)
		if err != nil || s.readPart(f, h, false, &frame) != nil || frame.ID != string(h.header[:24]) || frame.Session != filepath.Base(s.dir) {
			partial = true
			continue
		}
		if frame.RepeaterTemporary || frame.Request == nil || frame.Method == "" {
			continue
		}
		x := Exchange{Summary: Summary{Method: frame.Method}, Request: &Message{URL: frame.Request.URL}}
		x.describeHistory()
		if x.Origin == "" {
			continue
		}
		row := frame.repeaterArchiveRow
		row.Offset = pos
		row.Origin = clipMessage(x.Origin, 512)
		path, _, _ := strings.Cut(row.Path, "?")
		row.Path = clipMessage(path, 1024)
		rows = append(rows, row)
	}
	return map[string]any{"Rows": rows, "Next": next, "Partial": partial}, nil
}

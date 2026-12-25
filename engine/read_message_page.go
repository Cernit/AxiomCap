package main

import (
	"context"
	"encoding/json"
	"strconv"
	"unicode/utf8"

	"dev.axiomcap/engine/internal/inspect"
)

const (
	// Leave space for both summaries and metadata within the MCP adapter's
	// 128 KiB response budget, including worst-case JSON escaping.
	messagePageBytes  = 96 << 10
	messageValueBytes = 4096
)

// Only a bounded window is returned to other clients. Clip on code point
// boundaries and keep the first differing byte in view, even in a long
// single-line document. The changed flag always describes the full field.
func clipValue(s string, at int, clipped *bool) string {
	// HTTP field values may contain non-UTF-8 octets. Show those bytes as
	// escapes rather than coalescing different values into replacement
	// characters or searching for a boundary outside the string.
	if !utf8.ValidString(s) {
		s = strconv.Quote(s)
	}
	if len(s) <= messageValueBytes {
		return s
	}
	*clipped = true
	start := min(max(0, at-256), len(s)-messageValueBytes)
	end := start + messageValueBytes
	for start > 0 && !utf8.RuneStart(s[start]) {
		start--
	}
	for end < len(s) && !utf8.RuneStart(s[end]) {
		end--
	}
	result := s[start:end]
	if start > 0 {
		result = "…" + result
	}
	if end < len(s) {
		result += "…"
	}
	return result
}

func clipField(f inspect.Field) (inspect.Field, bool) {
	f.Name = clipValue(f.Name, 0, &f.Truncated)
	f.Value = clipValue(f.Value, 0, &f.Truncated)
	if f.Raw != nil {
		f.Raw = new(clipValue(*f.Raw, 0, &f.Truncated))
	}
	return f, f.Truncated
}

func clipDiff(f inspect.Difference) (inspect.Difference, bool) {
	f.Name = clipValue(f.Name, 0, &f.Truncated)
	at := 0
	if f.Changed && f.A != nil && f.B != nil {
		a, b := *f.A, *f.B
		for at < min(len(a), len(b)) && a[at] == b[at] {
			at++
		}
	}
	if f.A != nil {
		f.A = new(clipValue(*f.A, at, &f.Truncated))
	}
	if f.B != nil {
		f.B = new(clipValue(*f.B, at, &f.Truncated))
	}
	return f, f.Truncated
}

// A cursor keeps only the position and digest. Recomputing a bounded
// preview avoids retaining credentials or captured content between calls.
func messageFields[T any](ctx context.Context, state *readState, page *messagePage, key string, start, total int,
	fields []T, clip func(T) (T, bool)) ([]T, error) {
	if start > total {
		return nil, errReadCursor
	}
	out := make([]T, 0, len(fields))
	remaining := messagePageBytes
	for _, f := range fields {
		item, cut := clip(f)
		encoded, err := json.Marshal(item)
		if err != nil {
			return nil, errReadDamaged
		}
		remaining -= len(encoded) + 1
		if remaining < 0 {
			break
		}
		out = append(out, item)
		page.Truncated = page.Truncated || cut
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if next := start + len(out); next < total {
		if next == start {
			return nil, errReadDamaged
		}
		page.Next = state.next(key, next)
	}
	return out, nil
}

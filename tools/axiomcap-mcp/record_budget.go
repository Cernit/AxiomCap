package main

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"regexp"
	"unicode/utf8"
)

// Count the JSON actually sent as MCP text, including escaping. Tokenizers
// differ across clients. Use a conservative estimate for compact JSON and
// an independent byte ceiling, without downloading a model vocabulary.
const (
	recordTokenBudget = 4000
	recordByteLimit   = 6000
)

// Discount only short JSON field names with their delimiters and runs
// of decimal digits. Arbitrary text such as a preview costs a unit per
// byte even when it looks like an ordinary word.
var compactJSON = regexp.MustCompile(`"[a-zA-Z]{1,32}":|[0-9]{2,}`)

func fitsRecordBudget(out map[string]any) bool {
	b, err := json.Marshal(out)
	if err != nil || len(b) > recordByteLimit {
		return false
	}
	units := len(b)
	if units <= recordTokenBudget {
		return true
	}
	for _, part := range compactJSON.FindAll(b, -1) {
		units -= len(part) / 2
	}
	return units <= recordTokenBudget
}

// Only shrink example lists, never the groups, counts or latency stats.
func limitExamples(v map[string]any, n int) {
	for k, child := range v {
		switch x := child.(type) {
		case map[string]any:
			limitExamples(x, n)
		case []any:
			switch k {
			case "ranked", "ids", "topSites", "topRoutes":
				v[k] = x[:min(n, len(x))]
			case "items", "counts":
				for _, item := range x {
					row, _ := item.(map[string]any)
					limitExamples(row, n)
				}
			}
		}
	}
}

// Shorten only display strings, never reference IDs, filter keys, cursor
// tokens or byte ranges. A preview is not an exact field value.
func shortenPreview(row map[string]any, size int, fields ...string) {
	for _, key := range fields {
		text, ok := row[key].(string)
		if !ok || len(text) <= size {
			continue
		}
		end := size
		for end > 0 && !utf8.RuneStart(text[end]) {
			end--
		}
		row[key] = text[:end] + "…"
		row["truncated"] = true
	}
}

// A phone cursor points *past* every row. Keep each reference on the page
// even when its optional display metadata is too large for the model.
func fitRecordResult(name string, out map[string]any) (map[string]any, error) {
	if fitsRecordBudget(out) {
		return out, nil
	}
	switch name {
	case "records_body":
		// JSON escapes can expand a valid UTF-8 page sixfold. Re-encode
		// losslessly, preserving the phone's byte boundary and nextOffset.
		if data, ok := out["data"].(string); ok && out["encoding"] == "utf8" {
			out["encoding"] = "base64"
			out["data"] = base64.StdEncoding.EncodeToString([]byte(data))
		}
	case "records_analyze", "records_tags", "records_checks":
		out["mcpOmitted"] = "Some examples and rankings. Counts are unchanged."
		for _, n := range []int{10, 5, 3, 1, 0} {
			limitExamples(out, n)
			if fitsRecordBudget(out) {
				return out, nil
			}
		}
	case "records_messages", "records_compare", "records_inspect", "records_explore":
		out["mcpOmitted"] = "Long previews shortened. Use a smaller page or records_body for retained bytes."
		rows, _ := out["fields"].([]any)
		if name == "records_messages" {
			messages, _ := out["messages"].(map[string]any)
			rows, _ = messages["items"].([]any)
		} else if name == "records_explore" {
			rows, _ = out["items"].([]any)
		}
		for _, size := range []int{128, 48, 16} {
			for _, item := range rows {
				row, _ := item.(map[string]any)
				delete(row, "raw")
				shortenPreview(row, size, "a", "b", "value", "preview", "topic")
			}
			if fitsRecordBudget(out) {
				return out, nil
			}
		}
	case "records_list":
		items, _ := out["items"].([]any)
		out["mcpOmitted"] = "Some display context. Use records_get with includeContext on selected references."
		for _, item := range items {
			row, _ := item.(map[string]any)
			display, _ := row["context"].(map[string]any)
			shortenPreview(display, 80, "app", "host", "path", "state")
		}
		if fitsRecordBudget(out) {
			return out, nil
		}
		for _, item := range items {
			row, _ := item.(map[string]any)
			delete(row, "context")
		}
		if fitsRecordBudget(out) {
			return out, nil
		}
		out["mcpOmitted"] = "Summary fields. Use records_get on selected references."
		for _, item := range items {
			row, _ := item.(map[string]any)
			for k := range row {
				if k != "ref" && k != "atMs" && k != "isFailure" && k != "partial" {
					delete(row, k)
				}
			}
		}
	case "records_get":
		if annotation, ok := out["annotation"].(map[string]any); ok {
			shortenPreview(annotation, 512, "comment")
			if annotation["truncated"] == true {
				out["mcpOmitted"] = "Long comment shortened."
				if fitsRecordBudget(out) {
					return out, nil
				}
			}
		}
		if out["context"] != nil {
			out["mcpOmitted"] = "Display context and any shortened comment."
			delete(out, "context")
		}
	case "session_get":
		if moments, ok := out["moments"].([]any); ok {
			out["momentCount"] = len(moments)
			out["mcpOmitted"] = "Additional timeline markers. Use the CLI for the full timeline."
			for n := min(len(moments), defaultRows); n > 0; n /= 2 {
				out["moments"] = moments[:n]
				if fitsRecordBudget(out) {
					return out, nil
				}
			}
		}
	}
	if fitsRecordBudget(out) {
		return out, nil
	}
	// Never cut JSON, fabricate continuation offsets or forward a cursor
	// past discarded data. This is a read-only error, not an empty result.
	return nil, errors.New("MCP result exceeds the context budget. Narrow the query, restart with a smaller limit where supported, or use the CLI for full output")
}

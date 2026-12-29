package main

import (
	"context"
	"encoding/json"
	"errors"
	"strings"
	"time"

	"dev.axiomcap/remote"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

// These limits belong to the MCP adapter. The browser, CLI and phone keep
// the v1 defaults. Set the page size BEFORE the first read: the phone binds
// its cursor to the query and advances it past every item on the page.
const (
	defaultRows      = 10
	maxRows          = 20
	defaultExamples  = 3
	defaultBodyBytes = 1024
	maxBodyBytes     = 2048
	maxScanPages     = 128
	scanWindow       = 12 * time.Second
)

func (p *page) toolPage() *page                { return p }
func (e *extension) toolExtension() *extension { return e }

func listLimit(source string, withContext bool) int {
	if withContext || source == "workingSet" {
		return defaultRows
	}
	return maxRows
}

// Pre-2.7 tool lists advertised the phone's larger request limits. Keep
// accepting those requests while publishing the actual MCP limits. Only
// normalize limit, leaving all other arguments to the SDK's usual validation.
func legacyRecordLimits(next mcp.MethodHandler) mcp.MethodHandler {
	return func(ctx context.Context, method string, req mcp.Request) (mcp.Result, error) {
		call, ok := req.(*mcp.CallToolRequest)
		if !ok || call.Params == nil {
			return next(ctx, method, req)
		}
		p := call.Params
		maximum, legacy := defaultRows, 80
		switch p.Name {
		case "records_body":
			maximum, legacy = maxBodyBytes, remote.BodyPageBytes
		case "records_list", "sessions_list", "records_explore", "records_fields", "records_messages",
			"records_checks", "records_tags", "records_inspect", "records_compare":
		default:
			return next(ctx, method, req)
		}
		var page struct {
			Limit          int    `json:"limit"`
			Source         string `json:"source"`
			IncludeContext bool   `json:"includeContext"`
		}
		if json.Unmarshal(p.Arguments, &page) != nil {
			return next(ctx, method, req)
		}
		if p.Name == "records_list" {
			maximum = listLimit(page.Source, page.IncludeContext)
		}
		if page.Limit > maximum && page.Limit <= legacy {
			var args map[string]json.RawMessage
			if err := json.Unmarshal(p.Arguments, &args); err != nil {
				return nil, err
			}
			args["limit"], _ = json.Marshal(maximum)
			p.Arguments, _ = json.Marshal(args)
		}
		return next(ctx, method, req)
	}
}

// MCP arguments are private to one SDK call. Only the cursor changes
// between reads. In particular, do not reconstruct the filter from a map.
type recordScan struct {
	cursor                   *string
	source, session, version string
	result                   string
}

func prepareRecords(name string, args any) *recordScan {
	if q, ok := args.(interface{ toolPage() *page }); ok {
		p := q.toolPage()
		if p.Limit == 0 {
			p.Limit = defaultRows
		}
		// Large display/preview fields need more room than plain summaries.
		maximum := defaultRows
		if list, ok := args.(*listInput); ok {
			maximum = listLimit(list.Source, list.IncludeContext)
		}
		p.Limit = min(p.Limit, maximum)
	}
	switch q := args.(type) {
	case *listInput:
		return &recordScan{&q.Cursor, q.Source, q.SessionID, q.Version, "items"}
	case *analysis:
		if q.Limit == 0 {
			q.Limit = defaultExamples
		}
		return &recordScan{&q.Cursor, q.Source, q.SessionID, q.Version, "report"}
	case interface{ toolExtension() *extension }:
		e := q.toolExtension()
		return &recordScan{&e.Cursor, e.Source, e.SessionID, e.Version, strings.TrimPrefix(name, "records_")}
	case *bodyInput:
		if q.Limit == 0 {
			q.Limit = defaultBodyBytes
		}
		q.Limit = min(q.Limit, maxBodyBytes)
	}
	return nil
}

func isRecordRead(name string) bool {
	return strings.HasPrefix(name, "records_") || name == "session_get" || name == "sessions_list"
}

func (p *phone) readRecords(ctx context.Context, name string, args any) (map[string]any, error) {
	scan := prepareRecords(name, args)
	var out map[string]any
	var err error
	if scan != nil && (scan.source == "liveHistory" || scan.source == "closedHistory") {
		if p.pin != nil {
			p, err = p.pin()
			if err != nil {
				return nil, err
			}
		}
		out, err = scan.read(ctx, p, name, args)
	} else {
		err = p.post(ctx, name, args, &out)
	}
	if err != nil {
		return nil, err
	}
	return fitRecordResult(name, out)
}

// A page with data is always user-visible, even if scanComplete is false.
// Analysis and extension cursors may be single use. Never replay one after
// an error, or follow a cursor belonging to the next page of results.
func (s *recordScan) pending(out map[string]any) bool {
	if s.result == "items" {
		items, ok := out["items"].([]any)
		return ok && len(items) == 0
	}
	return out[s.result] == nil
}

func (s *recordScan) read(ctx context.Context, p *phone, name string, args any) (map[string]any, error) {
	// A soft deadline between requests leaves the last returned cursor
	// usable. Interrupting an in-flight request could consume that cursor.
	until := time.Now().Add(scanWindow)
	if deadline, ok := ctx.Deadline(); ok && deadline.Add(-time.Second).Before(until) {
		until = deadline.Add(-time.Second)
	}
	seen := map[string]bool{*s.cursor: true}
	var total, scanned float64
	var instance string
	for page := 1; ; page++ {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		var out map[string]any
		if err := p.post(ctx, name, args, &out); err != nil {
			return nil, err
		}
		next, _ := out["nextCursor"].(string)
		pending := next != "" && s.pending(out)
		if page == 1 && !pending {
			return out, nil
		}
		version, _ := out["version"].(string)
		count, hasCount := out["total"].(float64)
		current, hasProgress := out["scanned"].(float64)
		id, _ := out["instanceId"].(string)
		if page == 1 {
			if s.version == "" {
				s.version = version
			}
			total, instance = count, id
		}
		if version == "" || version != s.version || out["source"] != s.source ||
			id != instance || out["sessionId"] != nil && out["sessionId"] != s.session ||
			!hasCount || count != total || !hasProgress || current < scanned || current > total {
			return nil, errors.New("revision_conflict")
		}
		if !pending {
			return out, nil
		}
		// Ordered lists can finish scanning exactly at a batch boundary
		// and still need one request to materialize their first items.
		if seen[next] || current <= scanned || (current == total && s.result != "items") || (current < total && out["scanComplete"] != false) {
			return nil, errors.New("cursor_expired")
		}
		if page >= maxScanPages || !time.Now().Before(until) {
			out["scanPending"] = true
			return out, nil
		}
		seen[next] = true
		scanned, *s.cursor = current, next
	}
}

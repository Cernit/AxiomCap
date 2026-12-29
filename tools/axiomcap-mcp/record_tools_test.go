package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"reflect"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/jsonschema-go/jsonschema"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

type toolJSON = map[string]any

func recordPhone(t *testing.T, reply func(string, toolJSON) toolJSON) *phone {
	t.Helper()
	return &phone{request: func(_ context.Context, method, path string, data []byte) (*http.Response, error) {
		var args toolJSON
		if method != "POST" || json.Unmarshal(data, &args) != nil {
			return nil, errors.New("unexpected request")
		}
		out := reply(strings.TrimPrefix(path, "/v1/"), args)
		if out == nil {
			return nil, unavailable
		}
		body, err := json.Marshal(out)
		if err != nil {
			return nil, err
		}
		return &http.Response{StatusCode: http.StatusOK, Body: io.NopCloser(bytes.NewReader(body))}, nil
	}}
}

func recordCall(t *testing.T, c *mcp.ClientSession, name string, args toolJSON) toolJSON {
	t.Helper()
	reply, err := c.CallTool(t.Context(), &mcp.CallToolParams{Name: name, Arguments: args})
	if err != nil || reply.IsError || len(reply.Content) != 1 {
		t.Fatalf("%s: %v %+v", name, err, reply)
	}
	text := reply.Content[0].(*mcp.TextContent).Text
	var out toolJSON
	data, err := json.Marshal(reply.StructuredContent)
	if err != nil || json.Unmarshal([]byte(text), &out) != nil || string(data) != text || len(text) > recordByteLimit {
		t.Fatalf("invalid tool result for %s (%d bytes)", name, len(text))
	}
	return out
}

func TestMCPRecordPageSizes(t *testing.T) {
	p := recordPhone(t, func(_ string, args toolJSON) toolJSON { return args })
	c := connectTestClient(t, p)
	for _, tt := range []struct {
		name    string
		limit   int
		display bool
		want    int
	}{
		{"records_list", 0, false, 10}, {"records_list", 1, false, 1}, {"records_list", 80, false, 20},
		{"records_list", 80, true, 10}, {"records_analyze", 0, false, 3}, {"records_analyze", 20, false, 20},
		{"records_body", 0, false, 1024}, {"records_body", 33, false, 33}, {"records_body", 65536, false, 2048},
	} {
		q := toolJSON{"source": "liveHistory", "sessionId": "s"}
		if tt.display {
			q["includeContext"] = true
		}
		if tt.limit > 0 {
			q["limit"] = tt.limit
		}
		if tt.name == "records_body" {
			delete(q, "sessionId")
			q["ref"], q["version"], q["direction"] = toolJSON{"sessionId": "s", "instanceId": "i", "recordId": "r"}, "v", "response"
		}
		out := recordCall(t, c, tt.name, q)
		if out["limit"] != float64(tt.want) {
			t.Errorf("%+v got %v", tt, out)
		}
	}
	// Direct API clients retain v1 paging defaults.
	var direct toolJSON
	if err := p.post(t.Context(), "records_list", listInput{}, &direct); err != nil || direct["limit"] != nil {
		t.Fatal(err, direct)
	}
	if err := p.post(t.Context(), "records_list", toolJSON{"limit": 80, "includeContext": true}, &direct); err != nil || direct["limit"] != float64(80) {
		t.Fatal("CLI page size", err, direct)
	}
	// A cached 2.6 tool declaration can send 80. Only the limit may change.
	args := toolJSON{"source": "workingSet", "sessionId": "s", "limit": 80, "filter": toolJSON{"host": "test.local", "isFailure": false}}
	out := recordCall(t, c, "records_list", args)
	if out["limit"] != float64(10) || !reflect.DeepEqual(out["filter"], args["filter"]) {
		t.Fatal("legacy page altered query", out)
	}
}

func TestMCPAdvertisedLimits(t *testing.T) {
	c := connectTestClient(t, recordPhone(t, func(_ string, args toolJSON) toolJSON { return args }))
	list, err := c.ListTools(t.Context(), &mcp.ListToolsParams{})
	if err != nil {
		t.Fatal(err)
	}
	want := map[string]int{"records_list": 20, "records_analyze": 20, "records_body": 2048, "sessions_list": 10, "records_fields": 10}
	for _, tool := range list.Tools {
		maximum, ok := want[tool.Name]
		if !ok {
			continue
		}
		var schema jsonschema.Schema
		raw, err := json.Marshal(tool.InputSchema)
		if err != nil || json.Unmarshal(raw, &schema) != nil {
			t.Fatal("invalid schema", tool.Name)
		}
		checkLimit := func(s *jsonschema.Schema, limit int) {
			t.Helper()
			if s == nil || s.Properties["limit"] == nil || s.Properties["limit"].Maximum == nil ||
				*s.Properties["limit"].Maximum != float64(limit) {
				t.Fatalf("%s: expected limit %d", tool.Name, limit)
			}
		}
		checkLimit(&schema, maximum)
		if tool.Name == "records_list" {
			checkLimit(schema.Then, 10)
		}
		delete(want, tool.Name)
	}
	if len(want) != 0 {
		t.Fatal("tools missing", want)
	}
}

func TestMCPRecordScanPreservesArgumentsAndStopsAtFirstData(t *testing.T) {
	var calls atomic.Int32
	filter := toolJSON{"host": "test.local", "isFailure": false, "minutes": float64(5), "nowMs": float64(321), "order": "oldest"}
	p := recordPhone(t, func(name string, args toolJSON) toolJSON {
		n := calls.Add(1)
		if name != "records_list" || args["source"] != "liveHistory" || args["version"] != "v" || args["sessionId"] != "s" ||
			args["limit"] != float64(5) || !reflect.DeepEqual(args["filter"], filter) || args["cursor"] != fmt.Sprint(n-1) {
			t.Errorf("changed scan arguments: %+v", args)
		}
		out := toolJSON{"source": "liveHistory", "version": "v", "scanned": min(n*1024, 2048), "total": 2048, "scanComplete": n >= 2, "nextCursor": fmt.Sprint(n), "items": []any{}}
		if n == 3 {
			out["items"] = []any{toolJSON{"ref": toolJSON{"recordId": "r"}}}
			out["incomplete"], out["partialRecords"] = true, 7
		}
		if n > 3 {
			return nil
		}
		return out
	})
	var pinned atomic.Int32
	unbound := &phone{pin: func() (*phone, error) { pinned.Add(1); return p, nil }}
	c := connectTestClient(t, unbound)
	out := recordCall(t, c, "records_list", toolJSON{"sessionId": "s", "source": "liveHistory", "version": "v", "cursor": "0", "limit": 5, "filter": filter})
	if calls.Load() != 3 || pinned.Load() != 1 || out["nextCursor"] != "3" || out["incomplete"] != true || out["partialRecords"] != float64(7) || len(out["items"].([]any)) != 1 {
		t.Fatal(out, calls.Load(), pinned.Load())
	}
}

func TestMCPAnalysisAndExtensionScans(t *testing.T) {
	p := recordPhone(t, func(name string, args toolJSON) toolJSON {
		if name == "records_analyze" && args["includeContext"] != true {
			t.Error("dropped analysis context flag", args)
		}
		out := toolJSON{"instanceId": "i", "sessionId": "s", "source": "closedHistory", "version": "v", "total": 3000, "scanned": 1024, "scanComplete": false, "nextCursor": "a"}
		if args["cursor"] == nil {
			return out
		}
		if args["cursor"] != "a" {
			t.Error("read past first result", args)
			return nil
		}
		key := strings.TrimPrefix(name, "records_")
		if name == "records_analyze" {
			key = "report"
			delete(out, "nextCursor")
		} else {
			out["nextCursor"] = "more"
		}
		// An unreadable row can leave scanComplete false on the last page.
		out[key], out["scanned"], out["incomplete"], out["unreadable"] = toolJSON{"count": 2999}, 3000, true, 1
		return out
	})
	c := connectTestClient(t, p)
	for _, key := range []string{"analyze", "checks", "fields", "tags", "messages"} {
		q := toolJSON{"source": "closedHistory", "sessionId": "s", "version": "v"}
		if key == "analyze" {
			q["includeContext"] = true
		}
		out := recordCall(t, c, "records_"+key, q)
		if key == "analyze" {
			key = "report"
		}
		if out[key] == nil || out["unreadable"] != float64(1) || out["incomplete"] != true || out["scanPending"] != nil {
			t.Fatal(key, out)
		}
	}
}

func TestMCPScanDoesNotReplayOrMixSnapshots(t *testing.T) {
	for _, tt := range []struct {
		key   string
		value any
		want  string
	}{
		{"nextCursor", "first", "cursor_expired"},
		{"scanned", 1, "cursor_expired"},
		{"version", "other", "revision_conflict"},
		{"source", "closedHistory", "revision_conflict"},
		{"sessionId", "other", "revision_conflict"},
		{"instanceId", "other", "revision_conflict"},
		{"total", 11, "revision_conflict"},
		{"disconnect", true, unavailable.Error()},
		{"cancel", true, context.Canceled.Error()},
	} {
		t.Run(tt.key, func(t *testing.T) {
			ctx, cancel := context.WithCancel(t.Context())
			defer cancel()
			var calls int
			p := recordPhone(t, func(_ string, args toolJSON) toolJSON {
				calls++
				page := toolJSON{"source": "liveHistory", "sessionId": "s", "instanceId": "i", "version": "v", "scanned": calls, "total": 10, "scanComplete": false, "nextCursor": "first"}
				if calls == 1 {
					return page
				}
				if calls != 2 || args["cursor"] != "first" {
					t.Fatal("replayed a cursor", args)
				}
				page["nextCursor"] = "second"
				if tt.key == "disconnect" {
					return nil
				}
				if tt.key == "cancel" {
					cancel()
				}
				page[tt.key] = tt.value
				return page
			})
			out, err := p.readRecords(ctx, "records_analyze", &analysis{SessionID: "s", Source: "liveHistory"})
			if err == nil || err.Error() != tt.want || calls != 2 || out != nil {
				t.Fatal(err, out, calls)
			}
		})
	}
}

func TestMCPScanBoundAndResume(t *testing.T) {
	var calls int
	p := recordPhone(t, func(_ string, args toolJSON) toolJSON {
		if calls > 0 && args["cursor"] != fmt.Sprint(calls) {
			t.Fatalf("cursor replay or skip: %v", args)
		}
		calls++
		out := toolJSON{"version": "v", "source": "liveHistory", "total": maxScanPages + 1, "scanned": calls, "scanComplete": false, "nextCursor": fmt.Sprint(calls)}
		if calls > maxScanPages {
			delete(out, "nextCursor")
			out["scanComplete"], out["report"] = true, toolJSON{"http": calls}
		}
		return out
	})
	q := &analysis{SessionID: "s", Source: "liveHistory"}
	out, err := p.readRecords(t.Context(), "records_analyze", q)
	if err != nil || calls != maxScanPages || out["scanPending"] != true || out["report"] != nil {
		t.Fatal(err, calls, out)
	}
	q = &analysis{SessionID: "s", Source: "liveHistory", Cursor: out["nextCursor"].(string)}
	out, err = p.readRecords(t.Context(), "records_analyze", q)
	if err != nil || calls != maxScanPages+1 || out["report"] == nil || out["scanPending"] != nil {
		t.Fatal(err, calls, out)
	}
	calls = 0
	ctx, cancel := context.WithTimeout(t.Context(), 900*time.Millisecond)
	defer cancel()
	out, err = p.readRecords(ctx, "records_analyze", &analysis{SessionID: "s", Source: "liveHistory"})
	if err != nil || calls != 1 || out["scanPending"] != true || out["nextCursor"] != "1" {
		t.Fatal(err, calls, out)
	}
}

package main

import (
	"context"
	"encoding/json"
	"errors"
	"slices"
	"strings"
)

// These grants are independent of config access and of any mutation grant.
// Decoding an active type exposes its name, never the rest of the catalog.
var analysisTools = []string{
	"bytes_transform", "bytes_smart_decode", "records_protobuf", "rules_preview",
	"scripts_check", "scripts_test", "plugin_actions", "plugin_tool", "plugin_transform",
	"plugin_inspect", "plugin_session",
}

func validAnalysisGrant(cmd command) bool {
	if !validGrant(cmd.AnalysisTools, analysisTools) {
		return false
	}
	for _, op := range cmd.AnalysisTools {
		if strings.HasPrefix(op, "plugin_") && !slices.Contains(cmd.AnalysisTools, "plugin_actions") {
			return false
		}
		switch op {
		case "records_protobuf":
			if len(cmd.IDs) == 0 || !slices.Contains(cmd.DetailFields, "bodies") {
				return false
			}
		case "rules_preview":
			if len(cmd.IDs) == 0 {
				return false
			}
		case "scripts_test", "plugin_inspect", "plugin_session":
			if len(cmd.IDs) == 0 || !slices.Contains(cmd.QueryFields, "targets") {
				return false
			}
			if op == "scripts_test" && (!slices.Contains(cmd.DetailFields, "url") ||
				!slices.Contains(cmd.DetailFields, "headers") || !slices.Contains(cmd.DetailFields, "bodies")) {
				return false
			}
		}
	}
	return true
}

func (c readClient) canUseTool(op string) bool {
	if op == "protobuf_types" {
		op = "records_protobuf"
	}
	return c.local || slices.Contains(c.tools, op)
}

func (c readClient) addAnalysisTools(caps *readCapabilities) {
	for _, op := range analysisTools {
		if !c.canUseTool(op) || strings.HasPrefix(op, "plugin_") {
			continue
		}
		if op == "records_protobuf" {
			caps.Operations = append(caps.Operations, "protobuf_types")
		}
		caps.Operations = append(caps.Operations, op)
	}
	if c.canUseTool("plugin_actions") {
		c.addPluginActions(caps)
	} else if c.canRead("tags") {
		caps.TagRevision = readDigest(c.grant, c.e.plugins.currentTags())
	}
}

func toolInputLimit(op string) int {
	switch op {
	case "bytes_transform", "bytes_smart_decode", "plugin_transform":
		return 344 << 10 // 256 KiB as padded Base64, plus the envelope
	case "scripts_check", "scripts_test", "plugin_tool", "plugin_session":
		return 128 << 10
	case "rules_preview":
		return 16 << 10
	}
	return maxReadInput
}

var errOutputLimit = errors.New("output_limit")

// Validate v1 inputs identically at JNI and HTTP. Neither path can pass an
// exchange, a plugin program, a path, or an unrestricted JNI command.
func callTool[Q, R any](ctx context.Context, raw []byte, limit int, call func(context.Context, Q) (R, error)) (any, error) {
	var q Q
	if !decodeRequest(raw, &q, limit) {
		return nil, errReadInvalid
	}
	return call(ctx, q)
}

func (c readClient) analysisTool(ctx context.Context, op string, raw []byte) (any, error) {
	if !c.canUseTool(op) {
		return nil, errReadForbidden
	}
	// Share the two bounded read slots with archive lookups, never a live
	// capture/forwarding slot. No grant-derived cache of samples or results.
	if err := c.e.reads.acquire(ctx); err != nil {
		return nil, err
	}
	defer c.e.reads.release()
	limit := toolInputLimit(op)
	var result any
	var err error
	switch op {
	case "bytes_transform":
		return callTool(ctx, raw, limit, transformBytes)
	case "bytes_smart_decode":
		return callTool(ctx, raw, limit, smartBytes)
	case "protobuf_types":
		return callTool(ctx, raw, limit, c.protoTypes)
	case "records_protobuf":
		result, err = callTool(ctx, raw, limit, c.recordProtobuf)
	case "rules_preview":
		return callTool(ctx, raw, limit, c.previewRule)
	case "scripts_check":
		return callTool(ctx, raw, limit, checkDraft)
	case "scripts_test":
		result, err = callTool(ctx, raw, limit, c.testDraft)
	case "plugin_actions":
		return callTool(ctx, raw, limit, c.pluginActions)
	case "plugin_tool":
		result, err = callTool(ctx, raw, limit, c.pluginTool)
	case "plugin_transform":
		result, err = callTool(ctx, raw, limit, c.pluginTransform)
	case "plugin_inspect":
		result, err = callTool(ctx, raw, limit, c.pluginInspect)
	case "plugin_session":
		result, err = callTool(ctx, raw, limit, c.pluginSession)
	default:
		return nil, errReadMissing
	}
	if err != nil {
		return nil, err
	}
	// Account for escaping and nested strings too. Never truncate a JSON
	// document, a script edit or a plugin report and present it as complete.
	data, err := json.Marshal(result)
	if err != nil || len(data) >= 1<<20 {
		return nil, errOutputLimit
	}
	// Encoding a large view can overlap an update. Check the snapshot one
	// last time, including for replies without a view or with a VM notice.
	switch r := result.(type) {
	case pluginReport:
		if r.revision != c.pluginRevision() {
			return nil, errReadRevision
		}
	case protobufResult:
		if r.SchemaVersion != c.e.schemas.active.Load().typeVersion() {
			return nil, errReadRevision
		}
	}
	return json.RawMessage(data), ctx.Err()
}

// Unlike records_get, a preview must be pinned to a specific list version.
// messageRows checks the instance, session, source and archive identity and
// reads only the retained frame, never any separately saved body suffix.
func (c readClient) sample(ctx context.Context, q recordLookup) (Exchange, bool, error) {
	if q.Version == "" {
		return Exchange{}, false, errReadInvalid
	}
	opt := messageQueryOptions{Source: q.Source, Version: q.Version}
	x, _, gap, err := c.messageRows(ctx, opt, q.Ref, q.Ref)
	return x, gap || x.Partial, err
}

type toolPage[T any] struct {
	pageInfo
	Items []T `json:"items"`
}

func pageTools[T any](ctx context.Context, c readClient, q pageRequest, kind, version string, items []T) (toolPage[T], error) {
	if !q.valid() {
		return toolPage[T]{}, errReadInvalid
	}
	key := readDigest(c.grant, kind, version, q.size())
	start, err := c.e.reads.resume(q.Cursor, key)
	if err != nil {
		return toolPage[T]{}, err
	}
	page := toolPage[T]{pageInfo: pageInfo{Version: version, Total: len(items)}, Items: []T{}}
	left := 960 << 10
	for i := start; i < min(len(items), start+q.size()); i++ {
		if err := ctx.Err(); err != nil {
			return toolPage[T]{}, err
		}
		raw, err := json.Marshal(items[i])
		if err != nil || len(raw) > left {
			if len(page.Items) == 0 {
				return toolPage[T]{}, errOutputLimit
			}
			break
		}
		left -= len(raw) + 1
		page.Items = append(page.Items, items[i])
	}
	if end := start + len(page.Items); end < len(items) {
		page.Next = c.e.reads.next(key, end)
	}
	return page, nil
}

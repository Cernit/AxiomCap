package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"slices"
	"time"

	"dev.axiomcap/remote"
)

const maxReadInput = remote.DefaultInput

// A local query can also contain the 500-row tag snapshot and up to 64
// target rules. This limit never applies to network requests.
const maxLocalQuery = 8 << 20

func decodeRead(raw []byte, q any) bool {
	return decodeRequest(raw, q, maxReadInput)
}

func decodeRequest(raw []byte, q any, limit int) bool {
	return len(raw) <= limit && scanJSON(raw, 4096, true) == nil && decodeBounded(raw, q, limit)
}

func decodeBounded(raw []byte, q any, limit int) bool {
	if len(raw) > limit {
		return false
	}
	raw = bytes.TrimSpace(raw)
	if len(raw) == 0 || raw[0] != '{' || !json.Valid(raw) {
		return false
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	d.DisallowUnknownFields()
	return d.Decode(q) == nil
}

// Validate v1 inputs identically at JNI and HTTP. Neither path can pass an
// exchange, a plugin program, a path, or an unrestricted JNI command.
func callRequest[Q, R any](ctx context.Context, raw []byte, limit int, call func(context.Context, Q) (R, error)) (any, error) {
	var q Q
	if !decodeRequest(raw, &q, limit) {
		return nil, errReadInvalid
	}
	return call(ctx, q)
}

func callRead[Q, R any](ctx context.Context, raw []byte, call func(context.Context, Q) (R, error)) (any, error) {
	return callRequest(ctx, raw, maxReadInput, call)
}

func localRead[Q, R any](raw json.RawMessage, limit int, call func(context.Context, Q) (R, error)) (any, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var q Q
	if !decodeBounded(raw, &q, limit) {
		return nil, errReadInvalid
	}
	result, err := call(ctx, q)
	if errors.Is(err, context.DeadlineExceeded) {
		return nil, errors.New("timeout")
	}
	return result, err
}

// Keep the Android snapshot budget separate from the public v1 limits.
// Remote requests always pass the stricter JSON scan in callRead.
func queryRead[Q, R any](ctx context.Context, raw []byte, local bool, localLimit int, call func(context.Context, Q) (R, error)) (any, error) {
	if local {
		return localRead(raw, localLimit, call)
	}
	return callRequest(ctx, raw, min(localLimit, remote.FilterInput), call)
}

// Only read operations shared by JNI and /v1 belong here. Capture control,
// mutations and local snapshots have transport-specific entry points.
func (c readClient) readOperation(ctx context.Context, op string, raw []byte) (any, error) {
	switch op {
	case "sessions_list":
		return queryRead(ctx, raw, c.local, maxReadInput, c.listSessions)
	case "guard_events":
		return queryRead(ctx, raw, c.local, maxReadInput, c.guardEvents)
	case "plugins_list":
		return queryRead(ctx, raw, c.local, maxReadInput, c.installed)
	case "session_get":
		return queryRead(ctx, raw, c.local, maxReadInput, c.getSession)
	case "records_explore":
		return queryRead(ctx, raw, c.local, maxReadInput, c.fields)
	case "records_list":
		return queryRead(ctx, raw, c.local, maxLocalQuery, c.listPage)
	case "records_messages":
		return queryRead(ctx, raw, c.local, maxLocalQuery, c.readMessages)
	case "records_tags":
		return queryRead(ctx, raw, c.local, maxLocalQuery, c.readTags)
	case "records_fields":
		return queryRead(ctx, raw, c.local, maxLocalQuery, c.readFieldGroups)
	case "records_checks":
		return queryRead(ctx, raw, c.local, maxLocalQuery, c.readChecks)
	case "records_analyze":
		return queryRead(ctx, raw, c.local, maxLocalQuery, c.analyzeRecords)
	case "records_inspect":
		return queryRead(ctx, raw, c.local, maxReadInput, c.inspectRecord)
	case "records_compare":
		return queryRead(ctx, raw, c.local, maxReadInput, c.compareRecords)
	case "records_body":
		return queryRead(ctx, raw, c.local, maxReadInput, c.body)
	case "records_get":
		return queryRead(ctx, raw, c.local, maxReadInput, c.recordDetails)
	}
	if op == "protobuf_types" || slices.Contains(analysisTools, op) {
		if c.local {
			var cancel context.CancelFunc
			ctx, cancel = context.WithTimeout(ctx, 5*time.Second)
			defer cancel()
		}
		return c.analysisTool(ctx, op, raw)
	}
	if c.local {
		return nil, errors.New("未知操作")
	}
	return nil, errReadMissing
}

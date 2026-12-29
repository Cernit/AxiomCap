package main

import (
	"encoding/base64"
	"fmt"
	"reflect"
	"strings"
	"testing"
	"unicode/utf8"
)

func TestMCPBudgetForDenseTextAndEscapedBody(t *testing.T) {
	for _, text := range []string{strings.Repeat("xQ", 2400), strings.Repeat("界", 1600), strings.Repeat("\x01", 1024), strings.Repeat("7", 9000)} {
		if fitsRecordBudget(toolJSON{"data": text}) {
			t.Fatalf("oversized value classified as ordinary prose (%d bytes)", len(text))
		}
	}
	data := strings.Repeat("<\x01&>", 512)
	p := recordPhone(t, func(_ string, args toolJSON) toolJSON {
		if args["limit"] != float64(2048) {
			t.Error(args)
		}
		return toolJSON{"data": data, "bytes": len(data), "offset": 34, "nextOffset": 34 + len(data), "encoding": "utf8", "incomplete": true, "partial": true}
	})
	out := recordCall(t, connectTestClient(t, p), "records_body", toolJSON{
		"ref": toolJSON{"sessionId": "s", "instanceId": "i", "recordId": "r"}, "source": "liveHistory", "version": "v", "encoding": "utf8", "direction": "response", "limit": 65536, "offset": 34,
	})
	decoded, err := base64.StdEncoding.DecodeString(out["data"].(string))
	if err != nil || string(decoded) != data || out["encoding"] != "base64" || out["nextOffset"] != float64(34+len(data)) || out["bytes"] != float64(len(data)) || out["partial"] != true || out["incomplete"] != true {
		t.Fatal(err, out["encoding"], len(decoded))
	}
}

func TestMCPBudgetPreservesPagedReferences(t *testing.T) {
	rows := make([]any, 10)
	for i := range rows {
		rows[i] = toolJSON{"ref": toolJSON{"recordId": fmt.Sprint(i)}, "atMs": i, "isFailure": true, "partial": false, "method": "GET", "context": toolJSON{"path": strings.Repeat("路径", 240)}}
	}
	page := toolJSON{"items": rows, "nextCursor": "next", "source": "liveHistory", "version": "v", "total": 100000, "matched": 50000, "incomplete": true}
	out, err := fitRecordResult("records_list", page)
	if err != nil || !fitsRecordBudget(out) || out["mcpOmitted"] == nil || out["nextCursor"] != "next" || out["version"] != "v" || out["incomplete"] != true || out["matched"] != 50000 {
		t.Fatal(err, out)
	}
	items := out["items"].([]any)
	if len(items) != len(rows) {
		t.Fatal("lost rows")
	}
	for i, item := range items {
		row := item.(toolJSON)
		if row["ref"].(toolJSON)["recordId"] != fmt.Sprint(i) || row["isFailure"] != true || row["partial"] != false {
			t.Fatal(row)
		}
		if display, ok := row["context"].(toolJSON); ok && (display["truncated"] != true || !utf8.ValidString(display["path"].(string))) {
			t.Fatal("invalid context", display)
		}
	}
}

func TestMCPBudgetKeepsAnalysisCountsAndExamples(t *testing.T) {
	ids := make([]any, 20)
	for i := range ids {
		ids[i] = fmt.Sprintf("%024d", i)
	}
	groups := toolJSON{}
	for i := range 15 {
		groups[fmt.Sprint(i)] = toolJSON{"count": 25000, "ids": ids}
	}
	latency := toolJSON{"p95Ms": 1234}
	outcomes := toolJSON{"confirmedFailures": 25000, "knownNonFailures": 74993, "unknown": 7, "partialRecords": 16, "encryptedConnections": 3}
	reasons := []any{"unknownOutcome"}
	result, err := fitRecordResult("records_analyze", toolJSON{
		"version": "v", "scanned": 100000, "matched": 100000, "incomplete": true, "unknownFailures": 7,
		"incompleteReasons": reasons,
		"report":            toolJSON{"outcomes": outcomes, "http": 100000, "failures": 25000, "latency": latency, "diagnosis": groups, "ranked": ids},
	})
	if err != nil || !fitsRecordBudget(result) || result["mcpOmitted"] == nil || result["scanned"] != 100000 || result["unknownFailures"] != 7 || result["incomplete"] != true {
		t.Fatal(err, result)
	}
	report := result["report"].(toolJSON)
	diagnosis := report["diagnosis"].(toolJSON)
	if !reflect.DeepEqual(report["outcomes"], outcomes) || !reflect.DeepEqual(result["incompleteReasons"], reasons) || report["failures"] != 25000 || len(diagnosis) != 15 || !reflect.DeepEqual(report["latency"], latency) {
		t.Fatal(report)
	}
	for _, group := range diagnosis {
		g := group.(toolJSON)
		samples := g["ids"].([]any)
		if g["count"] != 25000 || len(samples) == 0 || len(samples) >= 20 || samples[0] != ids[0] {
			t.Fatal(g)
		}
	}
}

func TestMCPBudgetPreservesPreviewRowsAndRejectsUnsplittableData(t *testing.T) {
	items := make([]any, 10)
	for i := range items {
		items[i] = toolJSON{"name": fmt.Sprint(i), "a": strings.Repeat("视", 512), "b": nil, "changed": true}
	}
	result, err := fitRecordResult("records_compare", toolJSON{"fields": items, "nextCursor": "more", "total": 100, "changed": 47})
	if err != nil || result["mcpOmitted"] == nil || len(result["fields"].([]any)) != 10 || result["changed"] != 47 || result["nextCursor"] != "more" {
		t.Fatal(err, result)
	}
	for i, row := range items {
		field := row.(toolJSON)
		if !utf8.ValidString(field["a"].(string)) || field["truncated"] != true || field["b"] != nil || field["name"] != fmt.Sprint(i) {
			t.Fatal(field)
		}
	}
	out, err := fitRecordResult("records_protobuf", toolJSON{"data": strings.Repeat("private", 5000), "nextCursor": "skip"})
	if err == nil || out != nil || strings.Contains(err.Error(), "private") {
		t.Fatal("leaked oversized result or skipped a page", err)
	}
}

package main

import (
	"slices"
	"strings"
	"testing"

	"dev.axiomcap/engine/internal/query"
)

func TestRemoteQuerySharedResults(t *testing.T) {
	d := startRemoteTest(t)
	id := importShop(t, d.e, d.root)
	other := importShop(t, d.e, d.root)
	web, ai := d.pair("web"), d.pair("mcp")
	for _, p := range []testPeer{web, ai} {
		var caps remoteCapabilities
		d.post(p, "capabilities", "{}", 200, &caps)
		if !slices.Equal(caps.QueryFields, queryFields) {
			t.Fatal(caps.QueryFields)
		}
		for _, op := range []string{"snapshot_select", "query_scope", "query_presets"} {
			d.post(p, op, "{}", 404, nil)
		}
	}
	for _, source := range []string{workingSet, closedHistory} {
		for _, tc := range shopQueries(t) {
			q := recordsQuery{SessionID: id, Source: source, Filter: tc.Filter}
			var page recordsPage
			raw := d.post(web, "records_list", q, 200, &page)
			if len(page.Items) != len(tc.IDs) || page.Matched != len(tc.IDs) || !page.ScanComplete || page.Next != "" {
				t.Fatalf("%s %s: %+v", source, tc.Name, page)
			}
			for i, item := range page.Items {
				if item.Ref.RecordID != d.e.order[tc.IDs[i]-1] {
					t.Fatalf("wrong order %s %s", source, tc.Name)
				}
			}
			for _, word := range []string{"try again", "Lime", "第一次库存", "fruit", "page=", "demo-only"} {
				if strings.Contains(raw, word) {
					t.Fatal("returned sensitive text")
				}
			}
			var second recordsPage
			d.post(ai, "records_list", q, 200, &second)
			if second.Matched != page.Matched || !slices.EqualFunc(second.Items, page.Items, func(a, b recordSummary) bool { return a.Ref == b.Ref }) {
				t.Fatal("different projections")
			}
			q.SessionID = other
			d.post(web, "records_list", q, 200, nil)
		}
	}
	d.host(command{Op: "remoteRevoke", ID: web.id})
	d.post(web, "records_list", "{}", 401, nil)
	again := d.pair("web")
	for _, scope := range []string{"all", "messages", "headers", "comment", "request", "response", "requestBody", "responseBody"} {
		q := recordsQuery{SessionID: id, Source: workingSet, Filter: recordFilter{Text: &query.TextQuery{Term: "try again", Scope: scope}}}
		d.post(again, "records_list", q, 200, nil)
	}
	for _, input := range []string{
		`"filter":{"methods":["not a method"]}`, `"queryFields":["bodies"]`, `"results":{"textIds":[]}`,
		`"filter":{"textIds":[]}`, `"filter":{"grant":"android"}`, `"filter":null`, `"filter":{"scope":null}`,
		`"filter":{"isFailure":null}`, `"filter":{"scope":[{"address":"example.test","enabled":null}]}`,
	} {
		d.post(ai, "records_list", `{"sessionId":"`+id+`","source":"workingSet",`+input+`}`, 400, nil)
	}
	d.post(again, "records_list", recordsQuery{SessionID: id, Source: workingSet,
		Filter: recordFilter{Text: &query.TextQuery{Scope: "requestBody", Term: "null"}}}, 200, nil)
}

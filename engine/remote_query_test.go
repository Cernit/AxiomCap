package main

import (
	"slices"
	"strings"
	"testing"

	"dev.axiomcap/engine/internal/query"
)

func TestRemoteQueryGrantsAndSharedResults(t *testing.T) {
	d := startRemoteTest(t)
	id := importShop(t, d.e, d.root)
	other := importShop(t, d.e, d.root)
	web, ai := d.pair("web"), d.pair("mcp")
	for _, fields := range [][]string{{"unknown"}, {"bodies", "bodies"}, {"*"}} {
		if _, err := d.e.remoteCommand(command{Op: "remoteApprove", ID: web.id, IDs: []string{id}, QueryFields: fields}); err != errReadInvalid {
			t.Fatal("invalid query grant", fields, err)
		}
	}
	d.host(command{Op: "remoteApprove", ID: web.id, IDs: []string{id}, QueryFields: queryFields})
	d.host(command{Op: "remoteApprove", ID: ai.id, IDs: []string{id}})
	for _, p := range []testPeer{web, ai} {
		var caps remoteCapabilities
		d.post(p, "capabilities", "{}", 200, &caps)
		if p == web && !slices.Equal(caps.QueryFields, queryFields) || p == ai && len(caps.QueryFields) != 0 {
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
			switch tc.Name {
			case "newest", "oldest", "duration", "size", "failures", "markers", "relative":
				d.post(ai, "records_list", q, 200, nil)
			default:
				d.post(ai, "records_list", q, 403, nil)
			}
			q.SessionID = other
			d.post(web, "records_list", q, 404, nil)
		}
	}
	d.host(command{Op: "remoteRevoke", ID: web.id})
	d.post(web, "records_list", "{}", 401, nil)
	limited := d.pair("web")
	d.host(command{Op: "remoteApprove", ID: limited.id, IDs: []string{id}, QueryFields: []string{"bodies"}})
	for _, scope := range []string{"all", "messages", "headers", "comment", "request", "response", "requestBody", "responseBody"} {
		q := recordsQuery{SessionID: id, Source: workingSet, Filter: recordFilter{Text: &query.TextQuery{Term: "try again", Scope: scope}}}
		status := 403
		if scope == "requestBody" || scope == "responseBody" {
			status = 200
		}
		d.post(limited, "records_list", q, status, nil)
	}
	for _, input := range []string{
		`"filter":{"methods":["not a method"]}`, `"queryFields":["bodies"]`, `"results":{"textIds":[]}`,
		`"filter":{"textIds":[]}`, `"filter":{"grant":"android"}`, `"filter":null`, `"filter":{"scope":null}`,
		`"filter":{"isFailure":null}`, `"filter":{"scope":[{"address":"example.test","enabled":null}]}`,
	} {
		d.post(ai, "records_list", `{"sessionId":"`+id+`","source":"workingSet",`+input+`}`, 400, nil)
	}
	d.post(limited, "records_list", recordsQuery{SessionID: id, Source: workingSet,
		Filter: recordFilter{Text: &query.TextQuery{Scope: "requestBody", Term: "null"}}}, 200, nil)
}

func TestQueryMinimalFieldGrants(t *testing.T) {
	// Check both the complete grant and each missing member independently.
	for _, tc := range []struct {
		filter   recordFilter
		required []string
	}{
		{recordFilter{Methods: []string{"GET"}, Protocols: []string{"DNS"}, Status: 2}, nil},
		{recordFilter{Host: "example.test"}, []string{"targets"}},
		{recordFilter{Target: "demo"}, []string{"targets"}},
		{recordFilter{Mime: "text/html"}, []string{"targets"}},
		{recordFilter{WithParameters: true}, []string{"targets"}},
		{recordFilter{HideStatic: true}, []string{"targets"}},
		{recordFilter{Scope: &[]query.Rule{}}, []string{"targets"}},
		{recordFilter{Site: &query.Site{Origin: "https://example.test"}}, []string{"targets"}},
		{recordFilter{Annotation: "note"}, []string{"annotations"}},
		{recordFilter{Query: "private"}, []string{"targets", "annotations"}},
		{recordFilter{Query: "private", Inline: true}, queryFields},
		{recordFilter{Text: &query.TextQuery{Term: "x", Scope: "all"}}, queryFields},
		{recordFilter{Text: &query.TextQuery{Term: "x", Scope: "request"}}, []string{"targets", "headers", "bodies"}},
		{recordFilter{Text: &query.TextQuery{Term: "x", Scope: "response"}}, []string{"targets", "headers", "bodies"}},
		{recordFilter{Text: &query.TextQuery{Term: "x", Scope: "headers"}}, []string{"headers"}},
		{recordFilter{Text: &query.TextQuery{Term: "x", Scope: "messages"}}, []string{"messages"}},
		{recordFilter{Text: &query.TextQuery{Term: "x", Scope: "comment", Negative: true}}, []string{"annotations"}},
		{recordFilter{Text: &query.TextQuery{Term: "x", Scope: "responseBody"}, Annotation: "note"}, []string{"annotations", "bodies"}},
	} {
		c := readClient{queryFields: tc.required}
		if _, err := c.compileFilter(tc.filter); err != nil {
			t.Errorf("rejected minimal grant %v: %v", tc.required, err)
		}
		for _, missing := range tc.required {
			c.queryFields = slices.DeleteFunc(slices.Clone(queryFields), func(s string) bool { return s == missing })
			if _, err := c.compileFilter(tc.filter); err != errReadForbidden {
				t.Errorf("allowed without %s: %+v %v", missing, tc.filter, err)
			}
		}
	}
}

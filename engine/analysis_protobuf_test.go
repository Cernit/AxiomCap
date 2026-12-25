package main

import (
	"encoding/json"
	"net/http"
	"os"
	"reflect"
	"slices"
	"strings"
	"testing"
)

func (d *remoteTest) loadHTTP(file string) string {
	d.t.Helper()
	data, err := os.ReadFile("../tools/" + file)
	if err != nil {
		d.t.Fatal(err)
	}
	out, err := d.e.importHTTP(data, "https", d.root)
	if err != nil {
		d.t.Fatal(err)
	}
	return out.(map[string]string)["Session"]
}

func TestAnalysisProtobufAcrossSourcesAndClients(t *testing.T) {
	d := startRemoteTest(t)
	ex := analysisExamples(t).Proto
	id := d.loadHTTP("netlab-grpc-web.http")
	plain := d.loadHTTP("netlab-protobuf.http")
	cmd := command{Op: "protoSchema", Action: "import", Path: t.TempDir(), Files: []schemaFile{netlabSchema(t)}}
	lib, err := d.e.schemas.command(cmd)
	if err != nil {
		t.Fatal(err)
	}
	web, ai := d.pair("web"), d.pair("mcp")
	d.allowTools(web, id, plain)
	d.host(command{Op: "remoteApprove", ID: ai.id, IDs: []string{id, plain}, DetailFields: []string{"bodies"}, AnalysisTools: []string{"records_protobuf"}})
	var types toolPage[string]
	d.localTool("protobuf_types", pageRequest{}, &types)
	if !slices.Equal(types.Items, lib.Types) || len(types.Items) != 2 {
		t.Fatal(types)
	}
	for _, p := range []testPeer{web, ai} {
		d.post(p, "schema_list", "{}", 403, nil)
		var first, next toolPage[string]
		q := pageRequest{Limit: 1}
		raw := d.post(p, "protobuf_types", q, 200, &first)
		if strings.Contains(raw, "inventory.proto") || strings.Contains(raw, lib.Active) || first.Version != types.Version || first.Next == "" {
			t.Fatal(raw)
		}
		q.Cursor = first.Next
		d.post(p, "protobuf_types", q, 200, &next)
		if next.Next != "" || !slices.Equal(append(first.Items, next.Items...), lib.Types) {
			t.Fatal(first, next)
		}
		if p == web {
			d.post(ai, "protobuf_types", q, 409, nil)
		}
	}
	before := d.e.snapshot(0)
	var stale protobufQuery
	for _, source := range []string{workingSet, closedHistory} {
		base := sampleRef(t, d, id, source, 0)
		q := protobufQuery{recordLookup: base, SchemaVersion: types.Version, Direction: "response"}
		for i, stock := range ex.Response {
			q.Frame = new(i)
			var local, auto, manual protobufResult
			d.localTool("records_protobuf", q, &local)
			raw := d.post(web, "records_protobuf", q, 200, &auto)
			if strings.Contains(raw, "permission denied") || strings.Contains(raw, "grpc-status") || !reflect.DeepEqual(local, auto) ||
				auto.View == nil || auto.View.Type != ex.Type || auto.View.Method != ex.Method || len(auto.Frames) != 3 ||
				auto.View.Fields[9].Value != stock || auto.View.Fields[3].Value != "72623859790382856" || auto.Message != "Response" {
				t.Fatal("unexpected decoded RPC result", raw)
			}
			var wire protobufResult
			raw = d.post(ai, "records_protobuf", q, 200, &wire)
			if wire.View == nil || wire.View.Method != "" || wire.View.Type != "" || strings.Contains(raw, ex.Method) ||
				len(wire.View.Fields) == 0 || wire.View.Fields[0].Number != 1 {
				t.Fatal("body-only grant inferred URL", raw)
			}
			pick := q
			pick.Type = ex.Type
			d.post(ai, "records_protobuf", pick, 200, &manual)
			if manual.View == nil || manual.View.Method != "" || !reflect.DeepEqual(manual.View.Fields, auto.View.Fields) {
				t.Fatal(manual)
			}
		}
		q.Frame = new(2)
		var end protobufResult
		d.post(web, "records_protobuf", q, 200, &end)
		if end.View != nil || end.Unavailable != "not_protobuf" {
			t.Fatal("trailer decoded")
		}
		q.Frame = new(3)
		d.post(web, "records_protobuf", q, 200, &end)
		if end.View != nil || end.Unavailable != "frame_missing" {
			t.Fatal(end)
		}
		q.Frame = new(32)
		d.post(web, "records_protobuf", q, 400, nil)
		q.Frame, q.Direction = nil, "request"
		var request protobufResult
		d.post(web, "records_protobuf", q, 200, &request)
		if request.View == nil || request.View.Fields[9].Value != ex.Request || request.Message != "Request" {
			t.Fatal(request)
		}
		stale = q
		q.Type = "netlab.v1.Absent"
		d.post(web, "records_protobuf", q, 400, nil)
		q.Type = ex.Type
		q.recordLookup = sampleRef(t, d, plain, source, 0)
		var single protobufResult
		d.post(web, "records_protobuf", q, 200, &single)
		if single.Frame != nil || len(single.Frames) != 0 || single.View.Type != ex.Type {
			t.Fatal(single)
		}
		q.Frame = new(0)
		d.post(web, "records_protobuf", q, 400, nil)
		q.Frame = nil
		q.Version = "obsolete"
		d.post(web, "records_protobuf", q, 409, nil)
	}
	if !reflect.DeepEqual(before, d.e.snapshot(0)) {
		t.Fatal("type override modified capture")
	}
	cmd.Action, cmd.Files = "select", nil
	disabled, err := d.e.schemas.command(cmd)
	if err != nil || disabled.Active != "" {
		t.Fatal(err)
	}
	d.post(web, "records_protobuf", stale, 409, nil)
	var empty toolPage[string]
	d.post(web, "protobuf_types", "{}", 200, &empty)
	if empty.Total != 0 || empty.Version == types.Version || empty.Items == nil {
		t.Fatal(empty)
	}
}

func TestAnalysisProtobufSelectionAndLimits(t *testing.T) {
	d := startRemoteTest(t)
	id := uid()
	request := &Message{URL: "https://example.test/test", Method: "POST"}
	makeBody := func(content string, b []byte, partial bool) *Message {
		return &Message{Headers: http.Header{"Content-Type": {content}}, Body: b, Partial: partial}
	}
	plain := []byte{8, 42}
	x := Exchange{Summary: Summary{Session: id, ID: uid()}, Request: request,
		Response:  makeBody("application/protobuf", plain, true),
		Delivered: makeBody("application/grpc", append(rpcPacket(0, plain), 0), true)}
	d.e.put(x)
	c := d.e.localReader(d.root)
	q := protobufQuery{recordLookup: sampleRef(t, d, id, workingSet, 0), Direction: "response", SchemaVersion: d.e.schemas.active.Load().typeVersion()}
	out, err := c.recordProtobuf(t.Context(), q)
	if err != nil || out.View != nil || !out.Incomplete || out.Unavailable != "incomplete_message" {
		t.Fatal(out, err)
	}
	q.Actual = true
	out, err = c.recordProtobuf(t.Context(), q)
	if err != nil || !out.Incomplete || out.Message != "Delivered" || out.View == nil || out.View.Fields[0].Value != "42" {
		t.Fatal(out, err)
	}
	x.Delivered = makeBody("application/grpc", rpcPacket(0, plain)[:6], true)
	d.e.put(x)
	q.recordLookup = sampleRef(t, d, id, workingSet, 0)
	out, err = c.recordProtobuf(t.Context(), q)
	if err != nil || out.View != nil || out.Unavailable != "incomplete_frame" {
		t.Fatal(out, err)
	}
	x.Delivered = makeBody("application/grpc+json", rpcPacket(0, plain), false)
	d.e.put(x)
	q.recordLookup = sampleRef(t, d, id, workingSet, 0)
	out, err = c.recordProtobuf(t.Context(), q)
	if err != nil || out.View != nil || out.Unavailable != "not_protobuf" {
		t.Fatal(out, err)
	}
	raw, _ := json.Marshal(q)
	for _, field := range []string{`,"body":"CAQ="`, `,"path":"/foo"`, `,"frame":null`} {
		if _, err := c.analysisTool(t.Context(), "records_protobuf", append(raw[:len(raw)-1], field+"}"...)); err != errReadInvalid {
			t.Fatal(field, err)
		}
	}
}

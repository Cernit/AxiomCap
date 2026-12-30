package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"os"
	"slices"
	"strings"
	"testing"

	"google.golang.org/protobuf/encoding/protowire"
)

func netlabSchema(t *testing.T) schemaFile {
	t.Helper()
	data, err := os.ReadFile("../netlab/inventory.proto")
	if err != nil {
		t.Fatal(err)
	}
	return schemaFile{"inventory.proto", data}
}

func TestProtoInventoryPreview(t *testing.T) {
	sample, err := os.ReadFile("../tools/fixtures/http/netlab-protobuf.http")
	if err != nil {
		t.Fatal(err)
	}
	e := newEngine()
	row, err := e.parseHTTP(sample, "https")
	if err != nil {
		t.Fatal(err)
	}
	data := row.Request.Body
	original := bytes.Clone(data)
	raw := e.schemas.active.Load().decode(data, "", false, "")
	if len(raw.Fields) != 11 || raw.Fields[0].Value != "150" || raw.Fields[1].Value != `"青柠"` ||
		!raw.Fields[6].Guess || len(raw.Fields[6].Children) != 2 || raw.Fields[6].Children[0].Value != `"杭州"` ||
		raw.Fields[6].Value == "" || raw.Fields[5].Guess || raw.Truncated {
		t.Fatalf("wire %+v", raw)
	}

	set, schema, err := importSchema([]schemaFile{netlabSchema(t)})
	if err != nil {
		t.Fatal(err)
	}
	_, restored, err := importSchema([]schemaFile{{"inventory.protoset", set}})
	if err != nil {
		t.Fatal(err)
	}
	for _, s := range []*protoSchema{schema, restored} {
		v := s.decode(data, "https://test/netlab.v1.Inventory/Watch?q=1", false, "")
		if v.Type != "netlab.v1.Item" || v.Stream != "服务端流" || v.Method != "netlab.v1.Inventory.Watch" ||
			len(v.Fields) != 10 || v.Truncated || v.Unknown {
			t.Fatal(v)
		}
		if f := v.Fields; f[0].Name != "id" || f[1].Value != `"青柠"` || f[3].Value != "72623859790382856" ||
			f[5].Type != "repeated uint32" || len(f[5].Children) != 3 || f[5].Children[1].Value != "150" ||
			f[6].Children[0].Name != "city" || f[6].Children[0].Value != `"杭州"` || f[6].Guess ||
			f[7].Value != "-3" || f[8].Children[1].Value != `"local"` || f[9].Value != "12" {
			t.Fatal(f)
		}
		var obj map[string]any
		if json.Unmarshal([]byte(v.JSON), &obj) != nil || obj["serial"] != "72623859790382856" || obj["name"] != "青柠" {
			t.Fatal(v.JSON)
		}
		if manual := s.decode(row.Response.Body, row.Path, true, "netlab.v1.Item"); manual.Fields[9].Value != "9" || manual.Method != "" {
			t.Fatal(manual)
		}
	}
	if !bytes.Equal(data, original) {
		t.Fatal("preview mutated record")
	}
}

func TestProtoTypesAndImports(t *testing.T) {
	files := []schemaFile{
		{"rpc.proto", []byte(`syntax = "proto3"; package test;
			import "types/in.proto";
			import "google/protobuf/timestamp.proto";
			message Reply {
				enum Code { UNKNOWN = 0; OK = 1; }
				Code result = 1;
				map<string, int32> totals = 2;
				google.protobuf.Timestamp at = 3;
			}
			service Test { rpc Call(stream Query) returns (stream Reply); }`)},
		{"in.proto", []byte(`syntax = "proto3"; package test; message Query { bool enabled = 1; }`)},
	}
	_, s, err := importSchema(files)
	if err != nil {
		t.Fatal(err)
	}
	const path = "/test.Test/Call"
	req := s.decode([]byte{8, 1}, path, false, "")
	if req.Type != "test.Query" || req.Stream != "双向流" || req.Fields[0].Value != "true" {
		t.Fatal(req)
	}
	resp := s.decode([]byte{8, 1, 18, 5, 10, 1, 'x', 16, 3, 26, 2, 8, 1, 40, 7}, path, true, "")
	if resp.Type != "test.Reply" || resp.Fields[0].Value != "OK (1)" || !resp.Unknown ||
		resp.Fields[1].Children[0].Name != `"x"` || resp.Fields[1].Children[0].Value != "3" ||
		resp.Fields[3].Number != 5 || !strings.Contains(resp.JSON, "1970-01-01T00:00:01Z") {
		t.Fatal(resp)
	}
	if fallback := s.decode([]byte{8, 1}, "/test.Test/call", true, ""); fallback.Type != "" || fallback.Notice == "" {
		t.Fatal("wrong path", fallback)
	}
	if wrong := s.decode([]byte{26, 1, 0xff}, path, true, ""); wrong.Type != "" || wrong.Notice == "" || wrong.Fields[0].Number != 3 {
		t.Fatal("no wire fallback", wrong)
	}
	if empty := s.decode(nil, path, true, ""); empty.JSON != "{}" || empty.Type != "test.Reply" {
		t.Fatal(empty)
	}
}

func (l *protoLibrary) applyFixture(cmd command) (schemaList, error) {
	if cmd.Action != "list" {
		review, err := l.change(cmd, true, nil)
		if err != nil {
			return schemaList{}, err
		}
		cmd.ExpectedRevision, cmd.Token = review.BaseRevision, review.FileDigest
	}
	return l.change(cmd, false, nil)
}

func TestProtoSchemaLifecycle(t *testing.T) {
	dir := t.TempDir()
	e := newEngine()
	cmd := command{Op: "protoSchema", Action: "import", Path: dir, Files: []schemaFile{netlabSchema(t)}}
	if _, err := e.execute(cmd, nil); err != errReadInvalid || e.schemas.active.Load() != nil {
		t.Fatal("catalog listing accepted a direct write", err)
	}
	info, err := e.schemas.applyFixture(cmd)
	if err != nil {
		t.Fatal(err)
	}
	if len(info.Groups) != 1 || info.Groups[0].ID != info.Active || !slices.Contains(info.Types, "netlab.v1.Item.Store") {
		t.Fatal(info)
	}
	if again, err := e.schemas.applyFixture(cmd); err != nil || len(again.Groups) != 1 || info.Active != again.Active {
		t.Fatal(again, err)
	}
	for _, invalid := range [][]schemaFile{
		{{"broken.proto", []byte("syntax")}}, {{"a.protoset", []byte{1, 2}}},
		{{"bad.proto", []byte(`syntax="proto3"; import "/etc/passwd";`)}},
		{{"missing.proto", []byte(`syntax="proto3"; import "no_file.proto";`)}},
		{{"../inventory.proto", []byte("message X {}")}},
		{{"big.proto", make([]byte, protoSourceLimit+1)}},
		{{"big.protoset", make([]byte, protoSetLimit+1)}},
		{{"many.protoset", bytes.Repeat([]byte{10, 0}, 65537)}},
		{{"reserved.proto", []byte(`syntax="proto3"; package google.protobuf; message Timestamp { bool seconds=1; }`)}},
		{netlabSchema(t), netlabSchema(t)},
	} {
		cmd.Files = invalid
		if _, err := e.schemas.applyFixture(cmd); err == nil {
			t.Fatal("accepted invalid schema", invalid[0].Name)
		}
	}
	if loaded := e.schemas.active.Load(); loaded == nil || loaded.messages["netlab.v1.Item"] == nil {
		t.Fatal("failed import displaced the active schema")
	}
	other := newEngine()
	cmd.Action, cmd.Files = "list", nil
	if loaded, err := other.schemas.applyFixture(cmd); err != nil || loaded.Active != info.Active {
		t.Fatal(loaded, err)
	}
	decoded, err := other.execute(command{Op: "protoDecode", Path: "/netlab.v1.Inventory/Watch", Action: "response", Data: []byte{8, 42}}, nil)
	if err != nil || decoded.(protoView).Type != "netlab.v1.Item" {
		t.Fatal(decoded, err)
	}
	cmd.Action, cmd.Files = "import", []schemaFile{{"v2.proto", []byte(`syntax="proto3"; message V2 { int64 number=1; }`)}}
	second, err := other.schemas.applyFixture(cmd)
	if err != nil || len(second.Groups) != 2 || second.Active == info.Active {
		t.Fatal(second, err)
	}
	cmd.Action, cmd.ID = "select", info.Active
	if selection, err := other.schemas.applyFixture(cmd); err != nil || selection.Active != info.Active {
		t.Fatal(selection, err)
	}
	cmd.Action = "remove"
	if removed, err := other.schemas.applyFixture(cmd); err != nil || len(removed.Groups) != 1 || removed.Active != "" || other.schemas.active.Load() != nil {
		t.Fatal(removed, err)
	}
}

func TestProtoTreeLimits(t *testing.T) {
	for _, data := range [][]byte{{10, 2, 8, 0x80}, {10, 2, 80, 65}, {10, 3, 8, 1, 0}} {
		v := wireView(data, "")
		if len(v.Fields) != 1 || v.Fields[0].Guess {
			t.Fatal(v)
		}
	}
	deep := []byte{8, 1}
	for range 50 {
		deep = protowire.AppendBytes([]byte{10}, deep)
	}
	for _, data := range [][]byte{deep, bytes.Repeat([]byte{8, 1}, 10000)} {
		if v := wireView(data, ""); !v.Truncated || len(v.Fields) > protoNodes {
			t.Fatal("unbounded wire tree")
		}
	}
	_, s, err := importSchema([]schemaFile{{"array.proto", []byte(`syntax="proto3"; message X { repeated uint32 n=1; X child=2; }`)}})
	if err != nil {
		t.Fatal(err)
	}
	v := s.decode(protowire.AppendBytes([]byte{10}, bytes.Repeat([]byte{1}, 10000)), "", true, "X")
	if !v.Truncated || len(v.Fields[0].Children) > protoNodes || v.JSON != "" {
		t.Fatal("unbounded typed tree")
	}
	if bad := wireView([]byte{0}, ""); bad.Notice == "" || len(bad.Fields) != 0 {
		t.Fatal(bad)
	}
}

func TestGRPCMetadataPreview(t *testing.T) {
	native := &Message{Headers: http.Header{"content-type": {"application/grpc"}, "grpc-status": {"0"}},
		Trailers: http.Header{"grpc-status": {"7"}, "grpc-message": {"A+B%20%E6%8B%92%E7%BB%9D"}}}
	if v := bodyPreview(native); v.GRPCStatus != "7" || v.GRPCMessage != "A+B 拒绝" {
		t.Fatal(v)
	}
	native.Headers = http.Header{"Content-Encoding": {"gzip"}}
	if v := bodyPreview(native); v.GRPCStatus != "7" || v.GRPCMessage != "A+B 拒绝" {
		t.Fatal("metadata lost on a body decode error", v)
	}
	only := &Message{Headers: http.Header{"Grpc-Status": {"13"}, "Grpc-Message": {"oops%xx"}}}
	if v := bodyPreview(only); v.GRPCStatus != "13" || v.GRPCMessage != "oops%xx" {
		t.Fatal("trailers-only response", v)
	}
	gz := &Message{Headers: http.Header{"Content-Type": {"application/grpc-web+proto"}, "Grpc-Encoding": {"gzip"}},
		Body: rpcPacket(0x81, compressed(t, "gzip", []byte("grpc-status: 3\r\ngrpc-message: bad%20input\r\n")))}
	if v := bodyPreview(gz); v.GRPCStatus != "3" || v.GRPCMessage != "bad input" {
		t.Fatal("compressed trailers", v)
	}
	raw := rpcPacket(0x80, []byte("grpc-status: 7\r\ngrpc-message: denied%20here\r\nX-Trace: 42\r\n"))
	for _, n := range []int{1, 40} {
		data := append(bytes.Repeat(rpcPacket(0, []byte{8, 1}), n), raw...)
		web := &Message{Headers: http.Header{"Content-Type": {"application/grpc-web-text+proto"}},
			Body: []byte(base64.StdEncoding.EncodeToString(data))}
		v := bodyPreview(web)
		if v.GRPCStatus != "7" || v.GRPCMessage != "denied here" || !v.Frames[0].Protobuf ||
			n == 1 && v.Frames[1].Trailers.Get("X-Trace") != "42" {
			t.Fatal(v)
		}
		web.Partial = true
		if partial := bodyPreview(web); partial.GRPCStatus != "" || partial.GRPCMessage != "" {
			t.Fatal(partial)
		}
	}
}

func TestProtoFrameBoundaries(t *testing.T) {
	first := rpcPacket(0, []byte{8, 42})
	h := http.Header{"Content-Type": {"application/grpc-web-text+proto"}}
	prefix := base64.StdEncoding.EncodeToString(first)
	view := bodyPreview(&Message{Headers: h, Body: []byte(prefix + "A"), Partial: true})
	if len(view.Frames) != 1 || !view.Frames[0].Protobuf || view.Notice == "" || view.GRPCStatus != "" {
		t.Fatal("lost complete message or trusted partial data", view)
	}
	h.Set("Content-Type", "application/grpc+json")
	view = bodyPreview(&Message{Headers: h, Body: rpcPacket(0, []byte(`{"id":42}`))})
	if len(view.Frames) != 1 || view.Frames[0].Protobuf {
		t.Fatal("treated JSON as protobuf", view)
	}
	h.Set("Content-Type", "application/connect+proto")
	view = bodyPreview(&Message{Headers: h, Body: append(first, rpcPacket(2, []byte("{}"))...)})
	if len(view.Frames) != 2 || !view.Frames[0].Protobuf || view.Frames[1].Protobuf {
		t.Fatal("Connect end frame decoded as protobuf", view)
	}
	h.Set("Content-Type", "application/grpc")
	h.Set("Grpc-Encoding", "gzip")
	view = bodyPreview(&Message{Headers: h, Body: rpcPacket(1, compressed(t, "gzip", make([]byte, bodyLimit+1)))})
	if len(view.Frames) != 1 || !view.Frames[0].Partial || view.Frames[0].Protobuf {
		t.Fatal("oversize frame decoded", view)
	}
}

func TestNetLabGRPCWebSample(t *testing.T) {
	sample, err := os.ReadFile("../tools/fixtures/http/netlab-grpc-web.http")
	if err != nil {
		t.Fatal(err)
	}
	e := newEngine()
	x, err := e.parseHTTP(sample, "https")
	if err != nil {
		t.Fatal(err)
	}
	request, response := bodyPreview(x.Request), bodyPreview(x.Response)
	if len(request.Frames) != 1 || len(response.Frames) != 3 || x.GRPCStatus != "7" ||
		response.GRPCMessage != "permission denied" || response.Frames[1].Encoding != "gzip" ||
		response.Frames[2].Trailers.Get("Grpc-Status") != "7" || response.Frames[2].Protobuf {
		t.Fatal(request, response)
	}
	_, s, err := importSchema([]schemaFile{netlabSchema(t)})
	if err != nil {
		t.Fatal(err)
	}
	for i, want := range []string{"12", "9"} {
		view := s.decode(response.Frames[i].Body, x.Path, true, "")
		if view.Type != "netlab.v1.Item" || len(view.Fields) != 10 || view.Fields[9].Value != want {
			t.Fatal(view)
		}
	}
}

func FuzzProtoMessages(f *testing.F) {
	src, err := os.ReadFile("../netlab/inventory.proto")
	if err != nil {
		f.Fatal(err)
	}
	_, s, err := importSchema([]schemaFile{{"inventory.proto", src}})
	if err != nil {
		f.Fatal(err)
	}
	f.Add([]byte{8, 1, 18, 1, 97, 0x32, 2, 1, 2, 0x3a, 2, 16, 1})
	f.Add([]byte{8, 0, 10, 2, 8, 0, 40, 0xff})
	f.Fuzz(func(t *testing.T, data []byte) {
		if len(data) > bodyLimit {
			return
		}
		for _, v := range []protoView{wireView(data, ""), s.decode(data, "/netlab.v1.Inventory/Watch", true, "")} {
			if len(v.Fields) > protoNodes || len(v.JSON) > decodedLimit || v.JSON != "" && !json.Valid([]byte(v.JSON)) {
				t.Fatal("invalid preview")
			}
		}
	})
}

package main

import (
	"bytes"
	"compress/flate"
	"compress/gzip"
	"compress/zlib"
	"encoding/base64"
	"encoding/binary"
	"io"
	"net/http"
	"os"
	"strings"
	"testing"

	"github.com/andybalholm/brotli"
	"github.com/klauspost/compress/zstd"
)

func compressed(t *testing.T, algorithm string, data []byte) []byte {
	t.Helper()
	buf := new(bytes.Buffer)
	var w io.WriteCloser
	var err error
	switch algorithm {
	case "gzip":
		w = gzip.NewWriter(buf)
	case "deflate":
		w = zlib.NewWriter(buf)
	case "raw":
		w, err = flate.NewWriter(buf, flate.DefaultCompression)
	case "br":
		w = brotli.NewWriter(buf)
	case "zstd":
		w, err = zstd.NewWriter(buf, zstd.WithEncoderConcurrency(1))
	default:
		t.Fatal(algorithm)
	}
	if err != nil {
		t.Fatal(err)
	}
	if _, err := w.Write(data); err != nil {
		t.Fatal(err)
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestCompressedPreview(t *testing.T) {
	plain := bytes.Repeat([]byte("AxiomCap 压缩内容"), 500)
	for _, enc := range []string{"gzip", "br", "zstd", "deflate", "raw", "gzip, br"} {
		t.Run(enc, func(t *testing.T) {
			data := plain
			for _, layer := range strings.Split(enc, ", ") {
				data = compressed(t, layer, data)
			}
			encoding := enc
			if enc == "raw" {
				encoding = "deflate"
			}
			m := &Message{Headers: http.Header{"Content-Encoding": {encoding}}, Body: bytes.Clone(data)}
			res := bodyPreview(m)
			if !bytes.Equal(res.Body, plain) || !bytes.Equal(m.Body, data) || res.Notice != "" {
				t.Fatal(res.Notice, len(res.Body))
			}
		})
	}
	for _, enc := range []string{"br", "zstd", "gzip", "unknown", "gzip, br, br, br"} {
		m := &Message{Headers: http.Header{"Content-Encoding": {enc}}, Body: []byte{0xff, 0xff, 0}}
		if res := bodyPreview(m); res.Body != nil || res.Notice == "" {
			t.Fatal(enc, res.Notice)
		}
	}
	large := compressed(t, "gzip", make([]byte, decodedLimit+1))
	if view := bodyPreview(&Message{Headers: http.Header{"Content-Encoding": {"gzip"}}, Body: large}); !strings.Contains(view.Notice, "256 KiB") || view.Body != nil {
		t.Fatal(view.Notice, len(view.Body))
	}
}

func TestPreviewKeepsImportedHeaderNames(t *testing.T) {
	data := []byte{8, 42}
	m := &Message{
		Headers: http.Header{"content-encoding": {"gzip"}, "content-type": {"application/protobuf"}},
		Body:    compressed(t, "gzip", data),
	}
	view := bodyPreview(m)
	if !bytes.Equal(view.Body, data) || view.Fields != "#1  varint  42" || m.Headers["content-encoding"] == nil || m.Headers["Content-Encoding"] != nil {
		t.Fatal(view, m.Headers)
	}
}

func rpcPacket(flags byte, body []byte) []byte {
	return append(binary.BigEndian.AppendUint32([]byte{flags}, uint32(len(body))), body...)
}

func TestRPCMessagePreview(t *testing.T) {
	msg := []byte{0x0a, 1, 'x'}
	regular := rpcPacket(0, msg)
	compressedMessage := rpcPacket(1, compressed(t, "gzip", msg))
	web := append(bytes.Clone(regular), rpcPacket(0x80, []byte("grpc-status: 7\r\ngrpc-message: denied\r\n"))...)
	encoded := base64.StdEncoding.EncodeToString(web[:2]) + base64.StdEncoding.EncodeToString(web[2:10]) + base64.StdEncoding.EncodeToString(web[10:])
	for _, tc := range []struct {
		media        string
		data         []byte
		kind, status string
	}{
		{"application/grpc+proto", append(bytes.Clone(regular), compressedMessage...), "消息", ""},
		{"application/grpc-web", web, "尾部字段", "7"},
		{"application/grpc-web-text+proto; charset=utf-8", []byte(encoded), "尾部字段", "7"},
		{"application/connect+proto", append(bytes.Clone(regular), rpcPacket(2, []byte("{}"))...), "流结束", ""},
	} {
		x := Exchange{Response: &Message{Headers: http.Header{"Content-Type": {tc.media}, "Grpc-Encoding": {"gzip"}}, Body: tc.data}}
		x.describeResponse()
		view := bodyPreview(x.Response)
		if x.GRPCStatus != tc.status || view.Notice != "" || len(view.Frames) != 2 || !bytes.Equal(view.Frames[0].Body, msg) || view.Frames[1].Kind != tc.kind {
			t.Fatal(tc.media, x.GRPCStatus, view)
		}
		if view.Frames[0].Fields != "#1  bytes[1]  \"x\"" {
			t.Fatal("missing wire preview", view.Frames[0].Fields)
		}
		switch tc.kind {
		case "消息":
			if !bytes.Equal(view.Frames[1].Body, msg) || view.Frames[1].Partial {
				t.Fatal(view)
			}
		case "尾部字段":
			if view.Frames[1].Body != nil {
				t.Fatal("trailer content duplicated into preview")
			}
		}
	}
	h := http.Header{"Content-Type": {"application/grpc"}}
	for _, data := range [][]byte{{0}, {0, 255, 255, 255, 255}, {2, 0, 0, 0, 0}, bytes.Repeat(regular, 33)} {
		view := bodyPreview(&Message{Headers: h, Body: data})
		if len(view.Frames) > 32 || view.Notice == "" {
			t.Fatal(view)
		}
	}
}

func TestProtobufWireValues(t *testing.T) {
	raw := []byte{8, 150, 1, 0x15, 1, 0, 0, 0, 0x19, 2, 0, 0, 0, 0, 0, 0, 0, 0x22, 2, 0xff, 0xfe}
	m := &Message{Headers: http.Header{"Content-Type": {"application/x-protobuf; proto=demo"}}, Body: raw}
	view := bodyPreview(m)
	if httpApplication(m.Headers) != "Protobuf" || view.Fields != "#1  varint  150\n#2  fixed32  0x00000001\n#3  fixed64  0x0000000000000002\n#4  bytes[2]  0xfffe" {
		t.Fatal(view.Fields)
	}
	if protobufFields(raw[:len(raw)-1]) != "" || protobufFields([]byte{0, 1}) != "" ||
		!strings.Contains(protobufFields(bytes.Repeat([]byte{8, 0}, 10000)), "…") {
		t.Fatal("invalid or unbounded field preview")
	}
}

func TestDecodedHTTPImport(t *testing.T) {
	e := newEngine()
	for _, tc := range []struct {
		version, scheme, reply, want string
		replay                       bool
	}{
		{"2", "http", "2.0", "HTTP/2", true},
		{"2.0", "https", "2", "HTTPS/2", true},
		{"3", "https", "3.0", "HTTPS/3", true},
		{"3", "http", "3", "HTTP 片段", false},
		{"3.0", "https", "2", "HTTPS/3", false},
		{"2.5", "https", "2", "HTTP 片段", false},
	} {
		data := "POST /chat HTTP/" + tc.version + "\r\nHost: api.test\r\nContent-Length: 8\r\nContent-Type: application/grpc\r\n\r\n" +
			"\x00\x00\x00\x00\x03\x0a\x01xHTTP/" + tc.reply + " 200 OK\r\nGrpc-Status: 0\r\nContent-Length: 0\r\n\r\n"
		out, err := e.importHTTP([]byte(data), tc.scheme)
		if err != nil {
			t.Fatal(err)
		}
		x, ok := e.lookup(out.(map[string]string)["ID"])
		if !ok || x.Protocol != tc.want || x.CanReplay != tc.replay {
			t.Fatal(tc, x)
		}
		if tc.replay && (x.Code != 200 || x.Application != "gRPC" || x.GRPCStatus != "0" || len(x.Request.Body) != 8 || x.Request.Body[5] != '\n') {
			t.Fatal(tc, x)
		}
	}
}

func TestProtocolSamples(t *testing.T) {
	e := newEngine()
	for _, sample := range []struct {
		name, protocol, app, grpc string
	}{
		{"grpc-web-h2.http", "HTTPS/2", "gRPC-Web", "7"},
		{"events-h3.http", "HTTPS/3", "SSE", ""},
		{"items-before.http", "HTTPS/1.1", "", ""},
		{"items-after.http", "HTTPS/1.1", "", ""},
	} {
		data, err := os.ReadFile("../tools/" + sample.name)
		if err != nil {
			t.Fatal(err)
		}
		out, err := e.importHTTP(data, "https")
		if err != nil {
			t.Fatal(err)
		}
		x, _ := e.lookup(out.(map[string]string)["ID"])
		if !x.CanReplay || x.Protocol != sample.protocol || x.Application != sample.app ||
			x.Code != 200 || x.GRPCStatus != sample.grpc || x.Partial {
			t.Fatal(sample.name, x)
		}
		if sample.grpc != "" && len(bodyPreview(x.Response).Frames) != 2 {
			t.Fatal("missing gRPC-Web trailer")
		}
	}
}

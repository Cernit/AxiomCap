package main

import (
	"bytes"
	"compress/flate"
	"compress/gzip"
	"compress/zlib"
	"errors"
	"io"
	"net/http"
	"strings"
	"sync"

	"github.com/andybalholm/brotli"
	"github.com/klauspost/compress/zstd"
)

// Decoding is an explicit, local UI operation. No uncompressed copy is
// attached to a capture or used by the proxy, archive, editor or replay.
type bodyView struct {
	Body        []byte
	Encoding    string
	Fields      string
	Frames      []rpcFrame
	Notice      string
	GRPCStatus  string `json:",omitempty"`
	GRPCMessage string `json:",omitempty"`
}

const decodedLimit = 256 << 10

var decodeMu sync.Mutex // bound simultaneous decoder windows on mobile

func bodyPreview(m *Message) (view bodyView) {
	if m == nil || len(m.Body) > bodyLimit {
		view.Notice = "正文超过预览上限"
		return
	}
	decodeMu.Lock()
	defer decodeMu.Unlock()
	// Imported messages may retain non-canonical HTTP field names.
	headers := m.Headers
	for k := range headers {
		if http.CanonicalHeaderKey(k) != k {
			headers = canonicalHeaders(headers)
			break
		}
	}
	data := m.Body
	// A trailers-only error need not have a body to decode. Show transport
	// metadata even if an independent Content-Encoding is malformed.
	if len(m.Trailers) != 0 || headers.Get("Grpc-Status") != "" ||
		headers.Get("Grpc-Message") != "" || httpApplication(headers) == "gRPC-Web" {
		defer func() { view.describeGRPC(headers, m, data) }()
	}
	if !m.Decoded {
		view.Encoding = strings.ToLower(strings.Join(headers.Values("Content-Encoding"), ","))
	}
	if view.Encoding != "" && view.Encoding != "identity" {
		chain := strings.Split(view.Encoding, ",")
		if len(chain) > 3 {
			view.Notice = "压缩层数超过预览上限"
			return
		}
		for i := len(chain) - 1; i >= 0; i-- {
			b, err := decompress(data, strings.TrimSpace(chain[i]), decodedLimit)
			if err != nil {
				view.Notice = "压缩数据不完整或编码暂不支持，可查看原始字节"
				return
			}
			if len(b) > decodedLimit {
				view.Notice = "解压后超过 256 KiB，已停止预览"
				return
			}
			data = b
		}
		view.Body = data
	}
	switch mediaTypeOf(headers) {
	case "application/protobuf", "application/x-protobuf", "application/proto":
		view.Fields = protobufFields(data)
	default:
		view.Frames, view.Notice = framePreview(headers, data)
	}
	return
}

func decompress(data []byte, encoding string, limit int64) ([]byte, error) {
	src := bytes.NewReader(data)
	var decoder io.Reader
	switch encoding {
	case "identity":
		return data, nil
	case "gzip", "x-gzip":
		r, err := gzip.NewReader(src)
		if err != nil {
			return nil, err
		}
		defer r.Close()
		decoder = r
	case "deflate":
		r, err := zlib.NewReader(src)
		if err != nil {
			// Some HTTP servers emit raw DEFLATE without the zlib wrapper.
			r = flate.NewReader(bytes.NewReader(data))
		}
		defer r.Close()
		decoder = r
	case "br":
		decoder = brotli.NewReader(src)
	case "zstd":
		r, err := zstd.NewReader(src, zstd.WithDecoderConcurrency(1), zstd.WithDecoderLowmem(true),
			zstd.WithDecoderMaxWindow(8<<20), zstd.WithDecoderMaxMemory(8<<20))
		if err != nil {
			return nil, err
		}
		defer r.Close()
		decoder = r
	default:
		return nil, errors.New("unsupported content encoding")
	}
	return io.ReadAll(io.LimitReader(decoder, limit+1))
}

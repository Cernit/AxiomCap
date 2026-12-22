package main

import (
	"bytes"
	"compress/gzip"
	"compress/zlib"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"html"
	"io"
	"net/url"
	"strings"
	"unicode/utf8"
)

// A transform is one offline, byte-preserving step. Never round-trip binary
// data through a display string or attach it to a captured exchange.
func transform(action string, input []byte) ([]byte, error) {
	limit := errors.New("每一步的输入和结果不能超过 256 KiB")
	if len(input) > decodedLimit {
		return nil, limit
	}
	var out []byte
	switch action {
	case "url.encode", "form.encode":
		s := url.QueryEscape(string(input))
		if action == "url.encode" {
			s = strings.ReplaceAll(s, "+", "%20")
		}
		out = []byte(s)
	case "url.decode", "form.decode":
		decode := url.PathUnescape
		if action == "form.decode" {
			decode = url.QueryUnescape
		}
		s, err := decode(string(input))
		if err != nil {
			return nil, errors.New("百分号后应有两位十六进制数字")
		}
		out = []byte(s)
	case "base64.encode", "base64url.encode":
		encoding := base64.StdEncoding
		if action == "base64url.encode" {
			encoding = base64.RawURLEncoding
		}
		out = encoding.AppendEncode(nil, input)
	case "base64.decode", "base64url.decode":
		encoding := base64.StdEncoding
		if action == "base64url.decode" {
			encoding = base64.URLEncoding
		}
		data := compactDigits(input)
		if !bytes.ContainsRune(data, '=') {
			encoding = encoding.WithPadding(base64.NoPadding)
		}
		var err error
		out, err = encoding.Strict().AppendDecode(nil, data)
		if err != nil {
			return nil, errors.New("编码、长度或填充无效，请核对 Base64 变体")
		}
	case "hex.encode":
		out = hex.AppendEncode(nil, input)
	case "hex.decode":
		var err error
		out, err = hex.AppendDecode(nil, compactDigits(input))
		if err != nil {
			return nil, errors.New("每个字节应为两位十六进制数字")
		}
	case "html.encode", "html.decode":
		if !utf8.Valid(input) {
			return nil, errors.New("HTML 实体转换需要 UTF-8 文本")
		}
		if action == "html.encode" {
			out = []byte(html.EscapeString(string(input)))
		} else {
			out = []byte(html.UnescapeString(string(input)))
		}
	case "gzip.encode", "zlib.encode":
		var b bytes.Buffer
		var w io.WriteCloser
		if action == "gzip.encode" {
			w = gzip.NewWriter(&b)
		} else {
			w = zlib.NewWriter(&b)
		}
		if _, err := w.Write(input); err != nil {
			return nil, err
		}
		if err := w.Close(); err != nil {
			return nil, err
		}
		out = b.Bytes()
	case "zlib.decode":
		src := bytes.NewReader(input)
		reader, err := zlib.NewReader(src)
		if err != nil {
			return nil, errors.New("需要带 Zlib 头的压缩数据")
		}
		defer reader.Close()
		out, err = io.ReadAll(io.LimitReader(reader, decodedLimit+1))
		if err != nil || (len(out) <= decodedLimit && src.Len() != 0) {
			return nil, errors.New("Zlib 数据不完整或含有额外内容")
		}
	case "gzip.decode":
		var err error
		out, err = decompress(input, "gzip", decodedLimit)
		if err != nil {
			return nil, errors.New("Gzip 数据不完整或格式无效")
		}
	case "html.text", "xml.pretty", "ndjson.pretty", "form.pretty", "zip.list":
		out = previewText(action, input)
		if len(out) == 0 {
			return nil, errors.New("无法生成可读预览")
		}
	case "json.encode", "json.decode", "json.pretty", "json.compact":
		if !utf8.Valid(input) {
			return nil, errors.New("JSON 转换需要 UTF-8 文本")
		}
		switch action {
		case "json.encode":
			out, _ = json.Marshal(string(input))
		case "json.decode":
			var s string
			if !bytes.HasPrefix(bytes.TrimSpace(input), []byte{'"'}) || json.Unmarshal(input, &s) != nil {
				return nil, errors.New("需要带双引号的 JSON 字符串")
			}
			out = []byte(s)
		default:
			out = formatJSON(input, action == "json.pretty")
			if out == nil {
				return nil, errors.New("JSON 无效、嵌套过深或格式化结果超过 256 KiB")
			}
		}
	case "sha256":
		sum := sha256.Sum256(input)
		out = hex.AppendEncode(nil, sum[:])
	default:
		return nil, errors.New("不支持的转换")
	}
	if len(out) > decodedLimit {
		return nil, limit
	}
	return out, nil
}

func compactDigits(input []byte) []byte {
	return bytes.Join(bytes.Fields(input), nil)
}

// Keep original numeric tokens, key order and duplicate keys. Bound the
// indentation work before allocating an output buffer for deeply nested data.
func formatJSON(input []byte, pretty bool) []byte {
	var out bytes.Buffer
	if !pretty {
		if json.Compact(&out, input) != nil {
			return nil
		}
		return out.Bytes()
	}
	dec := json.NewDecoder(bytes.NewReader(input))
	dec.UseNumber()
	depth, indent := 0, 0
	for {
		token, err := dec.Token()
		if err == io.EOF {
			break
		}
		if err != nil {
			return nil
		}
		switch token {
		case json.Delim('['), json.Delim('{'):
			depth++
		case json.Delim(']'), json.Delim('}'):
			depth--
		}
		indent += depth
		if depth > 128 || indent > decodedLimit {
			return nil
		}
	}
	if json.Indent(&out, bytes.TrimSpace(input), "", "  ") != nil || out.Len() > decodedLimit {
		return nil
	}
	return out.Bytes()
}

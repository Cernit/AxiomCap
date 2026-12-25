package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"regexp"
	"unicode"
	"unicode/utf8"
)

type decodingStep struct {
	Codec string
	Data  []byte
}

const smartStepLimit = 6

// Detection is only used when explicitly requested in the decoder.
// Never run a plugin, touch a record or change the input in place.
func smartDecode(input []byte, maxSteps int) ([]decodingStep, error) {
	return smartDecodeContext(context.Background(), input, maxSteps)
}

func smartDecodeContext(ctx context.Context, input []byte, maxSteps int) ([]decodingStep, error) {
	if len(input) > decodedLimit {
		return nil, errors.New("输入超过 256 KiB")
	}
	var steps []decodingStep
	for len(steps) < min(maxSteps, smartStepLimit) && len(input) > 0 {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		codec, next := guessDecode(input)
		if codec == "" || bytes.Equal(input, next) {
			break
		}
		steps = append(steps, decodingStep{codec, next})
		input = next
	}
	if len(steps) == 0 {
		return nil, errors.New("没有识别到可解码的完整内容，可手动选择格式")
	}
	return steps, nil
}

var (
	entityPattern = regexp.MustCompile(`&(?:[A-Za-z][A-Za-z0-9]{1,31}|#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6});`)
	hexPattern    = regexp.MustCompile(`^(?:[0-9a-fA-F]{2}[ \t\r\n]*){3,}$`)
	base64Pattern = regexp.MustCompile(`^[a-zA-Z0-9+/_-]{6,}={0,2}$`)
)

func compressedCodec(data []byte) string {
	if len(data) > 2 && data[0] == 0x1f && data[1] == 0x8b && data[2] == 8 {
		return "gzip"
	}
	if len(data) >= 8 && data[0]&15 == 8 && data[0]>>4 <= 7 && (int(data[0])*256+int(data[1]))%31 == 0 {
		return "zlib"
	}
	return ""
}

// Base64 and hex alphabets overlap ordinary words and identifiers. Accept
// guesses only when they lead to readable text or a known compressed format.
func plausibleOutput(data []byte) bool {
	if compressedCodec(data) != "" {
		return true
	}
	if !utf8.Valid(data) || len(data) == 0 {
		return false
	}
	for _, r := range string(data) {
		if !unicode.IsPrint(r) && !unicode.IsSpace(r) {
			return false
		}
	}
	return true
}

func guessDecode(input []byte) (string, []byte) {
	decode := func(codec string) (string, []byte) {
		out, err := transform(codec+".decode", input)
		if err != nil {
			return "", nil
		}
		return codec, out
	}
	if codec := compressedCodec(input); codec != "" {
		if name, data := decode(codec); name != "" {
			return name, data
		}
	}
	if !utf8.Valid(input) {
		return "", nil
	}
	text := bytes.TrimSpace(input)
	if len(text) == 0 {
		return "", nil
	}
	switch text[0] {
	case '{', '[':
		// Do not unescape individual fields within an enclosing document.
		return "", nil
	case '"':
		if json.Valid(text) {
			return decode("json")
		}
		return "", nil
	}
	if entityPattern.Match(text) {
		if name, out := decode("html"); name != "" && !bytes.Equal(out, input) {
			return name, out
		}
	}
	if bytes.ContainsRune(text, '%') && !bytes.Contains(text, []byte("://")) {
		return decode("url")
	}
	if hexPattern.Match(text) {
		if name, out := decode("hex"); name != "" && plausibleOutput(out) {
			return name, out
		}
		return "", nil
	}
	if base64Pattern.Match(text) {
		codec := "base64"
		if bytes.ContainsAny(text, "-_") {
			codec = "base64url"
		}
		if name, out := decode(codec); name != "" && plausibleOutput(out) {
			return name, out
		}
	}
	return "", nil
}

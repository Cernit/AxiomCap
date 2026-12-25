package main

import (
	"context"
	"encoding/base64"
	"slices"
	"strings"
)

// Deliberate wire allowlist. A future local transform is not automatically
// exposed to a paired client.
var byteActions = []string{
	"url.encode", "url.decode", "form.encode", "form.decode", "base64.encode", "base64.decode",
	"base64url.encode", "base64url.decode", "hex.encode", "hex.decode", "gzip.encode", "gzip.decode",
	"zlib.encode", "zlib.decode", "html.encode", "html.decode", "json.encode", "json.decode",
	"json.pretty", "json.compact", "sha256", "html.text", "xml.pretty", "ndjson.pretty", "form.pretty", "zip.list",
}

type byteInput struct {
	Data *string `json:"data"`
}

// Require exactly a padded standard Base64 string, including "" for zero
// bytes. encoding/json's []byte would also accept arbitrary integer arrays.
func (q byteInput) bytes() ([]byte, error) {
	if q.Data == nil || len(*q.Data) > base64.StdEncoding.EncodedLen(decodedLimit) || strings.ContainsAny(*q.Data, "\r\n") {
		return nil, errReadInvalid
	}
	data, err := base64.StdEncoding.Strict().DecodeString(*q.Data)
	if err != nil || len(data) > decodedLimit {
		return nil, errReadInvalid
	}
	return data, nil
}

type transformQuery struct {
	byteInput
	Action string `json:"action"`
}
type smartQuery struct {
	byteInput
	MaxSteps int `json:"maxSteps"`
}

type byteStep struct {
	Action string `json:"action"`
	Bytes  int    `json:"bytes"`
	Data   string `json:"data"`
}
type byteResult struct {
	Steps  []byteStep `json:"steps"`
	Notice string     `json:"notice,omitempty"`
}

func newByteStep(action string, data []byte) byteStep {
	return byteStep{action, len(data), base64.StdEncoding.EncodeToString(data)}
}

func transformBytes(ctx context.Context, q transformQuery) (byteResult, error) {
	data, err := q.bytes()
	if err != nil || !slices.Contains(byteActions, q.Action) {
		return byteResult{}, errReadInvalid
	}
	out, err := transform(q.Action, data)
	if err != nil {
		return byteResult{[]byteStep{}, err.Error()}, nil
	}
	return byteResult{Steps: []byteStep{newByteStep(q.Action, out)}}, ctx.Err()
}

func smartBytes(ctx context.Context, q smartQuery) (byteResult, error) {
	data, err := q.bytes()
	if err != nil || q.MaxSteps < 1 || q.MaxSteps > smartStepLimit {
		return byteResult{}, errReadInvalid
	}
	steps, err := smartDecodeContext(ctx, data, q.MaxSteps)
	if ctx.Err() != nil {
		return byteResult{}, ctx.Err()
	}
	if err != nil {
		return byteResult{[]byteStep{}, err.Error()}, nil
	}
	result := byteResult{}
	for _, step := range steps {
		result.Steps = append(result.Steps, newByteStep(step.Codec+".decode", step.Data))
	}
	return result, ctx.Err()
}

package main

import (
	"bytes"
	"reflect"
	"strings"
	"testing"
)

func TestSmartDecodeLayers(t *testing.T) {
	for _, tc := range []struct {
		input string
		chain []string
		want  string
	}{
		{"eyJhIjoxfQ%3D%3D", []string{"url", "base64"}, `{"a":1}`},
		{"41 42 43", []string{"hex"}, "ABC"},
		{`"&lt;sample&gt;"`, []string{"json", "html"}, "<sample>"},
		{"a+b%20c", []string{"url"}, "a+b c"},
		{"8J-YgPCfmIA", []string{"base64url"}, "😀😀"},
		{"a%25252Bb", []string{"url", "url", "url"}, "a+b"},
	} {
		input := []byte(tc.input)
		steps, err := smartDecode(input, 12)
		if err != nil || len(steps) == 0 {
			t.Fatalf("%q %v", tc.input, err)
		}
		var codecs []string
		for _, step := range steps {
			codecs = append(codecs, step.Codec)
		}
		if !reflect.DeepEqual(tc.chain, codecs) || string(steps[len(steps)-1].Data) != tc.want || string(input) != tc.input {
			t.Errorf("%s -> %+v", tc.input, steps)
		}
	}
	for _, codec := range []string{"gzip", "zlib"} {
		payload := []byte(`{"text":"a%20b","id":1234567890123456789}`)
		compressed, _ := transform(codec+".encode", payload)
		encoded, _ := transform("base64.encode", compressed)
		got, err := smartDecode(encoded, 2)
		if err != nil || len(got) != 2 || !bytes.Equal(got[0].Data, compressed) ||
			got[1].Codec != codec || !bytes.Equal(got[1].Data, payload) {
			t.Errorf("%s %+v, %v", codec, got, err)
		}
	}
}

func TestSmartDecodeGuards(t *testing.T) {
	for _, input := range []string{"hello world", "ordinary", "?", "+", "abc%xy", "plain & no entity",
		"https://example.test/?name=a%20b", `{"note":"%3D &amp;"}`, "deadbeef", "AAECAwQF",
		"%%%%", "1f8b", "", strings.Repeat("b", decodedLimit+1)} {
		if steps, err := smartDecode([]byte(input), 12); len(steps) != 0 || err == nil {
			t.Fatalf("unexpected auto transformation of %.24q", input)
		}
	}
	for _, remaining := range []int{1, 2, 6, 12} {
		steps, err := smartDecode([]byte("%"+strings.Repeat("25", 30)), remaining)
		if err != nil || len(steps) != min(remaining, 6) {
			t.Fatalf("step cap %d: %v, %v", remaining, steps, err)
		}
	}
}

package main

import (
	"bytes"
	"strings"
	"testing"
)

func TestDecoderRoundTrips(t *testing.T) {
	for _, kind := range []string{"url", "form", "base64", "base64url", "hex", "gzip", "zlib", "html", "json"} {
		input := []byte("松 🍊+ /?&\"\n\t%\x00")
		if kind != "json" && kind != "html" {
			input = append(input, 0xfb, 0xff, 0x8a)
		}
		original := bytes.Clone(input)
		encoded, err := transform(kind+".encode", input)
		if err != nil {
			t.Fatal(err)
		}
		decoded, err := transform(kind+".decode", encoded)
		if err != nil || !bytes.Equal(decoded, original) || !bytes.Equal(input, original) {
			t.Fatalf("%s %x %v", kind, decoded, err)
		}
	}
	for _, tc := range [][3]string{
		{"url.decode", "a+b%20c", "a+b c"},
		{"form.decode", "a+b%20c", "a b c"},
		{"hex.decode", "41 42\n43", "ABC"},
		{"html.decode", "&lt;hi&gt;&amp;&#x677e;", "<hi>&松"},
		{"base64.decode", "YQ", "a"},
		{"json.compact", " { \"n\": 99999999999999999999, \"n\": 2 } ", "{\"n\":99999999999999999999,\"n\":2}"},
		{"json.pretty", "[1,2]", "[\n  1,\n  2\n]"},
		{"sha256", "abc", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"},
	} {
		out, err := transform(tc[0], []byte(tc[1]))
		if err != nil || string(out) != tc[2] {
			t.Errorf("%s = %q, %v", tc[0], out, err)
		}
	}
}

func TestDecoderLimits(t *testing.T) {
	for action, input := range map[string]string{
		"hex.decode": "123", "base64.decode": "z==", "base64url.decode": "+/8=", "url.decode": "%",
		"form.decode": "%xy", "gzip.decode": "plain", "json.decode": "null", "json.compact": "[] x",
		"json.pretty": "[[]," + strings.Repeat("[", 180) + strings.Repeat("]", 181),
		"json.encode": "\xff", "unknown": "ignore", "hex.encode": strings.Repeat("x", decodedLimit/2+1),
		"url.encode": strings.Repeat("x", decodedLimit+1),
	} {
		if _, err := transform(action, []byte(input)); err == nil {
			t.Errorf("%s accepted invalid input", action)
		}
	}
	raw := bytes.Repeat([]byte("a"), decodedLimit)
	encoded, err := transform("gzip.encode", raw)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = transform("gzip.decode", append(encoded, encoded...)); err == nil {
		t.Fatal("accepted oversized result")
	}
	encoded, _ = transform("zlib.encode", raw)
	if _, err = transform("zlib.decode", append(encoded, 1)); err == nil {
		t.Fatal("accepted extra data after zlib")
	}
	encoded, _ = transform("zlib.encode", raw[:100])
	if _, err = transform("zlib.decode", encoded[:len(encoded)-1]); err == nil {
		t.Fatal("accepted invalid zlib checksum")
	}
}

func TestReadableBodyTransforms(t *testing.T) {
	for _, test := range [][3]string{
		{"html.text", `<title>ignored</title><style>p{}</style><p>Hello <b>松</b>&amp;林</p><script src="a">hidden()</script><div>two<br>three<img src="/a"></div>`, "Hello 松&林\ntwo\nthree"},
		{"xml.pretty", `<a xmlns:p="urn:t"><p:b x="&quot;"/><c>one <b/> two</c><d><![CDATA[<hi/>]]></d></a>`,
			"<a xmlns:p=\"urn:t\">\n  <p:b x=\"&quot;\"/>\n  <c>one <b/> two</c>\n  <d><![CDATA[<hi/>]]></d>\n</a>"},
		{"xml.pretty", `<a xml:space="preserve"> <b/>  <c/> </a>`, `<a xml:space="preserve"> <b/>  <c/> </a>`},
		{"ndjson.pretty", "{\"a\":1}\r\n\n[2,3]\n", "{\n  \"a\": 1\n}\n[\n  2,\n  3\n]"},
		{"form.pretty", "q=a+b&q=%2B&flag&empty=&a=%0A", "\"q\" = \"a b\"\n\"q\" = \"+\"\n\"flag\"\n\"empty\" = \"\"\n\"a\" = \"\\n\""},
	} {
		input := []byte(test[1])
		out, err := transform(test[0], input)
		if err != nil || string(out) != test[2] || string(input) != test[1] {
			t.Errorf("%s = %q, %v", test[0], out, err)
		}
	}
	for _, test := range [][2]string{
		{"xml.pretty", "<x><y></x>"}, {"xml.pretty", "<x/><y/>"}, {"xml.pretty", strings.Repeat("<x>", 70)},
		{"xml.pretty", `<!DOCTYPE doc [<!ENTITY x SYSTEM "file:///ignored">]><doc>&x;</doc>`},
		{"ndjson.pretty", "{}\n["}, {"html.text", "<script>x()</script>"}, {"form.pretty", "test=%ff"},
		{"form.pretty", strings.Repeat("&", decodedLimit/2)},
	} {
		if _, err := transform(test[0], []byte(test[1])); err == nil {
			t.Errorf("expected fallback for %s", test[0])
		}
	}
}

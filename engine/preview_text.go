package main

import (
	"archive/zip"
	"bytes"
	"encoding/xml"
	"fmt"
	"io"
	"net/url"
	"strconv"
	"strings"
	"unicode/utf8"

	"golang.org/x/net/html"
)

// These are display transforms only. Return nil to keep the original text
// on malformed input or when expanding the document would exceed the budget.
func previewText(action string, input []byte) []byte {
	if action == "zip.list" {
		// Read only the central directory. Never open or extract any entry.
		z, err := zip.NewReader(bytes.NewReader(input), int64(len(input)))
		if err != nil {
			return nil
		}
		var listing bytes.Buffer
		fmt.Fprintf(&listing, "ZIP · %d 项", len(z.File))
		for _, file := range z.File {
			fmt.Fprintf(&listing, "\n%q  %d B", file.Name, file.UncompressedSize64)
			if listing.Len() > decodedLimit {
				return nil
			}
		}
		return listing.Bytes()
	}
	if !utf8.Valid(input) || bytes.IndexByte(input, 0) >= 0 {
		return nil
	}
	var out bytes.Buffer
	switch action {
	case "html.text":
		return htmlText(input)
	case "xml.pretty":
		return prettyXML(input)
	case "ndjson.pretty":
		for line := range bytes.Lines(input) {
			if len(bytes.TrimSpace(line)) == 0 {
				continue
			}
			item := formatJSON(line, true)
			if item == nil || out.Len()+len(item) > decodedLimit {
				return nil
			}
			if out.Len() > 0 {
				out.WriteByte('\n')
			}
			out.Write(item)
		}
	case "form.pretty":
		// Parse one field at a time to retain duplicate names, flags and order.
		for field := range strings.SplitSeq(string(input), "&") {
			k, v, hasValue := strings.Cut(field, "=")
			name, err := url.QueryUnescape(k)
			value, valueErr := url.QueryUnescape(v)
			if err != nil || valueErr != nil || !utf8.ValidString(name) || !utf8.ValidString(value) {
				return nil
			}
			if out.Len() > 0 {
				out.WriteByte('\n')
			}
			out.WriteString(strconv.Quote(name))
			if hasValue {
				out.WriteString(" = ")
				out.WriteString(strconv.Quote(value))
			}
			if out.Len() > decodedLimit {
				return nil
			}
		}
	}
	return out.Bytes()
}

// Extract inert text only. Do not load resources or pass captured markup
// to a browser. Keep inline words together and separate block elements.
func htmlText(input []byte) []byte {
	z := html.NewTokenizer(bytes.NewReader(input))
	var out bytes.Buffer
	var hidden string
	var space byte
	for {
		kind := z.Next()
		switch kind {
		case html.ErrorToken:
			if z.Err() == io.EOF {
				return out.Bytes()
			}
			return nil
		case html.StartTagToken, html.EndTagToken, html.SelfClosingTagToken:
			name, _ := z.TagName()
			tag := string(name)
			if hidden != "" {
				if kind == html.EndTagToken && tag == hidden {
					hidden = ""
				}
				continue
			}
			switch tag {
			case "script", "style", "title", "iframe":
				if kind == html.StartTagToken {
					hidden = tag
				}
			case "br", "hr", "p", "div", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6",
				"section", "article", "header", "footer", "main", "pre", "blockquote":
				space = '\n'
			case "td", "th":
				if space == 0 {
					space = ' '
				}
			}
		case html.TextToken:
			if hidden != "" {
				continue
			}
			for _, b := range z.Text() {
				switch b {
				case ' ', '\n', '\t', '\r', '\f':
					if space == 0 {
						space = ' '
					}
				default:
					if out.Len() > 0 && space != 0 {
						out.WriteByte(space)
					}
					space = 0
					out.WriteByte(b)
				}
			}
		}
	}
}

// Use exact source spans so prefixes, comments, CDATA and entity spelling
// survive indentation. The decoder never loads external resources.
func prettyXML(input []byte) []byte {
	d := xml.NewDecoder(bytes.NewReader(input))
	var out bytes.Buffer
	type element struct {
		start, pos   int
		mixed, child bool
	}
	var stack []element
	var root bool
	newline := func() {
		if out.Len() > 0 {
			out.WriteByte('\n')
			out.WriteString(strings.Repeat("  ", len(stack)))
		}
	}
	for out.Len() <= decodedLimit {
		start := int(d.InputOffset())
		tok, err := d.Token()
		if err == io.EOF && root {
			return out.Bytes()
		}
		if err != nil {
			return nil
		}
		raw := input[start:d.InputOffset()]
		n := len(stack)
		switch t := tok.(type) {
		case xml.StartElement:
			if n == 0 && root || n >= 64 {
				return nil
			}
			root = true
			if n > 0 {
				stack[n-1].child = true
			}
			newline()
			e := element{start: start, pos: out.Len()}
			for _, a := range t.Attr {
				if a.Name.Space == "http://www.w3.org/XML/1998/namespace" && a.Name.Local == "space" && a.Value == "preserve" {
					e.mixed = true
				}
			}
			stack = append(stack, e)
		case xml.EndElement:
			e := stack[n-1]
			stack = stack[:n-1]
			// Inserting indentation into a text node can change its meaning.
			if e.mixed || !e.child {
				out.Truncate(e.pos)
				raw = input[e.start:d.InputOffset()]
			} else {
				newline()
			}
		case xml.CharData:
			if len(bytes.TrimSpace(raw)) > 0 {
				if n == 0 {
					return nil
				}
				stack[n-1].mixed = true
			}
			continue
		default:
			newline()
		}
		out.Write(raw)
	}
	return nil
}

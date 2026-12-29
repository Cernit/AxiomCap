package main

import (
	"bytes"
	"os"
	"path/filepath"
	"strconv"
	"testing"
)

// Run with go test -bench=BenchmarkRecording -benchmem -run '^$'.
// Warm each query before measuring paging, including alternating filters.
func BenchmarkRecording(b *testing.B) {
	root, id := b.TempDir(), uid()
	s, err := openStore(root, id)
	if err != nil {
		b.Fatal(err)
	}
	if err := os.Mkdir(s.dir, 0700); err != nil {
		b.Fatal(err)
	}
	f, err := os.Create(filepath.Join(s.dir, "traffic"))
	if err != nil {
		b.Fatal(err)
	}
	defer f.Close()
	w := recordWriter{recordStore: s, f: f, seen: map[string]diskChecks{}, meta: recordingStatus{ID: id, Limit: 1 << 30}}
	defer w.closeTail()
	const count = 20000
	for i := range count {
		path := "/api/items/" + strconv.Itoa(i)
		x := Exchange{Summary: Summary{ID: uid(), Session: id, Host: "api.example.test", Path: path, Method: "GET", At: int64(i), State: "已完成"},
			Request: &Message{URL: "https://api.example.test" + path, Method: "GET"}}
		if err := w.appendRow(x); err != nil {
			b.Fatal(err)
		}
	}
	large := Exchange{Summary: Summary{ID: uid(), Session: id, Host: "api.example.test", Path: "/large", At: count, Code: 200, Method: "GET"},
		Response: &Message{Code: 200, Body: make([]byte, bodyLimit), Partial: true, Size: 8 << 20}}
	pos := w.pos
	if err := w.appendRow(large); err != nil {
		b.Fatal(err)
	}
	for i := bodyLimit; i < 8<<20; i += tailChunk {
		if err := w.appendChunk(recordEvent{tail: large.ID + ".res", chunk: bytes.Repeat([]byte{byte(i >> 16)}, tailChunk)}); err != nil {
			b.Fatal(err)
		}
	}
	if err := s.writeMeta(w.meta); err != nil {
		b.Fatal(err)
	}
	e := newEngine()
	for _, conditions := range []int{2, 3} {
		b.Run("Alternate"+strconv.Itoa(conditions), func(b *testing.B) {
			terms := []string{"items", "items/", "/items"}[:conditions]
			c := command{Op: "recordPage", Session: id, Path: root}
			for _, term := range terms {
				c.Token = term
				if _, err := e.recordCommand(c); err != nil {
					b.Fatal(err)
				}
			}
			n := 0
			for b.Loop() {
				c.Token = terms[n%conditions]
				c.Rev = int64(n / conditions * recordingPageSize % count)
				v, err := e.recordCommand(c)
				if err != nil || v.(map[string]any)["Matches"] != count {
					b.Fatal("wrong filtered page", err)
				}
				n++
			}
		})
	}
	for _, tc := range []struct {
		name string
		c    command
	}{
		{"NextPage", command{Op: "recordPage"}},
		{"FilteredPage", command{Op: "recordPage", Token: "items"}},
		{"LastSlice", command{Op: "recordSlice", ID: large.ID, Rev: pos, Action: "res", Offset: (8 << 20) - bodyLimit}},
	} {
		b.Run(tc.name, func(b *testing.B) {
			c := tc.c
			c.Session, c.Path = id, root
			if _, err := e.recordCommand(c); err != nil {
				b.Fatal(err)
			}
			b.ResetTimer()
			for b.Loop() {
				if c.Op == "recordPage" {
					c.Rev = (c.Rev + recordingPageSize) % count
				}
				r, err := e.recordCommand(c)
				if err != nil {
					b.Fatal(err)
				}
				v := r.(map[string]any)
				if c.Op == "recordPage" && len(v["Rows"].([]diskIndex)) != recordingPageSize || c.Op == "recordSlice" && len(v["Data"].([]byte)) != bodyLimit {
					b.Fatal("wrong page size")
				}
			}
		})
	}
}

// Preview a 12.5 MiB selection using the same command as the Android picker.
// Exercise both encoders with all bodies enabled and no backing recording.
func BenchmarkPreviewWorkingSet(b *testing.B) {
	for _, format := range []string{"json", "har"} {
		b.Run(format, func(b *testing.B) {
			e, session := newEngine(), uid()
			const n = 200
			ids := make([]string, 0, n)
			for i := range n {
				x := e.record(flow{Protocol: "HTTP/1.1", Host: "example.test"}, session)
				x.Method, x.Code, x.State = "GET", 200, "已完成"
				x.Request = &Message{URL: "https://example.test/fixture", Method: "GET"}
				x.Response = &Message{Code: 200, Body: bytes.Repeat([]byte{byte('a' + i%26)}, bodyLimit), Size: bodyLimit}
				e.put(x)
				ids = append(ids, x.ID)
			}
			q := exportRequest{Session: session, IDs: ids, Format: format, Bodies: true}
			cmd := phoneExport(b, b.TempDir(), "selection", q)
			b.SetBytes(int64(n * bodyLimit))
			b.ReportAllocs()
			b.ResetTimer()
			for range b.N {
				value, err := e.execute(cmd, nil)
				if err != nil {
					b.Fatal(err)
				}
				report := value.(exportReview)
				if report.Count != n || report.Source != workingSet || report.Bytes < n*bodyLimit {
					b.Fatal(report)
				}
			}
		})
	}
}

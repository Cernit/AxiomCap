package main

import (
	"bytes"
	"os"
	"path/filepath"
	"strconv"
	"testing"
)

// Run with go test -bench=BenchmarkRecording -benchmem -run '^$'.
// The query and offsets are stable to measure paging, not initial indexing.
func BenchmarkRecording(b *testing.B) {
	root, id, key := b.TempDir(), uid(), make([]byte, 32)
	s, err := openStore(root, id, key)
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
			c.Session, c.Path, c.Data = id, root, key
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

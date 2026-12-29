package main

import (
	"io"
	"os"
	"path/filepath"
	"testing"
	"time"
)

// Small previews can return pending immediately. The same operation must
// also be executable after a longer preview returned preparing to the PC.
func (d *remoteTest) finishTransfer(peer testPeer, action string, q any) mutationResult {
	d.t.Helper()
	var r mutationResult
	d.post(peer, action, q, 200, &r)
	deadline := time.Now().Add(15 * time.Minute)
	for r.State == "preparing" && time.Now().Before(deadline) {
		time.Sleep(100 * time.Millisecond)
		d.post(peer, "operations_get", map[string]string{"operationId": r.ID}, 200, &r)
	}
	if r.State != "pending" {
		d.t.Fatal(action, r.State, r.Error)
	}
	done := d.runTask(peer)
	if done.State != "succeeded" || done.ID != r.ID {
		d.t.Fatal(action, done)
	}
	return done
}

func TestPairedSessionRoundTrip(t *testing.T) {
	for _, format := range []string{"json", "har"} {
		t.Run(format, func(t *testing.T) {
			d := startRemoteTest(t)
			pc := d.pair("web")
			p := d.e.remote.current.peers[pc.key]
			var path string
			var count, size int
			if format == "json" {
				path, count, _, size = streamedJSONFixture(t)
			} else {
				path, count, size, _ = streamedHARFixture(t)
			}
			f, err := os.Open(path)
			if err != nil {
				t.Fatal(err)
			}
			defer f.Close()
			info, err := f.Stat()
			if err != nil {
				t.Fatal(err)
			}
			length := int(info.Size())
			// No whole-file buffers at either endpoint. Exercise the wire
			// contract around chunk and 32-bit offsets in every run. Opt in
			// to send even the intervening chunks through loopback TLS.
			allHTTP := os.Getenv("AXIOM_TRANSFER_HTTP") != ""
			buf := make([]byte, chunkLimit)
			var export mutationResult
			for pass := 0; pass < 2; pass++ {
				upload := stageChunk{Upload: uid(), Name: filepath.Base(path), Size: length}
				var file string
				for upload.Offset < length {
					offset := upload.Offset
					n := min(chunkLimit, length-offset)
					wire := allHTTP || offset == 0 || offset+n == length ||
						offset <= 1<<31 && offset+n > 1<<31 || offset <= 1<<32 && offset+n > 1<<32
					if pass == 0 {
						if _, err := io.ReadFull(f, buf[:n]); err != nil {
							t.Fatal(err)
						}
						upload.Data = buf[:n]
					} else {
						q := readChunk{File: export.File, Offset: offset}
						var chunk fileChunk
						if wire {
							d.post(pc, "files_read", q, 200, &chunk)
						} else {
							chunk, err = p.download(q)
						}
						if err != nil || chunk.File != export.File || len(chunk.Data) != n ||
							chunk.Size != length || chunk.Next != offset+n || chunk.Expires < export.FileExpires {
							t.Fatal("download", offset, chunk.Next, chunk.Size, err)
						}
						upload.Data = chunk.Data
					}
					var reply fileChunk
					if wire {
						d.post(pc, "files_stage", upload, 200, &reply)
					} else {
						reply, err = p.stage(upload)
					}
					if err != nil || file != "" && file != reply.File || reply.Size != length || reply.Next != offset+n {
						t.Fatal("upload", offset, reply.Next, reply.Size, err)
					}
					file, upload.Offset = reply.File, reply.Next
				}
				imported := d.finishTransfer(pc, "session_import", importRequest{uid(), file})
				t.Logf("pass %d: %d bytes, %d records", pass, length, imported.Count)
				if imported.Count != count || imported.Preview.Bytes != length || imported.Preview.Partial != 0 ||
					len(d.e.workingArchive(imported.Session).Rows) != min(rowLimit, count) || d.e.used > byteLimit {
					t.Fatal("recording or working set differs", imported, d.e.used)
				}
				r, err := d.e.localReader(d.root).openRecording(t.Context(), imported.Session)
				if err != nil {
					t.Fatal(err)
				}
				defer r.close()
				first, err := r.exchangeAt(r.index.order[0])
				if err != nil || len(r.index.order) != count {
					t.Fatal(err, len(r.index.order))
				}
				if format == "json" {
					checkPattern(t, r.recordStore, first, "req", first.Request, size, 1)
					checkPattern(t, r.recordStore, first, "res", first.Response, size-3, 37)
				} else {
					checkPattern(t, r.recordStore, first, "res", first.Response, size, 99)
				}
				if pass == 0 {
					var page recordsPage
					d.post(pc, "records_list", recordsQuery{Source: closedHistory, SessionID: imported.Session}, 200, &page)
					export = d.finishTransfer(pc, "session_export", exportRequest{ID: uid(), Instance: d.e.reads.instance,
						Session: imported.Session, Source: closedHistory, Version: page.Version, Format: format,
						All: true, Query: true, Bodies: true, Comments: true})
					length = export.Preview.Bytes
					if export.File == "" || export.Count != count || length <= 16<<20 || format == "json" && length <= 32<<20 {
						t.Fatal("incomplete export", export, length)
					}
				}
			}
		})
	}
}

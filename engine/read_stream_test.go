package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"io"
	"net/http"
	"net/http/httptest"
	"slices"
	"testing"
	"time"
)

func readPinnedBody(t *testing.T, c readClient, ref recordRef, version, direction string, want []byte, partial bool) {
	t.Helper()
	q := bodyQuery{recordLookup: recordLookup{ref, liveHistory, version}, Direction: direction, Limit: bodyLimit - 13}
	for {
		p, err := c.body(t.Context(), q)
		if err != nil || p.Partial != partial || p.Retained != len(want) || p.Offset != q.Offset || p.Version != version || p.Bytes != min(len(want)-q.Offset, q.Limit) {
			t.Fatalf("%s offset %d got %d retained %d want %d partial %t error %v", direction, q.Offset, p.Bytes, p.Retained, len(want), p.Partial, err)
		}
		b, err := base64.StdEncoding.DecodeString(p.Data)
		if err != nil || !bytes.Equal(b, want[q.Offset:q.Offset+p.Bytes]) {
			t.Fatal(direction, "wrong bytes", q.Offset, err)
		}
		if p.Next == nil {
			if q.Offset+p.Bytes != len(want) {
				t.Fatal("missing bytes")
			}
			break
		}
		if *p.Next != q.Offset+p.Bytes || p.Bytes == 0 {
			t.Fatal("stalled paging", q.Offset)
		}
		q.Offset = *p.Next
	}
}

func TestLiveHistoryOpenUploadAndSSEAcrossEviction(t *testing.T) {
	c := liveReader(t)
	e := c.e
	upload := bytes.Repeat([]byte{1, 255, 0, 42}, 36171)
	first := bytes.Repeat([]byte("data: first\n\n"), 13700)
	second := bytes.Repeat([]byte("data: second\n\n"), 8999)
	whole := bytes.Join([][]byte{first, second}, nil)
	uploaded := make(chan bool, 1)
	start, more, finish := make(chan struct{}), make(chan struct{}), make(chan struct{})
	origin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		b, err := io.ReadAll(r.Body)
		uploaded <- err == nil && bytes.Equal(b, upload)
		for _, stage := range []struct {
			allow chan struct{}
			data  []byte
		}{{start, first}, {more, second}, {finish, nil}} {
			select {
			case <-stage.allow:
			case <-r.Context().Done():
				return
			}
			if stage.data == nil {
				return
			}
			if stage.allow == start {
				w.Header().Set("Content-Type", "text/event-stream")
			}
			if _, err := w.Write(stage.data); err != nil {
				return
			}
			w.(http.Flusher).Flush()
		}
	}))
	defer origin.Close()
	front := httptest.NewServer(e.handler(flow{App: "test", Host: "loopback.test"}, origin.Listener.Addr().String(), false, e.session))
	defer front.Close()
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, "POST", front.URL+"/events", bytes.NewReader(upload))
	if err != nil {
		t.Fatal(err)
	}
	type response struct {
		r   *http.Response
		err error
	}
	got := make(chan response, 1)
	go func() { r, err := front.Client().Do(req); got <- response{r, err} }()
	select {
	case ok := <-uploaded:
		if !ok {
			t.Fatal("request changed in transit")
		}
	case <-ctx.Done():
		t.Fatal(ctx.Err())
	}
	q := recordsQuery{SessionID: e.session, Source: liveHistory}
	waiting := mustRecords(t, c, q)
	if waiting.Total != 1 || waiting.Incomplete {
		t.Fatal(waiting.recordCoverage)
	}
	ref := waiting.Items[0].Ref
	readPinnedBody(t, c, ref, waiting.Version, "request", upload, true)
	close(start)
	resp := <-got
	if resp.err != nil {
		t.Fatal(resp.err)
	}
	defer resp.r.Body.Close()
	receive := func(want []byte) {
		t.Helper()
		buf := make([]byte, len(want))
		if _, err := io.ReadFull(resp.r.Body, buf); err != nil || !bytes.Equal(buf, want) {
			t.Fatal("response changed in transit", err)
		}
	}
	receive(first)
	pinned := mustRecords(t, c, q)
	if pinned.StreamCount != 2 || pinned.StreamsLimited {
		t.Fatal(pinned.recordCoverage)
	}
	readPinnedBody(t, c, ref, pinned.Version, "response", first, true)
	// Even an open connection may leave the recent memory window. Its
	// archive frame and bounded stream progress must still be readable.
	for i := range rowLimit + 1 {
		e.put(liveRow(e, i))
	}
	if _, ok := e.lookup(ref.RecordID); ok {
		t.Fatal("expected eviction")
	}
	close(more)
	receive(second)
	next := mustRecords(t, c, q)
	readPinnedBody(t, c, ref, next.Version, "response", whole, true)
	readPinnedBody(t, c, ref, pinned.Version, "response", first, true)
	close(finish)
	if rest, err := io.ReadAll(resp.r.Body); err != nil || len(rest) != 0 {
		t.Fatal("unexpected response tail", err)
	}
	readPinnedBody(t, c, ref, next.Version, "response", whole, true)
	last := mustRecords(t, c, q)
	if last.Total != rowLimit+2 || last.Incomplete {
		t.Fatal(last.recordCoverage)
	}
	readPinnedBody(t, c, ref, last.Version, "response", whole, false)
	readPinnedBody(t, c, ref, last.Version, "request", upload, false)
	if _, ok := e.lookup(ref.RecordID); ok {
		t.Fatal("evicted record returned to working set")
	}
}

func TestStreamPrefixRespectsStorageGapsAndOverlap(t *testing.T) {
	p := streamPrefix{pending: []byte("abcde"), received: 15}
	for _, tc := range []struct {
		from, offset, limit, end int
		want                     string
	}{
		{8, 0, 15, 8, ""}, // missing block
		{10, 0, 15, 15, "abcde"},
		{10, 12, 1, 15, "c"},
		{13, 10, 5, 15, "de"}, // a flush straddled the snapshot
		{15, 0, 15, 15, ""},
	} {
		var b bytes.Buffer
		n, err := p.writePending(&b, tc.from, tc.offset, tc.limit)
		if err != nil || n != tc.end || b.String() != tc.want {
			t.Fatal(tc, b.String(), n, err)
		}
	}
}

func TestLiveBodyStorageCeilingAndBinaryPaging(t *testing.T) {
	e, options := newEngine(), diskTestOptions(t)
	options.BudgetMiB = 128
	options.BodyKiB = maxStoredBody >> 10
	e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: options})
	defer stopDisk(t, e)
	c := readClient{e: e, root: options.Dir, clientID: uid()}
	x := liveRow(e, 0)
	b := bytes.Repeat([]byte{0xff, 0, 0xfc, 0x00}, maxStoredBody/4+1)
	tail := e.bodyTail(e.session, x.ID, "res")
	// Feed the synthetic body in batches smaller than the writer queue.
	// This test covers the storage limit, independent of disk throughput.
	for batch := range slices.Chunk(b[bodyLimit:], recordQueueBytes/2) {
		tail.add(batch)
		done := make(chan recordingCheckpoint, 1)
		if !tail.writer.checkpoint(done) {
			t.Fatal("cannot drain body batch")
		}
		select {
		case <-done:
		case <-time.After(10 * time.Second):
			t.Fatal("body batch did not drain")
		}
	}
	tail.flush()
	x.Response = &Message{Code: 200, Body: b[:bodyLimit], Size: int64(len(b)), Partial: true}
	e.put(x)
	q := recordsQuery{SessionID: e.session, Source: liveHistory}
	p := mustRecords(t, c, q)
	ref := p.Items[0].Ref
	readPinnedBody(t, c, ref, p.Version, "response", b[:maxStoredBody], true)
	part, err := c.body(t.Context(), bodyQuery{recordLookup: recordLookup{ref, liveHistory, p.Version}, Direction: "response", Encoding: "utf8", Offset: maxStoredBody - 4})
	if err != nil || part.Encoding != "base64" || part.Next != nil || part.Bytes != 4 || !part.Partial || !part.Incomplete || part.Size != int64(len(b)) {
		t.Fatal(part, err)
	}
	complete := *x.Response
	complete.Size = maxStoredBody
	x.Response = &complete
	e.put(x)
	p = mustRecords(t, c, q)
	readPinnedBody(t, c, ref, p.Version, "response", b[:maxStoredBody], false)
}

func TestStreamSnapshotMemoryBound(t *testing.T) {
	r := recorder{streams: map[string]*recordingStream{}}
	block := make([]byte, bodyLimit)
	for n := range (byteLimit / bodyLimit) + 1 {
		r.streams[string(rune(n))] = &recordingStream{latest: streamPrefix{body: block, received: bodyLimit}}
	}
	view, limited := r.snapshotStreams()
	if !limited || len(view) != byteLimit/bodyLimit {
		t.Fatal(len(view), limited)
	}
}

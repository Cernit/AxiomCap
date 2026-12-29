package packets

import (
	"bytes"
	"errors"
	"fmt"
	"hash/crc32"
	"io"
	"os"
	"path/filepath"
	"testing"
)

func BenchmarkPayloadTap(b *testing.B) {
	for _, n := range []int{96, 1350, 16406, 32 << 10} {
		b.Run(fmt.Sprint(n), func(b *testing.B) {
			t := NewPayloadQueue()
			p := t.Payload(ConnectionID{1}, n < 1500)
			buf := make([]byte, n)
			b.ReportAllocs()
			b.SetBytes(int64(n))
			b.ResetTimer()
			for i := 0; i < b.N; i++ {
				p.Record(i%2 == 0, buf)
				select {
				case batch := <-t.Ready():
					t.Release(batch)
				default:
				}
			}
		})
	}
}

func BenchmarkPayloadIndex(b *testing.B) {
	dir := b.TempDir()
	w, tap := NewPayloadWriter(dir), NewPayloadQueue()
	defer w.Close()
	var id ConnectionID
	for i := 1; i <= 100000; i++ {
		le.PutUint32(id[:], uint32(i))
		conn := tap.Payload(id, false)
		conn.Record(true, []byte("tiny"))
		select {
		case batch := <-tap.Ready():
			w.Append(batch, 1<<30)
			tap.Release(batch)
		default:
		}
	}
	if _, s := flushPayload(b, tap, w, 1<<30); s.Count != 100000 {
		b.Fatal(s)
	}
	b.Run("write", func(b *testing.B) {
		for b.Loop() {
			if !w.checkpoint() {
				b.Fatal("checkpoint failed")
			}
		}
	})
	b.Run("read", func(b *testing.B) {
		for b.Loop() {
			r, err := OpenPayload(dir, id)
			if err != nil {
				b.Fatal(err)
			}
			r.Close()
		}
	})
}

func flushPayload(t testing.TB, tap *Tap, w *PayloadWriter, budget int64) (int64, PayloadStatus) {
	t.Helper()
	tap.Flush(false)
	var cost int64
	for range len(tap.ready) {
		b := <-tap.Ready()
		cost += w.Append(b, budget-cost)
		tap.Release(b)
	}
	return cost, w.Checkpoint(tap.Lost())
}

func readPayload(t *testing.T, dir string, id ConnectionID) *PayloadReader {
	t.Helper()
	r, err := OpenPayload(dir, id)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(r.Close)
	return r
}

func TestPayloadStreamPaging(t *testing.T) {
	dir := t.TempDir()
	w, tap := NewPayloadWriter(dir), NewPayloadQueue()
	defer w.Close()
	conn, other := ConnectionID{1}, ConnectionID{2}
	stream, datagrams := tap.Payload(conn, false), tap.Payload(other, true)
	var want [2][]byte
	for i := range payloadStride*6 + 23 {
		up := i%3 != 0 && (i < 127 || i > 480)
		side := 0
		if up {
			side = 1
		}
		p := bytes.Repeat([]byte{byte(i), byte(i >> 8)}, 4+i%117)
		stream.Record(up, p)
		want[side] = append(want[side], p...)
		datagrams.Record(!up, []byte("other"))
		clear(p)
	}
	huge := bytes.Repeat([]byte{0, 255, 1, 0, 2, 5}, 39000)
	stream.Record(true, huge)
	want[1] = append(want[1], huge...)
	cost, status := flushPayload(t, tap, w, 1<<30)
	if status.Issue != "" || status.QueueDrops+status.StorageDrops != 0 {
		t.Fatal(status)
	}
	var actual int64
	for _, name := range []string{PayloadIndexName, PayloadDataName} {
		st, err := os.Stat(filepath.Join(dir, name))
		if err != nil {
			t.Fatal(err)
		}
		actual += st.Size()
	}
	if cost != actual {
		t.Fatal(cost, actual)
	}
	r := readPayload(t, dir, conn)
	p, err := r.Page(1, false)
	if err != nil || p.Count != payloadStride*6+27 || p.Datagram || len(p.Items) != pageSize || p.UpBytes != int64(len(want[1])) || p.DownBytes != int64(len(want[0])) {
		t.Fatal(p.Count, err)
	}
	for i := 1; i <= p.Count; i += pageSize {
		p, err := r.Page(i, false)
		if err != nil {
			t.Fatal(err)
		}
		for j, item := range p.Items {
			if item.Number != i+j || item.At <= 0 || len(item.Data) != min(item.Length, 24) {
				t.Fatal(i, j, item)
			}
		}
	}
	for side, b := range want {
		up := side == 1
		var dst bytes.Buffer
		n, err := r.ExportStream(&dst, up)
		if err != nil || n != int64(len(b)) || !bytes.Equal(b, dst.Bytes()) {
			t.Fatal(side, n, err)
		}
		for i := 0; i <= len(b); i += 8017 {
			s, err := r.Stream(up, int64(i))
			if err != nil || s.Gap || s.Interrupted || !bytes.Equal(s.Data, b[i:min(i+streamPage, len(b))]) {
				t.Fatal(side, i, len(s.Data), err)
			}
		}
	}
	for _, bad := range []int{-1, 0, p.Count + 1} {
		if _, err = r.Page(bad, true); err == nil {
			t.Fatal("accepted invalid position", bad)
		}
	}
	if _, err = r.Stream(true, -1); err == nil {
		t.Fatal("negative offset")
	}
	if _, err = OpenPayload(dir, ConnectionID{9}); !errors.Is(err, ErrNoPayload) {
		t.Fatal(err)
	}
}

// A large stream crosses the HTTP body cap, checkpoint boundaries and
// multiple export buffers. Neither the viewer nor the exporter needs a copy
// of the whole connection in memory.
func TestPayloadLargeStream(t *testing.T) {
	dir := t.TempDir()
	w, tap := NewPayloadWriter(dir), NewPayloadQueue()
	defer w.Close()
	id := ConnectionID{201}
	flow := tap.Payload(id, false)
	const n = 321
	block := make([]byte, 32<<10)
	want := crc32.NewIEEE()
	for i := range n {
		le.PutUint32(block, uint32(i))
		flow.Record(true, block)
		want.Write(block)
		if i%32 == 31 {
			flushPayload(t, tap, w, 32<<20)
		}
	}
	if _, status := flushPayload(t, tap, w, 32<<20); status.Count != n || status.Issue != "" {
		t.Fatal(status)
	}
	r := readPayload(t, dir, id)
	part, err := r.Stream(true, (n-1)*int64(len(block))-7)
	if err != nil || len(part.Data) != len(block)+7 || !bytes.Equal(part.Data[7:], block) {
		t.Fatal(len(part.Data), err)
	}
	got := crc32.NewIEEE()
	if size, err := r.ExportStream(got, true); err != nil || size != int64(n*len(block)) || got.Sum32() != want.Sum32() {
		t.Fatal(size, err)
	}
}

func TestDatagramBoundariesAndLiveCheckpoint(t *testing.T) {
	dir := t.TempDir()
	w, tap := NewPayloadWriter(dir), NewPayloadQueue()
	defer w.Close()
	id := ConnectionID{22}
	flow := tap.Payload(id, true)
	samples := [][]byte{{}, []byte("abc"), bytes.Repeat([]byte{0xaa}, 65507), {0, 1, 2}}
	for i, b := range samples {
		flow.Record(i%2 == 0, b)
	}
	_, s := flushPayload(t, tap, w, 1<<20)
	if s.Count != 4 {
		t.Fatal(s)
	}
	r := readPayload(t, dir, id)
	flow.Record(false, []byte("later"))
	flushPayload(t, tap, w, 1<<20)
	for i, b := range samples {
		p, err := r.Page(i+1, true)
		if err != nil || p.Count != 4 || !p.Datagram || p.Up != 2 || p.Down != 2 || len(p.Items) != 1 || p.Items[0].Up != (i%2 == 0) || !bytes.Equal(p.Items[0].Data, b) {
			t.Fatal(i, err)
		}
	}
	if _, err := r.Stream(true, 0); err == nil {
		t.Fatal("joined datagrams")
	}
	if _, err := r.ExportStream(io.Discard, true); err == nil {
		t.Fatal("exported UDP as TCP")
	}
	now := readPayload(t, dir, id)
	p, err := now.Page(0, false)
	if err != nil || p.Count != 5 || string(p.Items[4].Data) != "later" {
		t.Fatal(err)
	}
}

func TestPayloadGapAndStorage(t *testing.T) {
	dir := t.TempDir()
	w, tap := NewPayloadWriter(dir), NewPayloadQueue()
	defer w.Close()
	id := ConnectionID{37}
	flow := tap.Payload(id, false)
	for _, up := range []bool{true, false} {
		flow.Record(up, []byte("before"))
	}
	tap.Pause(true)
	flow.Record(true, []byte("paused"))
	flow.Record(false, []byte("paused reply"))
	tap.Pause(false)
	for _, up := range []bool{false, true} {
		flow.Record(up, []byte("after"))
	}
	cost, status := flushPayload(t, tap, w, 1<<20)
	if status.Count != 4 || status.QueueDrops != 0 || status.StorageDrops != 0 {
		t.Fatal(status)
	}
	flow.Record(true, []byte("too large"))
	flow.Record(true, []byte("x"))
	extra, status := flushPayload(t, tap, w, header+1)
	if extra != 0 || status.StorageDrops != 2 || status.Issue == "" || cost <= 0 {
		t.Fatal(cost, extra, status)
	}
	r := readPayload(t, dir, id)
	p, err := r.Page(1, false)
	if err != nil || !p.UpGap || !p.DownGap || p.Count != 4 || !p.Items[2].Gap || !p.Items[3].Gap {
		t.Fatal(p, err)
	}
	for _, up := range []bool{true, false} {
		a, err := r.Stream(up, 0)
		if err != nil || string(a.Data) != "before" || !a.Interrupted || a.Gap {
			t.Fatal(a, err)
		}
		b, err := r.Stream(up, 6)
		if err != nil || string(b.Data) != "after" || b.Interrupted || !b.Gap {
			t.Fatal(b, err)
		}
		if _, err := r.ExportStream(io.Discard, up); err == nil {
			t.Fatal("joined discontinuous stream")
		}
	}
}

// Stall the consumer for a burst of full TLS writes, then repeat with the
// same queue. A burst must fit four writes per batch without eager growth.
func TestPayloadBurst(t *testing.T) {
	tap := NewPayloadQueue()
	defer tap.Dispose()
	if len(tap.free) != slabs {
		t.Fatal("initial pool", len(tap.free))
	}
	flow := tap.Payload(ConnectionID{1}, false)
	buf := make([]byte, 16406)
	const records = 4 * payloadSlabs
	for round := range 2 {
		for i := range records {
			le.PutUint32(buf, uint32(i))
			if !flow.Record(false, buf) {
				t.Fatalf("burst %d dropped write %d", round, i)
			}
			if round == 0 && i == 4*slabs-1 && tap.unallocated != payloadSlabs-slabs {
				t.Fatal("grew before the initial pool filled")
			}
		}
		tap.Flush(false)
		if len(tap.ready) != payloadSlabs || tap.Lost() != 0 {
			t.Fatal(len(tap.ready), tap.Lost())
		}
		for i := range payloadSlabs {
			b := <-tap.Ready()
			if b.count != 4 {
				t.Fatal("writes per batch", b.count)
			}
			for j := range b.count {
				if le.Uint32(b.data[j*(header+len(buf))+header:]) != uint32(4*i+j) {
					t.Fatal("out of order", i, j)
				}
			}
			tap.Release(b)
		}
	}
}

func TestPayloadDamageAndQueue(t *testing.T) {
	dir := t.TempDir()
	w, tap := NewPayloadWriter(dir), NewPayloadQueue()
	defer w.Close()
	id := ConnectionID{3}
	flow := tap.Payload(id, false)
	buf := make([]byte, maxIP)
	for range payloadSlabs + 3 {
		flow.Record(true, buf)
	}
	_, s := flushPayload(t, tap, w, 32<<20)
	if s.QueueDrops != 3 || s.Count != payloadSlabs || s.StorageDrops != 0 {
		t.Fatal(s)
	}
	flow.Record(true, []byte("tail"))
	flushPayload(t, tap, w, 32<<20)
	r := readPayload(t, dir, id)
	if p, err := r.Page(payloadSlabs+1, true); err != nil || !p.UpGap || !p.Items[0].Gap {
		t.Fatal(err)
	}
	for _, name := range []string{PayloadDataName, PayloadIndexName} {
		f, err := os.OpenFile(filepath.Join(dir, name), os.O_RDWR, 0600)
		if err != nil {
			t.Fatal(err)
		}
		if _, err = f.WriteAt([]byte{0xfe}, header+1); err != nil {
			t.Fatal(err)
		}
		f.Close()
		if name == PayloadDataName {
			if _, err := r.Page(1, true); err == nil {
				t.Fatal("accepted corrupt content")
			}
		} else if _, err := OpenPayload(dir, id); err == nil {
			t.Fatal("accepted corrupt index")
		}
	}
}

func TestPayloadGapIsPerSocketAndDirection(t *testing.T) {
	dir := t.TempDir()
	w, tap := NewPayloadWriter(dir), NewPayloadQueue()
	defer w.Close()
	a, b := ConnectionID{17}, ConnectionID{18}
	active, idle := tap.Payload(a, false), tap.Payload(b, false)
	idle.Record(true, []byte("1"))
	active.Record(false, []byte("a"))
	tap.Pause(true)
	if active.Record(true, []byte("omitted")) {
		t.Fatal("recorded while paused")
	}
	tap.Pause(false)
	idle.Record(true, []byte("2"))
	active.Record(true, []byte("resumed"))
	active.Record(false, []byte("b"))
	flushPayload(t, tap, w, 1<<20)
	r := readPayload(t, dir, a)
	s, err := r.Stream(true, 0)
	if err != nil || !s.Gap || !s.HasGap || string(s.Data) != "resumed" {
		t.Fatal(s, err)
	}
	for _, tc := range []struct {
		r    *PayloadReader
		up   bool
		want string
	}{{r, false, "ab"}, {readPayload(t, dir, b), true, "12"}} {
		var b bytes.Buffer
		if _, err := tc.r.ExportStream(&b, tc.up); err != nil || b.String() != tc.want {
			t.Fatal(b.String(), err)
		}
	}
}

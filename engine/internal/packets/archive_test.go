package packets

import (
	"bytes"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

func ip6(up bool, port uint16, b []byte) []byte {
	p := make([]byte, 48+len(b))
	p[0], p[6], p[7] = 0x60, 17, 64
	be.PutUint16(p[4:], uint16(len(p)-40))
	p[8], p[23], p[24], p[39] = 0xfd, 1, 0xfd, 2
	be.PutUint16(p[40:], 1234)
	be.PutUint16(p[42:], port)
	if !up {
		p[23], p[39] = p[39], p[23]
		copy(p[42:44], p[40:42])
		be.PutUint16(p[40:], port)
	}
	be.PutUint16(p[44:], uint16(len(p)-40))
	copy(p[48:], b)
	return p
}

func ip4(seq uint32, flags byte, b string) []byte {
	p := make([]byte, 40+len(b))
	p[0], p[8], p[9] = 0x45, 64, 6
	be.PutUint16(p[2:], uint16(len(p)))
	p[12], p[15], p[16], p[19] = 10, 1, 10, 2
	be.PutUint16(p[20:], 1234)
	be.PutUint16(p[22:], 9876)
	be.PutUint32(p[24:], seq)
	p[32], p[33] = 0x50, flags
	copy(p[40:], b)
	return p
}

func drain(tap *Tap, w *Writer, available int64) int64 {
	tap.Flush(false)
	var cost int64
	for range len(tap.ready) {
		b := <-tap.Ready()
		cost += w.Append(b, available-cost)
		tap.Release(b)
	}
	return cost
}

func archive(t *testing.T, add func(*Tap)) (*Reader, string) {
	t.Helper()
	dir := t.TempDir()
	w := NewWriter(dir)
	tap := NewTap()
	add(tap)
	tap.Flush(true)
	cost := drain(tap, w, 1<<30)
	s := w.Checkpoint(tap.Lost())
	w.Close()
	if s.Issue != "" || s.QueueDrops+s.StorageDrops+s.FlowDrops != 0 {
		t.Fatal(s)
	}
	for _, path := range []string{DataName, IndexName} {
		st, err := os.Stat(filepath.Join(dir, path))
		if err != nil || st.Mode().Perm()&0077 != 0 {
			t.Fatal(path, err)
		}
		cost -= st.Size()
	}
	if cost != 0 {
		t.Fatal("incorrect storage accounting", cost)
	}
	r, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(r.Close)
	return r, dir
}

func TestArchivePagingAndPause(t *testing.T) {
	r, _ := archive(t, func(tap *Tap) {
		for i := 0; i < 301; i++ {
			up := i%2 == 0
			p := ip6(up, 65530, []byte{byte(i)})
			tap.Record(p, up)
			p[48] = 0
			if i == 200 {
				tap.Pause(true)
				tap.Record(ip6(up, 3, []byte("ignored")), up)
				tap.Pause(false)
			}
			if i%5 == 0 {
				tap.Record(ip4(uint32(i), 0x10, "data"), true)
			}
		}
	})
	o, err := r.List(0, "UDP")
	if err != nil || o.Count != 2 || o.Matched != 1 || o.Packets != 362 || o.Items[0].Remote != "[fd00::2]:65530" {
		t.Fatal(o, err)
	}
	f := o.Items[0]
	if f.Up != 151 || f.Down != 150 || f.UpBytes != 151*49 || f.DownBytes != 150*49 || f.Sizes[0] != 301 {
		t.Fatal(f)
	}
	var gaps uint32
	for _, n := range f.Gaps {
		gaps += n
	}
	if gaps != 299 || f.Peak == 0 {
		t.Fatal(f)
	}
	seen := 0
	for cur := int64(0); ; {
		page, err := r.Page(1, cur, false)
		if err != nil || len(page.Items) > 64 {
			t.Fatal(err)
		}
		for _, a := range page.Items {
			if a.Number != uint32(301-seen) || a.Gap != (a.Number == 202) || (a.Interval < 0) != (a.Gap || a.Number == 1) || a.Raw != nil {
				t.Fatal(a)
			}
			seen++
		}
		cur = page.Next
		if cur == 0 {
			break
		}
	}
	if seen != 301 {
		t.Fatal(seen)
	}
	page, _ := r.Page(1, 0, false)
	first := page.Items[0]
	one, err := r.Page(1, first.Position, true)
	if err != nil || len(one.Items) != 1 || !bytes.Equal(one.Items[0].Raw, ip6(true, 65530, []byte{44})) {
		t.Fatal(one, err)
	}
	if _, err = r.Page(2, first.Position, true); err == nil {
		t.Fatal("wrong flow")
	}
	if _, err = r.Page(1, 1<<62, false); err == nil {
		t.Fatal("bad cursor")
	}
}

func TestPCAPNG(t *testing.T) {
	all := [][]byte{ip4(997, 2, ""), ip6(false, 7001, []byte{1}), ip6(true, 7001, []byte{1, 2}), ip6(false, 7001, []byte{1, 2, 3})}
	r, dir := archive(t, func(tap *Tap) {
		for i, p := range all {
			tap.Record(p, i%2 == 0)
		}
	})
	var buf bytes.Buffer
	n, err := r.Export(&buf, 0)
	b := buf.Bytes()
	if err != nil || n != int64(len(b)) || le.Uint32(b) != 0x0a0d0d0a || le.Uint16(b[36:]) != 101 {
		t.Fatal(n, err)
	}
	pos := 48
	for i, ip := range all {
		epb := b[pos:]
		length := int(le.Uint32(epb[4:]))
		if le.Uint32(epb) != 6 || length%4 != 0 || int(le.Uint32(epb[length-4:])) != length || int(le.Uint32(epb[20:])) != len(ip) ||
			!bytes.Equal(epb[28:28+len(ip)], ip) || int(le.Uint32(epb[length-12:])) != 2-i%2 || le.Uint32(epb[12:]) == 0 {
			t.Fatal(i, epb)
		}
		pos += length
	}
	if pos != len(b) {
		t.Fatal("extra bytes")
	}
	if tcpdump, err := exec.LookPath("tcpdump"); err == nil {
		file := filepath.Join(dir, "check.pcapng")
		if err := os.WriteFile(file, b, 0600); err != nil {
			t.Fatal(err)
		}
		out, err := exec.Command(tcpdump, "-nn", "-r", file).CombinedOutput()
		if err != nil || strings.Count(string(out), "7001") != 3 || !strings.Contains(string(out), "9876") {
			t.Fatal(string(out), err)
		}
		t.Log(string(out))
	}
	buf.Reset()
	n, err = r.Export(&buf, 1)
	if err != nil || n != 48+44+40 || !bytes.Equal(buf.Bytes()[76:116], all[0]) {
		t.Fatal(n, err)
	}
}

func TestCheckpointAndDamage(t *testing.T) {
	dir := t.TempDir()
	tap, w := NewTap(), NewWriter(dir)
	defer w.Close()
	for i := 0; i < 2; i++ {
		tap.Record(ip4(1, 16, "one"), true)
		drain(tap, w, 1<<20)
		if i == 0 {
			w.Checkpoint(0)
		}
	}
	// A live reader retains its immutable prefix across checkpoint publication.
	r, err := Open(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	w.Checkpoint(0)
	if n, err := r.Export(io.Discard, 0); err != nil || n != 48+44+44 {
		t.Fatal(n, err)
	}
	f, err := os.OpenFile(filepath.Join(dir, DataName), os.O_WRONLY, 0)
	if err != nil {
		t.Fatal(err)
	}
	_, err = f.WriteAt([]byte{0x80}, header+40)
	f.Close()
	if err != nil {
		t.Fatal(err)
	}
	if _, err := r.Export(io.Discard, 0); err == nil {
		t.Fatal("bad packet CRC")
	}
	if err := os.Truncate(filepath.Join(dir, DataName), 50); err != nil {
		t.Fatal(err)
	}
	if _, err := Open(dir); err == nil {
		t.Fatal("short data")
	}
	idx := filepath.Join(dir, IndexName)
	if err := os.Truncate(idx, 10); err != nil {
		t.Fatal(err)
	}
	if _, err := Open(dir); err == nil {
		t.Fatal("short index")
	}
}

func TestLimitsAndQueue(t *testing.T) {
	tap := NewTap()
	p := ip6(true, 20, make([]byte, 40000))
	for i := 0; i < slabs+17; i++ {
		tap.Record(p, true)
	}
	if tap.Lost() != 17 {
		t.Fatal(tap.Lost())
	}
	w := NewWriter(t.TempDir())
	defer w.Close()
	limit := int64(indexHeader + flowSize + header + len(p))
	if used := drain(tap, w, limit); used != limit {
		t.Fatal(used)
	}
	s := w.Checkpoint(tap.Lost())
	if s.Count != 1 || s.StorageDrops != slabs-1 || s.QueueDrops != 17 || s.Issue == "" {
		t.Fatal(s)
	}
	tap.Record(ip4(1, 2, ""), true)
	drain(tap, w, 1<<30)
	if w.Checkpoint(17).Count != 1 {
		t.Fatal("resumed after storage gap")
	}
}

func TestConcurrentTap(t *testing.T) {
	tap, w := NewTap(), NewWriter(t.TempDir())
	defer w.Close()
	var wg sync.WaitGroup
	for _, up := range []bool{true, false} {
		wg.Go(func() {
			p := ip6(up, 9, nil)
			for range 50000 {
				tap.Record(p, up)
			}
		})
	}
	done := make(chan struct{})
	go func() { wg.Wait(); close(done) }()
	for {
		select {
		case b := <-tap.Ready():
			w.Append(b, 1<<30)
			tap.Release(b)
		case <-done:
			tap.Flush(true)
			drain(tap, w, 1<<30)
			s := w.Checkpoint(tap.Lost())
			if s.Count+s.QueueDrops != 100000 || s.Flows != 1 {
				t.Fatal(s)
			}
			return
		}
	}
}

func TestFrames(t *testing.T) {
	r, _ := archive(t, func(tap *Tap) {
		tap.Record(ip4(1, 2, ""), true)
		tap.Record(ip4(2, 16, "\x00\x05he"), true)
		tap.Record(ip4(2, 16, "\x00\x05he"), true)
		tap.Record(ip4(5, 16, "ello\x00\x03abc"), true)
		tap.Record(ip4(99, 16, "\x00\x01x"), true)
		tap.Record(ip4(45, 2, ""), true)
		tap.Record(ip4(46, 16, "x\x07\x00\x00\x00ok"), true)
		tap.Pause(true)
		tap.Pause(false)
		tap.Record(ip4(53, 16, "x\x07\x00\x00\x00no"), true)
	})
	p, _ := r.Page(1, 0, false)
	if len(p.Items) != 5 {
		t.Fatal(p)
	}
	a, err := r.Frames(1, p.Items[3].Position, Framing{Width: 2, Header: 2})
	if err != nil || fmt.Sprint(a.Frames) != "[[104 101 108 108 111] [97 98 99]]" || !strings.Contains(a.Notice, "序号") {
		t.Fatal(a, err)
	}
	p, _ = r.Page(2, 0, false)
	a, err = r.Frames(2, p.Items[1].Position, Framing{Offset: 1, Width: 4, Header: 5, Little: true, IncludesHeader: true})
	if err != nil || len(a.Frames) != 1 || string(a.Frames[0]) != "ok" || !strings.Contains(a.Notice, "中断") {
		t.Fatal(a, err)
	}
	if _, err = r.Frames(2, p.Items[1].Position, Framing{Offset: 256, Width: 1, Header: 1}); err == nil {
		t.Fatal("bad header")
	}
}

func BenchmarkTap(b *testing.B) {
	for _, size := range []int{96, 512, 1400} {
		b.Run(fmt.Sprint(size), func(b *testing.B) {
			tap := NewTap()
			ip := ip6(true, 1000, make([]byte, size))
			b.ReportAllocs()
			b.SetBytes(int64(len(ip)))
			b.ResetTimer()
			for i := 0; i < b.N; i++ {
				tap.Record(ip, true)
				select {
				case x := <-tap.Ready():
					tap.Release(x)
				default:
				}
			}
		})
	}
}

func TestSparseSeekAndRates(t *testing.T) {
	r, _ := archive(t, func(tap *Tap) {
		for i := 0; i < 3000; i++ {
			tap.Record(ip6(true, 70, nil), true)
			if i%7 == 0 {
				tap.Record(ip6(true, 71, nil), true)
			}
		}
		// Set deterministic timestamps on the synthetic batches.
		tap.Flush(false)
		n := 0
		for range len(tap.ready) {
			b := <-tap.ready
			for pos := 0; pos < b.used; pos += header + 48 {
				if be.Uint16(b.data[pos+header+42:]) == 70 {
					le.PutUint64(b.data[pos+8:], uint64(1000+n/1100)*1e6)
					n++
				}
			}
			tap.ready <- b
		}
	})
	for _, number := range []int{1, 255, 256, 257, 1024, 2047, 2999, 3000} {
		page, err := r.PageNumber(1, number, true)
		if err != nil || int(page.Items[0].Number) != number || len(page.Items) != min(number, 64) {
			t.Fatal(number, err)
		}
		sum := 0
		for _, row := range page.Rates {
			sum += row.Count
		}
		if sum != number || page.Rates[0].Count != (number-1)%1100+1 {
			t.Fatal(number, page.Rates)
		}
	}
	if _, err := r.PageNumber(1, 3001, false); err == nil {
		t.Fatal("nonexistent packet")
	}
}

func TestFlowLimitAndWriteFailure(t *testing.T) {
	tap, w := NewTap(), NewWriter(t.TempDir())
	defer w.Close()
	for i := 1; i <= maxFlows+1; i++ {
		tap.Record(ip6(true, uint16(i), nil), true)
		if i%512 == 0 {
			drain(tap, w, 1<<30)
		}
	}
	tap.Record(ip6(true, 1, nil), true)
	drain(tap, w, 1<<30)
	s := w.Checkpoint(tap.Lost())
	if s.Count != maxFlows+1 || s.Flows != maxFlows || s.FlowDrops != 1 || s.QueueDrops != 0 {
		t.Fatal(s)
	}
	// A failed append cannot publish offsets into a partially written batch.
	w.Close()
	tap.Record(ip6(true, 1, nil), true)
	drain(tap, w, 1<<30)
	s = w.Checkpoint(0)
	if s.StorageDrops != 1 || s.Count != maxFlows+1 || s.Issue == "" {
		t.Fatal(s)
	}
	r, err := Open(w.dir)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	list, err := r.List(0, "")
	if err != nil || len(list.Items) != 64 || list.Items[0].Count != 2 {
		t.Fatal(err)
	}
}

func TestLocalGapAndNoIdleWork(t *testing.T) {
	tap, w := NewTap(), NewWriter(t.TempDir())
	defer w.Close()
	if tap.Pending() {
		t.Fatal("idle")
	}
	ip := ip6(true, 200, make([]byte, 40000))
	for range slabs + 2 {
		tap.Record(ip, true)
	}
	if !tap.Pending() {
		t.Fatal("not scheduled")
	}
	drain(tap, w, 1<<24)
	tap.Record(ip, true)
	drain(tap, w, 1<<24)
	if tap.Pending() || tap.Lost() != 2 {
		t.Fatal(tap.Lost())
	}
	w.Checkpoint(tap.Lost())
	r, err := Open(w.dir)
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	p, err := r.Page(1, 0, false)
	if err != nil || !p.Items[0].Gap || p.Items[0].Interval != -1 {
		t.Fatal(p, err)
	}
	tap.Dispose()
	tap.Record(ip, true)
	if tap.Pending() {
		t.Fatal("late packet")
	}
}

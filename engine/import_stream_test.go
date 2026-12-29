package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"testing/iotest"
)

// Generate and check the data a block at a time so the stress fixture never
// has the whole input, exported JSON or even one large body in memory.
func writePattern(t *testing.T, w io.Writer, seed byte, size int) {
	t.Helper()
	buf := make([]byte, 64<<10)
	for i := range buf {
		buf[i] = byte(13*i) + seed
	}
	for size > 0 {
		buf[0]++
		n := min(size, len(buf))
		if _, err := w.Write(buf[:n]); err != nil {
			t.Fatal(err)
		}
		size -= n
	}
}

func writeEncodedPattern(t *testing.T, w io.Writer, seed byte, size int) {
	t.Helper()
	enc := base64.NewEncoder(base64.StdEncoding, w)
	writePattern(t, enc, seed, size)
	if err := enc.Close(); err != nil {
		t.Fatal(err)
	}
}

// Pad a valid document with trailing JSON whitespace up to the precise
// byte boundary. Only the opt-in "full" test needs this disk space.
func closeDocument(t *testing.T, f *os.File, limit int) {
	t.Helper()
	if os.Getenv("AXIOM_LARGE_SESSION") == "full" {
		n, err := f.Seek(0, io.SeekCurrent)
		if err != nil || n > int64(limit) {
			t.Fatal(n, limit, err)
		}
		buf := bytes.Repeat([]byte{' '}, 64<<10)
		for left := limit - int(n); left > 0; {
			size := min(left, len(buf))
			if _, err := f.Write(buf[:size]); err != nil {
				t.Fatal(err)
			}
			left -= size
		}
	}
	if err := f.Close(); err != nil {
		t.Fatal(err)
	}
}

func importDocument(t *testing.T, e *Engine, root, path, format string) (localImportReport, string) {
	t.Helper()
	open := func() int {
		fd, err := syscall.Open(path, syscall.O_RDONLY, 0)
		if err != nil {
			t.Fatal(err)
		}
		return fd
	}
	cmd, preview := reviewPhoneImport(t, e, command{Action: format, Path: root, FD: open()})
	stat, err := os.Stat(path)
	if err != nil || int64(preview.Bytes) != stat.Size() || len(e.rows) != 0 {
		t.Fatal(err, preview)
	}
	if entries, _ := os.ReadDir(root); len(entries) != 0 {
		t.Fatal("preview published a recording", entries)
	}
	cmd.FD = open()
	v, err := e.execute(cmd, nil)
	if err != nil {
		t.Fatal(err)
	}
	got := v.(localImportResult)
	if got.State != "succeeded" || got.Count != preview.Count || got.Session == "" ||
		len(e.rows) != preview.Cached || len(e.rows) > rowLimit || e.used > byteLimit {
		t.Fatal(got.State, got.Count, preview.Count, len(e.rows), e.used)
	}
	return preview, got.Session
}

func exportDocument(t *testing.T, e *Engine, root, session, format string) string {
	t.Helper()
	cmd, review := reviewPhoneExport(t, e, phoneExport(t, root, "selection", exportRequest{
		Format: format, Session: session, All: true, Bodies: true, Comments: true, Query: true,
	}))
	out := filepath.Join(t.TempDir(), "copy."+format)
	f, err := os.Create(out)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if _, err := writePhoneExport(t, e, cmd, f); err != nil {
		t.Fatal(err)
	}
	if stat, err := f.Stat(); err != nil || stat.Size() != int64(review.Bytes) {
		t.Fatal("wrong file size", err, review.Bytes)
	}
	return out
}

func checkPattern(t *testing.T, s recordStore, x Exchange, side string, m *Message, size int, seed byte) {
	t.Helper()
	if m == nil || len(m.Body) != bodyLimit || m.Size != int64(size) || m.Partial {
		t.Fatal("incorrect original preview or size", side)
	}
	want, got := sha256.New(), sha256.New()
	writePattern(t, want, seed, size)
	n, err := s.readBody(x.ID, side, m, 0, maxStoredBody, got)
	if err != nil || n != size || !bytes.Equal(want.Sum(nil), got.Sum(nil)) {
		t.Fatal("incorrect original body", side, n, size, err)
	}
}

// AXIOM_LARGE_SESSION=1 covers the 150k row and 64 MiB side boundaries,
// and a real GiB-scale document, without requiring a huge fixture in git.
func streamedJSONFixture(t *testing.T) (string, int, int, int) {
	t.Helper()
	count, large, size := rowLimit+20, 1, (13<<20)+17
	if os.Getenv("AXIOM_LARGE_SESSION") != "" {
		count, large, size = maxFrames, 7, maxStoredBody
	}
	if os.Getenv("AXIOM_LARGE_SESSION") == "full" {
		large = 47
	}
	dir := t.TempDir()
	path := filepath.Join(dir, "original.axcap")
	f, err := os.Create(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	// The child precedes its parent in the document. The parent's ID also
	// follows its bodies and the version/markers come after the rows.
	fmt.Fprint(f, "\xef\xbb\xbf"+`{"Rows":[{"ID":"child","Parent":"0","Session":"original","At":2,"Protocol":"TCP"}`)
	for i := 0; i < count-1; i++ {
		fmt.Fprint(f, `,{"Session":"original","Protocol":"HTTPS/2","Path":"/items",`)
		if i < large {
			fmt.Fprint(f, `"Method":"POST","State":"已完成","Comment":"saved","Request":{"URL":"https://example.test/path?q=1","Headers":{"Body":["ordinary header"]},"Method":"POST","Body":"`)
			writeEncodedPattern(t, f, byte(i+1), size)
			fmt.Fprintf(f, `","Size":%d},"Response":{"Code":200,"Size":%d,"Body":"`, size, size-3)
			writeEncodedPattern(t, f, byte(i+37), size-3)
			fmt.Fprint(f, `"},"Sent":{"Method":"POST","Body":"aGk=","Size":2},"Delivered":{"Code":201,"Body":"eQ==","Size":1},`)
		}
		fmt.Fprintf(f, `"At":%d,"ID":"%d"}`, 2*i+1, i)
	}
	fmt.Fprint(f, `],"Version":1,"Format":"AxiomCap","Moments":[{"At":1,"ID":"old","Label":"start"}]}`+"\n")
	closeDocument(t, f, sessionFileLimit)
	return path, count, large, size
}

func TestStreamedSessionRoundTrip(t *testing.T) {
	path, count, large, size := streamedJSONFixture(t)
	var original string
	for pass := 0; pass < 2; pass++ {
		e, root := newEngine(), t.TempDir()
		p, session := importDocument(t, e, root, path, "json")
		t.Logf("pass %d: %d rows, %d bytes, cached %d (%d bytes)", pass, p.Count, p.Bytes, p.Cached, e.used)
		if p.Count != count || p.Cached != rowLimit || p.Bytes <= 32<<20 || p.Partial != 0 || p.MomentCount != 1 || p.Comments != large {
			t.Fatal(p)
		}
		cold := newEngine()
		open := diskCall(t, cold, command{Op: "recordOpen", Path: root, Session: session})
		if open["Count"] != count || len(cold.rows) != rowLimit || cold.used > byteLimit || cold.moments[session][0].Label != "start" {
			t.Fatal(open, len(cold.rows), cold.used)
		}
		r, err := cold.localReader(root).openRecording(t.Context(), session)
		if err != nil {
			t.Fatal(err)
		}
		defer r.close()
		first, err := r.exchangeAt(r.index.order[0])
		if err != nil || first.ID == original || first.ID == "0" || first.Comment != "saved" || !first.ReadOnly || first.CanReplay ||
			first.Request.Headers.Get("Body") != "ordinary header" || string(first.Sent.Body) != "hi" || string(first.Delivered.Body) != "y" {
			t.Fatal("lost original or message versions", err, first.Summary)
		}
		original = first.ID
		if _, ok := e.rows[first.ID]; ok {
			t.Fatal("oldest entry still in memory")
		}
		if child, err := r.exchangeAt(r.index.order[1]); err != nil || child.Parent != first.ID {
			t.Fatal("broken parent relationship", err, child.Parent, first.ID)
		}
		checkPattern(t, r.recordStore, first, "req", first.Request, size, 1)
		checkPattern(t, r.recordStore, first, "res", first.Response, size-3, 37)
		if large > 1 {
			last, err := r.exchangeAt(r.index.order[large])
			if err != nil {
				t.Fatal(err)
			}
			checkPattern(t, r.recordStore, last, "res", last.Response, size-3, byte(large+36))
		}
		if pass == 0 {
			path = exportDocument(t, cold, root, session, "json")
		}
	}
}

func streamedHARFixture(t *testing.T) (string, int, int, string) {
	t.Helper()
	size, count := 13<<20+7, 1
	if os.Getenv("AXIOM_LARGE_SESSION") == "full" {
		size, count = maxStoredBody, 5
	}
	text := strings.Repeat("a", bodyLimit-1) + "🐝" + strings.Repeat("line\n汉字\\\" <&> ", 10000)
	path := filepath.Join(t.TempDir(), "one.har")
	f, err := os.Create(path)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	quoted, _ := json.Marshal(text)
	fmt.Fprint(f, `{"log":{"entries":[`)
	for i := range count {
		if i > 0 {
			fmt.Fprint(f, ",")
		}
		fmt.Fprintf(f, `{"startedDateTime":"2026-01-01T00:00:00Z","request":{"url":"https://example.test","method":"POST","postData":{"text":%s}},"response":{"status":200,"content":{"text":"`, quoted)
		writeEncodedPattern(t, f, byte(99+i), size)
		fmt.Fprint(f, `","encoding":"base64"}}}`)
	}
	fmt.Fprint(f, `],"version":"1.2"}}`)
	closeDocument(t, f, harLimit)
	return path, count, size, text
}

func TestStreamedHARTextAndBinary(t *testing.T) {
	path, count, size, text := streamedHARFixture(t)
	for pass := 0; pass < 2; pass++ {
		e, root := newEngine(), t.TempDir()
		p, session := importDocument(t, e, root, path, "har")
		t.Logf("pass %d: %d rows, %d bytes, cached %d (%d bytes)", pass, p.Count, p.Bytes, p.Cached, e.used)
		if p.Count != count || p.Partial != 0 || p.Bytes <= 16<<20 {
			t.Fatal(p)
		}
		s, _ := openStore(root, session)
		x := e.rows[e.order[0]]
		if !x.Response.Decoded || len(x.Request.Body) != bodyLimit {
			t.Fatal("wrong HAR retention")
		}
		checkPattern(t, s, x, "res", x.Response, size, 99)
		var out bytes.Buffer
		if _, err := s.readBody(x.ID, "req", x.Request, 0, maxStoredBody, &out); err != nil || out.String() != text {
			t.Fatal("lost escaped text", err)
		}
		if pass == 0 {
			path = exportDocument(t, e, root, session, "har")
		}
	}
}

// Feed the closing token only once the first row and its suffix have
// actually reached the private recording. A late error must remove both.
type inspectEnd func() error

func (check inspectEnd) Read([]byte) (int, error) { return 0, check() }

func TestStreamedImportRollbackAfterLastRow(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	old := e.record(flow{Protocol: "TCP"}, uid())
	e.put(old)
	before := e.rev
	raw := encodeSession(t, archiveData{Version: 1, Rows: []Exchange{{
		Summary:  Summary{ID: "a", Session: "s", Protocol: "HTTP", At: 1},
		Response: &Message{Body: bytes.Repeat([]byte{'x'}, 2*bodyLimit+1)},
	}}})
	p, err := e.testImport(root, "json", raw, nil)
	if err != nil {
		t.Fatal(err)
	}
	// A provider can report a read failure after the last complete JSON
	// token. Matching bytes without a clean EOF must not publish a session.
	interrupted := io.MultiReader(bytes.NewReader(raw), iotest.ErrReader(io.ErrClosedPipe))
	if _, err := e.importSession(root, "json", interrupted, &p.importConfirmation, nil); err == nil {
		t.Fatal("committed an interrupted stream")
	}
	prefix := raw[:len(raw)-2]
	for _, last := range []string{`]} `, `],"Version":1}`, `],"Moments":[{}]}`, `,{"Session":"s","ID":"a","Protocol":"TCP"}]}`, `]`, `]}{}`} {
		checked := false
		input := io.MultiReader(bytes.NewReader(prefix), strings.NewReader(last[:1]), inspectEnd(func() error {
			checked = true
			files, err := filepath.Glob(filepath.Join(root, ".import-*", "*"))
			if err != nil || len(files) != 2 {
				t.Fatal("expected private traffic and suffix", files, err)
			}
			for _, file := range files {
				if stat, err := os.Stat(file); err != nil || stat.Size() == 0 {
					t.Fatal("row was not written incrementally", err)
				}
			}
			if list := diskCall(t, e, command{Op: "recordList", Path: root})["Items"].([]recordingStatus); len(list) != 0 {
				t.Fatal("visible before validation")
			}
			return io.EOF
		}), strings.NewReader(last[1:]))
		if _, err := e.importSession(root, "json", input, &p.importConfirmation, nil); err == nil || !checked {
			t.Fatal("late change accepted or no streaming write", last, err)
		}
		if entries, err := os.ReadDir(root); err != nil || len(entries) != 0 || e.rev != before || len(e.rows) != 1 || e.order[0] != old.ID {
			t.Fatal("failed import changed history or cache", entries, err)
		}
	}
}

func TestStreamedHARInvalidBase64DropsOnlyTheDamagedSide(t *testing.T) {
	var file bytes.Buffer
	file.WriteString(`{"log":{"version":"1.2","entries":[{"startedDateTime":"2026-01-01T00:00:00Z","request":{"url":"https://example.test","method":"POST","postData":{"text":"ok"}},"response":{"status":200,"content":{"text":"`)
	writeEncodedPattern(t, &file, 47, 3*bodyLimit)
	file.WriteString(`!","encoding":"base64"}}}]}}`)
	e, root := newEngine(), t.TempDir()
	p := commitImport(t, e, root, "har", file.Bytes())
	x := e.workingArchive(p.Session).Rows[0]
	if p.Partial != 1 || !x.Response.Partial || len(x.Response.Body) != 0 || string(x.Request.Body) != "ok" {
		t.Fatal("invalid HAR content did not stay isolated", p)
	}
	s, _ := openStore(root, p.Session)
	if tails, err := filepath.Glob(filepath.Join(s.dir, "*.res")); err != nil || len(tails) != 0 {
		t.Fatal("left a corrupt suffix behind", tails, err)
	}
	meta, err := s.metadata()
	info, statErr := os.Stat(filepath.Join(s.dir, "traffic"))
	if err != nil || statErr != nil || meta.Bytes != info.Size() {
		t.Fatal("incorrect recording size after discarding a suffix", err, statErr)
	}
}

func TestStreamedImportBudgetsAndWaitingRequests(t *testing.T) {
	e, root := newEngine(), t.TempDir()
	// Each of the imports below is larger than the full memory budget.
	// A pinned row must stay resident, without preventing the import.
	pinned := e.record(flow{Protocol: "TCP"}, uid())
	pinned.Ticket = uid()
	e.put(pinned)
	for range rowLimit - 1 {
		e.put(e.record(flow{Protocol: "TCP"}, uid()))
	}
	for _, size := range []int{0, bodyLimit} {
		count := min(rowLimit, byteLimit/(size+2)) + 1
		payload := bytes.Repeat([]byte("a"), size)
		f, err := os.CreateTemp(t.TempDir(), "*.axcap")
		if err != nil {
			t.Fatal(err)
		}
		defer f.Close()
		fmt.Fprint(f, `{"Version":1,"Rows":[`)
		enc := json.NewEncoder(f)
		for i := range count {
			if i > 0 {
				fmt.Fprint(f, ",")
			}
			x := Exchange{Summary: Summary{ID: fmt.Sprint(i), Session: "s", Protocol: "TCP", At: int64(i + 1), Path: "/x"},
				Response: &Message{Size: int64(size), Body: payload}}
			if err := enc.Encode(x); err != nil {
				t.Fatal(err)
			}
		}
		fmt.Fprint(f, "]}")
		end, err := f.Seek(0, io.SeekCurrent)
		if err != nil {
			t.Fatal(err)
		}
		p, err := e.importSession(root, "json", io.NewSectionReader(f, 0, end), nil, nil)
		if err != nil {
			t.Fatal(err)
		}
		r, err := e.importSession(root, "json", io.NewSectionReader(f, 0, end), &p.importConfirmation, nil)
		if err != nil {
			t.Fatal(err)
		}
		want := min(rowLimit-1, byteLimit/(size+2))
		if r.Cached != want || r.Count != count || len(e.workingArchive(r.Session).Rows) != want ||
			e.rows[pinned.ID].Ticket != pinned.Ticket || len(e.rows) > rowLimit || e.used > byteLimit {
			t.Fatal("wrong working set", r.Count, r.Cached, want, len(e.rows), e.used)
		}
		if page := diskCall(t, e, command{Op: "recordPage", Path: root, Session: r.Session, Rev: int64(count - 1)}); page["Count"] != count ||
			page["Rows"].([]diskIndex)[0].At != 1 {
			t.Fatal("older records must remain pageable")
		}
	}
}

func TestArchiveReaderBoundaries(t *testing.T) {
	const prefix = `{"Version":1,"Rows":[{"ID":"one","Session":"s","Protocol":"TCP","Request":{"Body":"`
	const end = `"}}]}`
	root := t.TempDir()
	e := newEngine()
	for _, invalid := range []string{
		prefix + "YQ" + end, prefix + "A" + end, prefix + "YQ==YQ==" + end,
		prefix + "YQ==\n" + end, prefix + "YQ==" + string([]byte{0xff}) + end,
		prefix + `YQ==","b\u006fdy":"Yg==` + end,
		prefix + `YQ=="},"request":{"Body":"Yg==` + end,
		prefix + `YQ=="},"requeſt":{"Body":"Yg==` + end,
		prefix + strings.Repeat("A", 1020) + "YQ==YQ==" + end,
		prefix + `YQ==` + end + `{}`, prefix + `YQ==` + end[:len(end)-1] + `,"rOws":[]}`,
	} {
		if _, err := e.testImport(root, "json", []byte(invalid), nil); err == nil {
			t.Errorf("accepted malformed input starting %.96q", invalid)
		}
	}
	valid := prefix + `YQ\u003d\u003d` + end
	r := commitImport(t, e, root, "json", []byte(valid))
	if got := e.workingArchive(r.Session).Rows[0].Request.Body; string(got) != "a" {
		t.Fatal("escaped Base64 lost", got)
	}
}

func TestStreamedSingleByteReads(t *testing.T) {
	const har = `{"log":{"version":"1.2","entries":[{"startedDateTime":"2026-01-01T00:00:00Z","request":{"url":"https://example.test","method":"POST","postData":{"text":"汉\u4e2d\ud83d\udc1d🐝\t\n\/\"\\"}}}]}}`
	e, root := newEngine(), t.TempDir()
	input := func() io.Reader { return iotest.OneByteReader(strings.NewReader(har)) }
	p, err := e.importSession(root, "har", input(), nil, nil)
	if err != nil || p.input != fileDigest([]byte(har)) {
		t.Fatal(err, p)
	}
	r, err := e.importSession(root, "har", input(), &p.importConfirmation, nil)
	if err != nil {
		t.Fatal(err)
	}
	if got := string(e.workingArchive(r.Session).Rows[0].Request.Body); got != "汉中🐝🐝\t\n/\"\\" {
		t.Fatalf("split escape changed to %q", got)
	}
}

func TestImportRejectsOversizedDocuments(t *testing.T) {
	root := t.TempDir()
	for format, limit := range map[string]int{"har": 512 << 20, "json": 8 << 30, "http": 1 << 20} {
		path := filepath.Join(root, "oversize."+format)
		if err := os.WriteFile(path, nil, 0600); err != nil {
			t.Fatal(err)
		}
		// A sparse file exercises the FD size check without allocating GiB.
		if err := os.Truncate(path, int64(limit)+1); err != nil {
			t.Fatal(err)
		}
		fd, err := syscall.Open(path, syscall.O_RDONLY, 0)
		if err != nil {
			t.Fatal(err)
		}
		_, err = newEngine().localImport(command{Op: "sessionImportPreview", Path: root, Action: format, FD: fd})
		if err == nil || err.Error() != importSizeError(limit).Error() || syscall.Fstat(fd, &syscall.Stat_t{}) != syscall.EBADF {
			t.Fatal("expected file limit and descriptor cleanup", format, err)
		}
	}
}

func TestArchiveRowAndBodyLimits(t *testing.T) {
	in := newArchiveInput(strings.NewReader("[" + strings.Repeat("0,", maxFrames) + "0]"))
	seen := 0
	err := in.fields('[', func(string) error {
		seen++
		in.raw = in.raw[:0]
		return in.value(&in.raw)
	})
	if err == nil || seen != maxFrames {
		t.Fatal("did not stop at the record budget", seen, err)
	}
	chunk := make([]byte, tailChunk)
	var parts []io.Reader
	for range maxStoredBody / tailChunk {
		parts = append(parts, bytes.NewReader(chunk))
	}
	parts = append(parts, strings.NewReader("x"))
	b := newSessionImport(t.TempDir())
	if _, err := b.readBody(uid(), "req", io.MultiReader(parts...)); err == nil || !strings.Contains(err.Error(), "64 MiB") {
		t.Fatal("accepted oversize side", err)
	}
}

func TestImportedPartialBodyPreservesFlag(t *testing.T) {
	payload := bytes.Repeat([]byte("x"), bodyLimit+1)
	raw := encodeSession(t, archiveData{Version: 1, Rows: []Exchange{{
		Summary: Summary{ID: "one", Session: "s", Protocol: "HTTPS", State: "已完成", Method: "POST", At: 1},
		Request: &Message{Method: "POST", URL: "https://example.test/", Body: payload, Size: int64(len(payload)), Partial: true},
	}}})
	e, root := newEngine(), t.TempDir()
	p := commitImport(t, e, root, "json", raw)
	for _, format := range []string{"har", "json"} {
		data, preview := exportFixture(t, e, root, exportRequest{Session: p.Session, Format: format, Bodies: true})
		cold, second := newEngine(), t.TempDir()
		r := commitImport(t, cold, second, format, data)
		x := cold.workingArchive(r.Session).Rows[0]
		if p.Partial != 1 || r.Partial != 1 || preview.Partial != 1 || !x.Request.Partial {
			t.Fatal("lost the producer's partial flag", format, p.Partial, preview.Partial, r.Partial)
		}
		s, _ := openStore(second, r.Session)
		var out bytes.Buffer
		if _, err := s.readBody(x.ID, "req", x.Request, 0, maxStoredBody, &out); err != nil || !bytes.Equal(payload, out.Bytes()) {
			t.Fatal("lost available bytes", format, err)
		}
	}
}

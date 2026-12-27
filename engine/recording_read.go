package main

import (
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"errors"
	"hash/crc32"
	"io"
	"os"
	"path/filepath"
	"runtime/metrics"
	"slices"
	"strconv"
	"strings"
)

// A page scans only fixed-size headers first. A random ID may have an early
// streaming snapshot and a final row. Keep the latest complete frame, in first
// observation order. A torn final write never hides earlier complete rows.
type recordFrame struct {
	header         [frameHeader]byte
	offset         int64
	index, payload int
}

func readFrame(f *os.File, off int64) (recordFrame, error) {
	h := recordFrame{offset: off}
	if off < 0 {
		return h, errRecording
	}
	if _, err := f.ReadAt(h.header[:], off); err != nil {
		return h, err
	}
	h.index = int(binary.BigEndian.Uint32(h.header[24:]))
	h.payload = int(binary.BigEndian.Uint32(h.header[28:]))
	if !recordID.Match(h.header[:24]) || h.index <= 0 || h.index > 65536 || h.payload <= 0 || h.payload > maxFrame {
		return h, errRecording
	}
	return h, nil
}

func readFramePart(f *os.File, h recordFrame, summary bool) ([]byte, error) {
	sum, n, start := binary.BigEndian.Uint32(h.header[32:]), h.index, h.offset+frameHeader
	if !summary {
		sum, n, start = binary.BigEndian.Uint32(h.header[36:]), h.payload, start+int64(h.index)
	}
	b := make([]byte, n)
	if _, err := f.ReadAt(b, start); err != nil || crc32.ChecksumIEEE(b) != sum {
		return nil, errRecording
	}
	return b, nil
}

func (s recordStore) readPart(f *os.File, h recordFrame, summary bool, out any) error {
	b, err := readFramePart(f, h, summary)
	if err != nil || json.Unmarshal(b, out) != nil {
		return errRecording
	}
	return nil
}

// Immutable once built. IDs resolve directly to the latest version, while
// order retains first observation order for paging and whole-session exports.
type frameIndex struct {
	order   []int64
	byID    map[string]int
	frames  int
	size    int64
	partial bool
	version string
}

func offsets(f *os.File) (frameIndex, error) {
	stat, err := f.Stat()
	if err != nil {
		return frameIndex{}, err
	}
	return scanFrames(context.Background(), f, stat)
}

func scanFrames(ctx context.Context, f *os.File, stat os.FileInfo) (frameIndex, error) {
	size := stat.Size()
	index := frameIndex{byID: make(map[string]int), size: size}
	// The header also covers both payload CRCs. Rebuilding this index after
	// visiting another file must yield the same version for unchanged data.
	headers := sha256.New()
	for pos := int64(0); pos < size; {
		if err := ctx.Err(); err != nil {
			return frameIndex{}, err
		}
		h, err := readFrame(f, pos)
		if index.frames >= maxFrames || err != nil || pos+int64(frameHeader+h.index+h.payload) > size {
			index.partial = true
			break
		}
		headers.Write(h.header[:])
		id := string(h.header[:24])
		if i, ok := index.byID[id]; ok {
			index.order[i] = pos
		} else {
			index.byID[id] = len(index.order)
			index.order = append(index.order, pos)
		}
		index.frames++
		pos += int64(frameHeader + h.index + h.payload)
	}
	index.version = readDigest(size, stat.ModTime().UnixNano(), headers.Sum(nil))
	return index, nil
}

func (index frameIndex) locate(id string) (int64, error) {
	i, ok := index.byID[id]
	if !ok {
		return 0, errors.New("这条记录未能保存到本机")
	}
	return index.order[i], nil
}

func (i diskIndex) matches(filter, term string) bool {
	switch filter {
	case "replay":
		if !i.Replay {
			return false
		}
	case "issues":
		if i.Issues == 0 {
			return false
		}
	case "large":
		if !i.Large {
			return false
		}
	case "marked":
		if !i.Marked {
			return false
		}
	case "errors":
		if i.Code < 400 && !strings.Contains(i.State, "失败") && !strings.Contains(i.State, "中断") {
			return false
		}
	case "http":
		if i.Method == "" {
			return false
		}
	}
	if term == "" {
		return true
	}
	for _, s := range []string{i.App, i.Host, i.IP, i.Method, i.Path, i.Protocol, i.State, strconv.Itoa(i.Code)} {
		if strings.Contains(strings.ToLower(s), term) {
			return true
		}
	}
	return false
}

const (
	recordingPageSize  = 80
	interruptedCapture = "上次未正常停止，已保留完整写入的记录"
)

func (s recordStore) readIndex(f *os.File, pos int64) (diskIndex, error) {
	h, err := readFrame(f, pos)
	var i diskIndex
	if err != nil || s.readPart(f, h, true, &i) != nil || i.ID != string(h.header[:24]) || i.Offset != pos {
		return diskIndex{}, errRecording
	}
	return i, nil
}

// Search closed sessions without loading them into the working set. The
// compact index omits comments and query strings, so inspect those on demand.
func (s recordStore) matches(f *os.File, term string) (bool, error) {
	term = strings.ToLower(strings.TrimSpace(term))
	index, err := offsets(f)
	if err != nil {
		return false, err
	}
	for _, pos := range index.order {
		i, err := s.readIndex(f, pos)
		if err != nil {
			continue
		}
		if i.matches("", term) {
			return true, nil
		}
		if i.Marked || i.LongPath {
			x, err := s.exchange(f, pos)
			if err == nil && (strings.Contains(strings.ToLower(x.Comment), term) || strings.Contains(strings.ToLower(x.Path), term)) {
				return true, nil
			}
		}
	}
	return false, nil
}

type recordingPage struct {
	rows           []diskIndex
	moments        []moment
	count, matches int
	partial        bool
}

func (s recordStore) page(f *os.File, cmd command, cache *recordIndexCache) (*recordingPage, error) {
	if cmd.Rev < 0 || cmd.Rev > maxFrames || len(cmd.Token) > 1024 || len(cmd.Action) > 16 {
		return nil, errRecording
	}
	// Preserve the single legacy page worker without serializing the new
	// bounded reads, detail lookups or archive writes behind its full scan.
	cache.legacyPages.Lock()
	defer cache.legacyPages.Unlock()
	index, err := cache.snapshot(f)
	if err != nil {
		return nil, err
	}
	count, partial := len(index.order), index.partial
	var matches []uint32
	term := strings.ToLower(strings.TrimSpace(cmd.Token))
	if cmd.Action != "" || term != "" || cmd.Since != 0 || cmd.Until != 0 {
		// The legacy Android index filter remains independent of exact
		// status queries, but shares the same bounded position cache.
		key := readDigest("recordPage", s.dir, index.version, cmd.Action, term, cmd.Since, cmd.Until)
		scan := cache.historyScan(key, count, false, false)
		scan.mu.Lock()
		if scan.scanned == 0 {
			for n, pos := range index.order {
				i, err := s.readIndex(f, pos)
				if err != nil {
					scan.unreadable++
					continue
				}
				if !i.matches(cmd.Action, term) || cmd.Since > 0 && i.At < cmd.Since || cmd.Until > 0 && i.At >= cmd.Until {
					continue
				}
				scan.hits = append(scan.hits, uint32(n))
			}
			scan.scanned = count
		}
		matches, count = scan.hits, len(scan.hits)
		partial = partial || scan.unreadable != 0
		scan.mu.Unlock()
	}
	rows := make([]diskIndex, 0, recordingPageSize)
	start := min(int(cmd.Rev), count)
	for n := start; n < min(count, start+recordingPageSize); n++ {
		slot := count - 1 - n
		if matches != nil {
			slot = int(matches[slot])
		}
		pos := index.order[slot]
		i, err := s.readIndex(f, pos)
		if err != nil {
			partial = true
			continue
		}
		rows = append(rows, i)
	}
	meta, err := s.metadata()
	if err != nil && len(rows) == 0 {
		// Require at least one readable row when metadata is absent. Keep a
		// recovered file searchable when only its metadata was lost.
		if !slices.ContainsFunc(index.order, func(pos int64) bool {
			_, check := s.readIndex(f, pos)
			return check == nil
		}) {
			return nil, errRecording
		}
	}
	return &recordingPage{rows: rows, moments: meta.Moments, count: len(index.order), matches: count, partial: partial || err != nil}, nil
}

// Suffix chunks are stored separately so reading or saving a large body
// never allocates the entire transfer on either side of JNI.
func (s recordStore) readBody(id, side string, m *Message, offset int, limit int, w io.Writer) (int, error) {
	return s.readBodyAt(id, side, m, offset, limit, w, -1)
}

func (s recordStore) readBodyAt(id, side string, m *Message, offset, limit int, w io.Writer, pinned int64) (int, error) {
	if m == nil || offset < 0 || offset > maxStoredBody || limit < 0 || limit > maxStoredBody || len(m.Body) > bodyLimit {
		return 0, errRecording
	}
	total := 0
	chunk := func(data []byte) error {
		start := min(max(0, offset-total), len(data))
		end := min(max(0, offset+limit-total), len(data))
		total += len(data)
		if w != nil && end > start {
			_, err := w.Write(data[start:end])
			return err
		}
		return nil
	}
	if err := chunk(m.Body); err != nil {
		return 0, err
	}
	if len(m.Body) < bodyLimit || m.Size <= bodyLimit || pinned == 0 {
		return total, nil
	}
	name := id + "." + side
	if !validSideName(name) {
		return 0, errRecording
	}
	f, err := os.Open(filepath.Join(s.dir, name))
	if os.IsNotExist(err) && pinned < 0 {
		return total, nil
	}
	if err != nil {
		return 0, err
	}
	defer f.Close()
	// Suffix blocks have a fixed stride except the last. For a page seek
	// directly to the first overlapping block, reading at most two. A
	// detail integrity check or export verifies every block from the start.
	stat, err := f.Stat()
	if err != nil {
		return total, err
	}
	overhead := int64(chunkHeader)
	stride := int64(tailChunk) + overhead
	sizeOnDisk := stat.Size()
	if pinned > 0 {
		if sizeOnDisk < pinned {
			return total, errRecording
		}
		sizeOnDisk = pinned
	}
	blocks := (sizeOnDisk + stride - 1) / stride
	if sizeOnDisk <= 0 || sizeOnDisk > stride*((maxStoredBody-bodyLimit)/tailChunk) || sizeOnDisk-(blocks-1)*stride <= overhead {
		return total, errRecording
	}
	retained := min(int64(total)+sizeOnDisk-blocks*overhead, m.Size)
	page := w != nil && limit <= bodyLimit
	var pos int64
	if page {
		if offset+limit <= total || int64(offset) >= retained {
			return int(retained), nil
		}
		first := max(0, offset-total) / tailChunk
		pos = int64(first) * stride
		total += first * tailChunk
		if pos != 0 {
			if _, err = f.Seek(pos, io.SeekStart); err != nil {
				return total, err
			}
		}
	}
	buf := make([]byte, tailChunk)
	for pos < sizeOnDisk && int64(total) < retained {
		var header [chunkHeader]byte
		if _, err := io.ReadFull(f, header[:]); err != nil {
			return total, errRecording
		}
		size := int(binary.BigEndian.Uint32(header[:]))
		if size <= 0 || size > len(buf) || int64(size)+overhead != min(stride, sizeOnDisk-pos) {
			return total, errRecording
		}
		data := buf[:size]
		if _, err := io.ReadFull(f, data); err != nil || crc32.ChecksumIEEE(data) != binary.BigEndian.Uint32(header[4:]) || total+len(data) > maxStoredBody {
			return total, errRecording
		}
		if err = chunk(data[:min(int64(len(data)), m.Size-int64(total))]); err != nil {
			return total, err
		}
		pos += int64(chunkHeader + size)
		if page && total >= offset+limit {
			return int(retained), nil
		}
	}
	return total, nil
}

func (s recordStore) read(cmd command, export io.Writer, cache *recordIndexCache) (any, error) {
	f, err := os.Open(filepath.Join(s.dir, "traffic"))
	if err != nil {
		return nil, errRecording
	}
	defer f.Close()
	if cmd.Op == "recordPage" {
		if cmd.Action == "repeater" {
			return s.repeaterPage(f, cmd, cache)
		}
		page, err := s.page(f, cmd, cache)
		if err != nil {
			return nil, err
		}
		return map[string]any{"Rows": page.rows, "Moments": page.moments, "Count": page.count, "Matches": page.matches,
			"Partial": page.partial, "PageSize": recordingPageSize}, nil
	}
	if cmd.Op == "recordMatch" {
		match, err := s.matches(f, cmd.Token)
		return map[string]bool{"Match": match}, err
	}
	if cmd.Op == "recordBodyInfo" || cmd.Op == "recordDetail" && cmd.Rev == -1 {
		index, err := cache.snapshot(f)
		if err != nil {
			return nil, err
		}
		cmd.Rev, err = index.locate(cmd.ID)
		if err != nil {
			return nil, err
		}
	}
	x, err := s.exchange(f, cmd.Rev)
	if err != nil || x.ID != cmd.ID {
		return nil, errRecording
	}
	if cmd.Op == "recordDetail" || cmd.Op == "recordBodyInfo" {
		sizes := make(map[string]int)
		invalid := false
		for side, m := range map[string]*Message{"req": x.Request, "res": x.Response} {
			if m != nil {
				n, err := s.readBody(x.ID, side, m, 0, 0, nil)
				if err != nil {
					invalid = true
					n = len(m.Body)
				}
				sizes[side] = n
			}
		}
		result := map[string]any{"Offset": cmd.Rev, "Stored": sizes, "Damaged": invalid}
		if cmd.Op == "recordDetail" {
			result["Row"] = x.localDetail(cmd.Action)
		}
		return result, nil
	}
	m := x.Request
	if cmd.Action == "res" {
		m = x.Response
	} else if cmd.Action != "req" {
		return nil, errRecording
	}
	if export != nil {
		n, err := s.readBody(x.ID, cmd.Action, m, 0, maxStoredBody, export)
		return map[string]int{"Bytes": n}, err
	}
	var buf strings.Builder
	n, err := s.readBody(x.ID, cmd.Action, m, cmd.Offset, bodyLimit, &buf)
	return map[string]any{"Bytes": n, "Data": []byte(buf.String())}, err
}

// Local diagnostics only. Peak includes work in the writer, even if a
// sampling interval misses the burst. Count only channel/budget refusals,
// not disk failures or working-set evictions.
type recorderDiagnostics struct {
	recordingStatus
	PendingBytes, PeakPendingBytes, QueueRefused int64
	GoGCCycles                                   uint64
}

func (r *recorder) diagnostics() recorderDiagnostics {
	gc := []metrics.Sample{{Name: "/gc/cycles/total:gc-cycles"}}
	metrics.Read(gc)
	r.mu.Lock()
	defer r.mu.Unlock()
	return recorderDiagnostics{r.state(), r.pending.Load(), r.peakBytes, r.refused, gc[0].Value.Uint64()}
}

func (e *Engine) recordCommand(cmd command) (any, error) {
	if cmd.Op == "recordStatus" {
		e.mu.Lock()
		r := e.lastRecorder
		e.mu.Unlock()
		if r == nil {
			return nil, nil
		}
		return r.diagnostics(), nil
	}
	var out io.Writer
	if cmd.Op == "recordExport" {
		if cmd.FD <= 0 {
			return nil, errors.New("请选择导出文件")
		}
		target := os.NewFile(uintptr(cmd.FD), "body")
		defer target.Close()
		out = target
	}
	if !filepath.IsAbs(cmd.Path) {
		return nil, errRecording
	}
	e.mu.Lock()
	busy := make(map[string]recordingStatus)
	for id, r := range e.recordings {
		busy[id] = r.state()
	}
	e.mu.Unlock()
	if cmd.Op == "recordList" {
		e.history.publish.Lock()
		dirs, err := os.ReadDir(cmd.Path)
		e.history.publish.Unlock()
		if err != nil && !os.IsNotExist(err) {
			return nil, err
		}
		items := []recordingStatus{}
		for _, dir := range dirs {
			id := dir.Name()
			if !recordID.MatchString(id) || !dir.IsDir() {
				continue
			}
			m, active := busy[id]
			m.Active = active
			if !active {
				s, err := openStore(cmd.Path, id)
				if err == nil {
					m, err = s.metadata()
				}
				if err != nil {
					m = recordingStatus{ID: id, Issue: errRecording.Error()}
				}
				if m.Ended == 0 {
					if m.Issue == "" {
						m.Issue = interruptedCapture
					}
					if f, err := os.Open(filepath.Join(s.dir, "traffic")); err == nil {
						index, _ := offsets(f)
						order := index.order
						m.Count = len(order)
						if m.Started == 0 && len(order) > 0 {
							if i, err := s.readIndex(f, order[0]); err == nil {
								m.Started, m.App = i.At, i.App
							}
						}
						f.Close()
					}
				}
			}
			if m.untouchedSample() {
				continue
			}
			m.Moments = nil
			items = append(items, m)
		}
		slices.SortFunc(items, func(a, b recordingStatus) int { return cmp.Compare(b.Started, a.Started) })
		return map[string]any{"Items": items}, nil
	}
	if !recordID.MatchString(cmd.Session) {
		return nil, errRecording
	}
	if _, active := busy[cmd.Session]; active {
		return nil, errors.New("正在保存抓包记录，请稍后打开")
	}
	// A failed update must not prevent reading older rows.
	_ = e.waitChanges(cmd.Session)
	s, err := openStore(cmd.Path, cmd.Session)
	if err != nil {
		return nil, err
	}
	if cmd.Op == "recordOpen" {
		e.history.publish.Lock()
		defer e.history.publish.Unlock()
		return e.openHistory(s)
	}
	return s.read(cmd, out, &e.recordingIndex)
}

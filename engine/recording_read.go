package main

import (
	"cmp"
	"crypto/sha256"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
)

// A page scans only fixed-size headers first. A random ID may have an early
// streaming snapshot and a final row. Keep the latest complete frame, in first
// observation order. A torn final write never hides earlier authenticated rows.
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
	if !recordID.Match(h.header[:24]) || h.index <= 28 || h.index > 65536+28 || h.payload <= 28 || h.payload > maxFrame+28 {
		return h, errRecording
	}
	return h, nil
}

func (s recordStore) readPart(f *os.File, h recordFrame, summary bool, out any) error {
	name, n, start := "index", h.index, h.offset+frameHeader
	if !summary {
		name, n, start = "row", h.payload, start+int64(h.index)
	}
	b := make([]byte, n)
	if _, err := f.ReadAt(b, start); err != nil {
		return errRecording
	}
	data, err := s.aead.Open(b[:0], nil, b, frameAAD(name, h.offset, h.header[:]))
	if err != nil || json.Unmarshal(data, out) != nil {
		return errRecording
	}
	return nil
}

func offsets(f *os.File) ([]int64, bool, error) {
	stat, err := f.Stat()
	if err != nil {
		return nil, false, err
	}
	pos := int64(0)
	index := make(map[string]int)
	var order []int64
	for n := 0; pos < stat.Size(); n++ {
		if n >= maxFrames {
			return order, true, nil
		}
		h, err := readFrame(f, pos)
		if err != nil || pos+int64(frameHeader+h.index+h.payload) > stat.Size() {
			return order, true, nil
		}
		id := string(h.header[:24])
		if i, ok := index[id]; ok {
			order[i] = pos
		} else {
			index[id] = len(order)
			order = append(order, pos)
		}
		pos += int64(frameHeader + h.index + h.payload)
	}
	return order, false, nil
}

func (i diskIndex) matches(filter, term string) bool {
	switch filter {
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
	for _, s := range []string{i.App, i.Host, i.Method, i.Path, i.Protocol, i.State, strconv.Itoa(i.Code)} {
		if strings.Contains(strings.ToLower(s), term) {
			return true
		}
	}
	return false
}

const recordingPageSize = 80

// Retain offsets only, for one closed recording and one query. No decrypted
// records or search text are retained. This lock is independent from capture,
// worker and plugin locks. Each returned row is still authenticated anew.
type recordIndexCache struct {
	mu               sync.Mutex
	file             os.FileInfo
	order, matches   []int64
	filter           [32]byte
	partial, skipped bool
}

func (s recordStore) readIndex(f *os.File, pos int64) (diskIndex, error) {
	h, err := readFrame(f, pos)
	var i diskIndex
	if err != nil || s.readPart(f, h, true, &i) != nil || i.ID != string(h.header[:24]) || i.Offset != pos {
		return diskIndex{}, errRecording
	}
	return i, nil
}

func (s recordStore) page(f *os.File, cmd command, cache *recordIndexCache) (any, error) {
	if cmd.Rev < 0 || cmd.Rev > maxFrames || len(cmd.Token) > 1024 || len(cmd.Action) > 16 {
		return nil, errRecording
	}
	cache.mu.Lock()
	defer cache.mu.Unlock()
	stat, err := f.Stat()
	if err != nil {
		return nil, err
	}
	if cache.file == nil || !os.SameFile(stat, cache.file) || stat.Size() != cache.file.Size() || !stat.ModTime().Equal(cache.file.ModTime()) {
		order, partial, err := offsets(f)
		if err != nil {
			return nil, err
		}
		slices.Reverse(order)
		cache.file, cache.order, cache.partial = stat, order, partial
		cache.matches = nil
	}
	order, partial := cache.order, cache.partial
	term := strings.ToLower(strings.TrimSpace(cmd.Token))
	if cmd.Action != "" || term != "" || cmd.Since != 0 || cmd.Until != 0 {
		filter, _ := json.Marshal([]any{cmd.Action, term, cmd.Since, cmd.Until})
		digest := sha256.Sum256(append(filter, cmd.Data...))
		if cache.matches == nil || cache.filter != digest {
			matched := make([]int64, 0, len(order))
			skipped := false
			for _, pos := range order {
				i, err := s.readIndex(f, pos)
				if err != nil {
					skipped = true
					continue
				}
				if !i.matches(cmd.Action, term) || cmd.Since > 0 && i.At < cmd.Since || cmd.Until > 0 && i.At >= cmd.Until {
					continue
				}
				matched = append(matched, pos)
			}
			cache.matches, cache.filter, cache.skipped = matched, digest, skipped
		}
		order = cache.matches
		partial = partial || cache.skipped
	}
	rows := make([]diskIndex, 0, recordingPageSize)
	start := min(int(cmd.Rev), len(order))
	for _, pos := range order[start:min(len(order), start+recordingPageSize)] {
		i, err := s.readIndex(f, pos)
		if err != nil {
			partial = true
			continue
		}
		rows = append(rows, i)
	}
	meta, err := s.metadata()
	if err != nil && len(rows) == 0 {
		// Even a page with no matches must authenticate something. Keep a
		// recovered file searchable when only its metadata was lost.
		if !slices.ContainsFunc(cache.order, func(pos int64) bool {
			_, check := s.readIndex(f, pos)
			return check == nil
		}) {
			return nil, errRecording
		}
	}
	return map[string]any{"Rows": rows, "Moments": meta.Moments, "Count": len(cache.order), "Matches": len(order), "Partial": partial || err != nil, "PageSize": recordingPageSize}, nil
}

// Suffix chunks are separate AEAD frames so reading or saving a large body
// never allocates the entire transfer on either side of JNI.
func (s recordStore) readBody(id, side string, m *Message, offset int, limit int, w io.Writer) (int, error) {
	if m == nil || offset < 0 || offset > 8192<<10 || limit < 0 || limit > 8192<<10 || len(m.Body) > bodyLimit {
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
	if len(m.Body) < bodyLimit || m.Size <= bodyLimit {
		return total, nil
	}
	name := id + "." + side
	if !validSideName(name) {
		return 0, errRecording
	}
	f, err := os.Open(filepath.Join(s.dir, name))
	if os.IsNotExist(err) {
		return total, nil
	}
	if err != nil {
		return 0, err
	}
	defer f.Close()
	// Suffix blocks have a fixed stride except the last. For a page seek
	// directly to the first overlapping block, decrypting at most two. A
	// detail integrity check or export verifies every block from the start.
	stat, err := f.Stat()
	if err != nil {
		return total, err
	}
	overhead := int64(4 + s.aead.Overhead())
	stride := int64(tailChunk) + overhead
	sizeOnDisk := stat.Size()
	blocks := (sizeOnDisk + stride - 1) / stride
	if sizeOnDisk <= 0 || sizeOnDisk > stride*((8192<<10-bodyLimit)/tailChunk) || sizeOnDisk-(blocks-1)*stride <= overhead {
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
	buf := make([]byte, tailChunk+s.aead.Overhead())
	for pos < sizeOnDisk && int64(total) < retained {
		var header [4]byte
		if _, err := io.ReadFull(f, header[:]); err != nil {
			return total, errRecording
		}
		size := int(binary.BigEndian.Uint32(header[:]))
		if size <= s.aead.Overhead() || size > len(buf) || int64(size)+4 != min(stride, sizeOnDisk-pos) {
			return total, errRecording
		}
		b := buf[:size]
		if _, err := io.ReadFull(f, b); err != nil {
			return total, errRecording
		}
		data, err := s.aead.Open(b[:0], nil, b, frameAAD(name, pos, header[:]))
		if err != nil || total+len(data) > 8192<<10 {
			return total, errRecording
		}
		if err = chunk(data[:min(int64(len(data)), m.Size-int64(total))]); err != nil {
			return total, err
		}
		pos += int64(4 + size)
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
		return s.page(f, cmd, cache)
	}
	h, err := readFrame(f, cmd.Rev)
	if err != nil || string(h.header[:24]) != cmd.ID {
		return nil, errRecording
	}
	var x Exchange
	if s.readPart(f, h, false, &x) != nil || x.ID != cmd.ID || x.Session != cmd.Session {
		return nil, errRecording
	}
	if cmd.Op == "recordDetail" {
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
		return map[string]any{"Row": x, "Stored": sizes, "Damaged": invalid}, nil
	}
	m := x.Request
	if cmd.Action == "res" {
		m = x.Response
	} else if cmd.Action != "req" {
		return nil, errRecording
	}
	if export != nil {
		n, err := s.readBody(x.ID, cmd.Action, m, 0, 8192<<10, export)
		return map[string]int{"Bytes": n}, err
	}
	var buf strings.Builder
	n, err := s.readBody(x.ID, cmd.Action, m, cmd.Offset, bodyLimit, &buf)
	return map[string]any{"Bytes": n, "Data": []byte(buf.String())}, err
}

func (e *Engine) recordCommand(cmd command) (any, error) {
	if cmd.Op == "recordStatus" {
		e.mu.Lock()
		r := e.lastRecorder
		e.mu.Unlock()
		if r == nil {
			return nil, nil
		}
		return r.state(), nil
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
		dirs, err := os.ReadDir(cmd.Path)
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
				s, err := openStore(cmd.Path, id, cmd.Data)
				if err == nil {
					m, err = s.metadata()
				}
				if err != nil {
					m = recordingStatus{ID: id, Issue: errRecording.Error()}
				}
				if m.Ended == 0 && m.Issue == "" {
					m.Issue = "上次未正常停止，已保留完整写入的记录"
				}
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
		return nil, errors.New("录制或写入中，请稍后打开")
	}
	if cmd.Op == "recordDelete" {
		return nil, os.RemoveAll(filepath.Join(cmd.Path, cmd.Session))
	}
	s, err := openStore(cmd.Path, cmd.Session, cmd.Data)
	if err != nil {
		return nil, err
	}
	return s.read(cmd, out, &e.recordingIndex)
}

package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
)

// A snapshot pins only the selected offsets. Appending a later annotation
// cannot change the set of rows while a large export is in progress.
type historyFile struct {
	recordStore
	f        *os.File
	order    []int64
	version  string
	complete bool
}

func (e *Engine) historyFile(cmd command, o fileOptions) (*historyFile, error) {
	s, err := openStore(cmd.Path, cmd.Session)
	if err != nil {
		return nil, err
	}
	e.mu.Lock()
	active := e.recordings[cmd.Session] != nil
	e.mu.Unlock()
	if active {
		return nil, errors.New("请等待抓包记录写入完成")
	}
	_ = e.waitChanges(cmd.Session)
	f, err := os.Open(filepath.Join(s.dir, "traffic"))
	if err != nil {
		return nil, err
	}
	index, err := e.recordingIndex.snapshot(f)
	if err != nil {
		f.Close()
		return nil, err
	}
	order := index.order
	if o.IDs != nil {
		if len(o.IDs) == 0 || len(o.IDs) > rowLimit {
			f.Close()
			return nil, errReadInvalid
		}
		order = make([]int64, 0, len(o.IDs))
		seen := make(map[string]bool, len(o.IDs))
		for _, id := range o.IDs {
			if seen[id] {
				f.Close()
				return nil, errors.New("不能重复选择同一条记录")
			}
			seen[id] = true
			pos, err := index.locate(id)
			if err != nil {
				f.Close()
				return nil, errors.New("部分记录未写入，请重新选择")
			}
			order = append(order, pos)
		}
	} else if index.partial {
		f.Close()
		return nil, errors.New("记录文件不完整，请从列表选择可读取的记录导出")
	}
	return &historyFile{s, f, order, index.version, !index.partial && len(order) == len(index.order)}, nil
}

// One exchange at a time, including its optional saved body suffixes. Even
// exporting a GiB-sized capture never materializes the session on the JVM.
func (s *historyFile) walk(o fileOptions, visit func(*Exchange) error) error {
	for _, pos := range s.order {
		x, err := s.exchange(s.f, pos)
		if err != nil {
			return err
		}
		for side, m := range map[string]*Message{"req": x.Request, "res": x.Response} {
			if m == nil || m.Size <= bodyLimit || len(m.Body) != bodyLimit {
				continue
			}
			var body bytes.Buffer
			// Without bodies only inspect the suffix length.
			var dest io.Writer = io.Discard
			limit := 0
			if o.IncludeBodies {
				dest, limit = &body, maxStoredBody
			}
			n, err := s.readBody(x.ID, side, m, 0, limit, dest)
			if err != nil {
				return err
			}
			if limit > 0 {
				m.Body = body.Bytes()
			}
			m.Partial = int64(n) < m.Size || m.Partial && x.State != "已完成" && x.State != "已修改"
		}
		x.describeRecord()
		if err := visit(&x); err != nil {
			return err
		}
	}
	return nil
}

func (e *Engine) exportHistoryJSON(cmd command) (any, error) {
	var dest *os.File
	if cmd.Op == "exportJSON" {
		if cmd.FD <= 0 {
			return nil, errors.New("请选择导出文件")
		}
		dest = os.NewFile(uintptr(cmd.FD), "session.json")
		defer dest.Close()
	}
	o := cmd.JSON
	s, err := e.historyFile(cmd, o)
	if err != nil {
		return nil, err
	}
	defer s.f.Close()
	var marks []moment
	if !o.OmitMoments && s.complete {
		meta, err := s.metadata()
		if err != nil {
			return nil, err
		}
		marks = meta.Moments
	}
	// Bind the picker result to the frame headers (including payload
	// checksums), not just the byte count, and the exact sharing choices.
	o.Digest = ""
	revision, _ := json.Marshal([]any{cmd.Session, s.version, marks, o})
	report := jsonExportReport{Digest: fileDigest(revision), Marks: len(marks)}
	var output io.Writer = io.Discard
	if cmd.exportSink != nil {
		output = cmd.exportSink
	}
	if dest != nil {
		if cmd.JSON.Digest != report.Digest {
			return nil, errors.New("记录已变化，请重新预览后再导出")
		}
		output = dest
	}
	counter := &exportWriter{Writer: output}
	w := bufio.NewWriterSize(counter, 64<<10)
	sharing, err := json.Marshal(o.sharing())
	if err != nil {
		return nil, err
	}
	if _, err := fmt.Fprintf(w, `{"Format":"AxiomCap","Export":%s,"Version":1,"Rows":[`, sharing); err != nil {
		return nil, err
	}
	enc := json.NewEncoder(w)
	enc.SetEscapeHTML(false)
	weight := 0
	err = s.walk(o, func(x *Exchange) error {
		report.Count++
		o.shareExchange(x, &report)
		// Full disk archives may be bigger than a portable import. Warn in
		// the preview instead of silently clipping bodies or dropping rows.
		weight += x.weight()
		if weight > byteLimit || report.Count > rowLimit ||
			x.Request != nil && len(x.Request.Body) > bodyLimit ||
			x.Response != nil && len(x.Response.Body) > bodyLimit {
			report.ExceedsImportLimits = true
		}
		if report.Count > 1 {
			if err := w.WriteByte(','); err != nil {
				return err
			}
		}
		return enc.Encode(x)
	})
	if err != nil {
		return nil, err
	}
	if report.Count == 0 {
		return nil, errors.New("没有可导出的记录")
	}
	if err := w.WriteByte(']'); err != nil {
		return nil, err
	}
	if o.IncludeComments && len(marks) > 0 {
		raw, err := json.Marshal(marks)
		if err != nil {
			return nil, err
		}
		if _, err := fmt.Fprintf(w, `,"Moments":%s`, raw); err != nil {
			return nil, err
		}
	}
	if err := w.WriteByte('}'); err != nil {
		return nil, err
	}
	if err := w.Flush(); err != nil {
		return nil, err
	}
	report.Bytes = counter.n
	report.ExceedsImportLimits = report.ExceedsImportLimits || report.Bytes > sessionFileLimit
	return report, nil
}

// Count the encoded bytes without buffering the session in the Android heap.
type exportWriter struct {
	io.Writer
	n int
}

func (w *exportWriter) Write(p []byte) (int, error) {
	n, err := w.Writer.Write(p)
	w.n += n
	return n, err
}

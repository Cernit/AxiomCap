package main

import (
	"bytes"
	"crypto/sha256"
	"errors"
	"fmt"
	"io"
	"os"
	"strconv"
	"strings"
	"unicode/utf8"
)

type importConfirmation struct {
	Digest    string
	Evictions int
}

type importReport struct {
	importConfirmation
	EvictedSessions                                           []string `json:",omitempty"`
	Session                                                   string
	Bytes, Count, Partial, Hosts, Failures, Comments, Skipped int
	HTTP, Messages, Modified, MomentCount                     int
	Export                                                    *jsonSharing `json:",omitempty"`
	Method, Host, Note                                        string       `json:",omitempty"`
	record                                                    string       // A plain HTTP sample has exactly one record.
}

func (r importReport) preview(format string) mutationPreview {
	return mutationPreview{Format: format, Bytes: r.Bytes, Partial: r.Partial, Skipped: r.Skipped, Evictions: r.Evictions}
}

func fileDigest(data []byte) string {
	return fmt.Sprintf("%x", sha256.Sum256(data))
}

type importFile struct {
	format, digest string
	data           []byte
}

// Read the document afresh for each preview or confirmation. A picker may
// return a pipe. Always close the detached descriptor, even on a retry.
func readImportFile(format string, data []byte, fd int) (importFile, error) {
	var f *os.File
	if fd > 0 {
		f = os.NewFile(uintptr(fd), "input")
		defer f.Close()
	}
	var limit int
	switch format {
	case "http", "https":
		limit = 1 << 20
	case "har":
		limit = harLimit
	case "json":
		limit = sessionFileLimit
	default:
		return importFile{}, errReadInvalid
	}
	if f != nil {
		var err error
		data, err = io.ReadAll(io.LimitReader(f, int64(limit)+1))
		if err != nil {
			return importFile{}, errors.New("无法读取导入文件")
		}
	}
	if len(data) == 0 || len(data) > limit {
		return importFile{}, fmt.Errorf("导入文件不能为空或超过 %d MiB", limit>>20)
	}
	return importFile{format, fileDigest(data), data}, nil
}

func (file importFile) parseArchive(r *importReport) (archiveData, error) {
	if !utf8.Valid(file.data) {
		return archiveData{}, errors.New("请选择 UTF-8 编码的文件")
	}
	data := bytes.TrimPrefix(file.data, []byte{0xef, 0xbb, 0xbf})
	switch file.format {
	case "har":
		return r.parseHAR(data)
	case "json":
		return r.parseJSON(data)
	default:
		return archiveData{}, errReadInvalid
	}
}

// Only Android's bundled assets take this path. Save a closed archive without
// opening it, so installing examples cannot evict rows or change the selection.
func (e *Engine) recordSample(cmd command) (any, error) {
	if cmd.ID == "" || cmd.Path == "" || cmd.FD != 0 {
		return nil, errReadInvalid
	}
	file, err := readImportFile(cmd.Action, cmd.Data, 0)
	if err != nil {
		return nil, err
	}
	a, err := file.parseArchive(&importReport{})
	if err != nil {
		return nil, err
	}
	return nil, e.publishImport(cmd.Path, a.Rows, a.Moments, cmd.ID, nil)
}

// A nil confirmation only computes the impact. Local and remote commits
// reparse the input and verify the exact set of evictions before publishing.
func (e *Engine) importSession(root string, file importFile, expected *importConfirmation, peer *remotePeer) (importReport, error) {
	r := importReport{Bytes: len(file.data), importConfirmation: importConfirmation{Digest: file.digest}}
	var a archiveData
	var err error
	switch file.format {
	case "har", "json":
		a, err = file.parseArchive(&r)
	case "http", "https":
		x, parseErr := e.parseHTTP(file.data, file.format)
		if parseErr != nil {
			return r, parseErr
		}
		r.Method, r.Host, r.Note, r.record = x.Method, x.Host, x.Note, x.ID
		if x.incomplete() {
			r.Partial = 1
		}
		a.Rows = []Exchange{x}
	default:
		return r, errReadInvalid
	}
	if err == nil {
		err = e.applyImport(root, &r, a.Rows, a.Moments, expected, peer)
	}
	return r, err
}

type evictionPlan struct {
	count    int
	sessions []string
	digest   string
}

// Simulate trimLocked in order, skipping waiting requests. Both imports
// and new replay children must account for every affected session and row.
func (e *Engine) evictionsLocked(extraRows, extraBytes int, peer *remotePeer) (evictionPlan, error) {
	var plan evictionPlan
	used, count := e.used+extraBytes, len(e.order)+extraRows
	if used <= byteLimit && count <= rowLimit {
		return plan, nil
	}
	seen := make(map[string]bool)
	var rows strings.Builder
	for _, id := range e.order {
		x := e.rows[id]
		if x.Ticket != "" {
			continue
		}
		if peer != nil && !peer.reader.visible(x.Session) {
			return evictionPlan{}, errReadForbidden
		}
		if !seen[x.Session] {
			plan.sessions = append(plan.sessions, x.Session)
			seen[x.Session] = true
		}
		count--
		used -= x.weight()
		plan.count++
		rows.WriteString(strconv.Quote(x.Session))
		rows.WriteString(strconv.Quote(id))
		rows.WriteString(strconv.FormatInt(x.changedAt, 10))
		if count <= rowLimit && used <= byteLimit {
			plan.digest = fileDigest([]byte(rows.String()))
			return plan, nil
		}
	}
	return evictionPlan{}, errReadBusy
}

func (e *Engine) applyImport(root string, r *importReport, rows []Exchange, marks []moment, expected *importConfirmation, peer *remotePeer) error {
	weight := 0
	for i := range rows {
		weight += rows[i].weight()
	}
	if weight > byteLimit {
		return errors.New("记录超过 16 MiB 内存上限，请拆分后导入")
	}
	r.Count = len(rows)
	validate := func() error {
		if peer != nil && peer.revoked() {
			return errUnauthorized
		}
		impact, err := e.evictionsLocked(len(rows), weight, peer)
		if err != nil {
			if peer == nil && err == errReadBusy {
				return errors.New("等待中的断点占用内存，请先处理后再导入")
			}
			return err
		}
		r.Evictions, r.EvictedSessions = impact.count, impact.sessions
		if impact.count != 0 {
			r.Digest = fileDigest([]byte(r.Digest + impact.digest))
		}
		if expected != nil && *expected != r.importConfirmation {
			return errReadRevision
		}
		return nil
	}
	if expected == nil {
		e.mu.Lock()
		defer e.mu.Unlock()
		return validate()
	}
	if err := e.importRows(root, rows, marks, validate); err != nil {
		return err
	}
	r.Session = rows[0].Session
	return nil
}

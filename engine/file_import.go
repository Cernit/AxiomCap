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

// The picker may return a pipe or a document whose contents change between
// preview and confirmation. Read the selected document afresh on each call.
type importConfirmation struct {
	Digest    string
	Evictions int
}

type importReport struct {
	EvictedSessions []string `json:",omitempty"`
	importConfirmation
	Session                                          string
	Bytes, Count, Partial, Hosts, Failures, Comments int
}

func fileDigest(data []byte) string {
	return fmt.Sprintf("%x", sha256.Sum256(data))
}

func readImportBytes(cmd command, format string, limit int) ([]byte, error) {
	data := cmd.Data
	if cmd.FD > 0 {
		file := os.NewFile(uintptr(cmd.FD), format)
		defer file.Close()
		var err error
		data, err = io.ReadAll(io.LimitReader(file, int64(limit)+1))
		if err != nil {
			return nil, fmt.Errorf("无法读取 %s 文件", format)
		}
	}
	if len(data) == 0 || len(data) > limit {
		return nil, fmt.Errorf("%s 文件不能为空或超过 %d MiB", format, limit>>20)
	}
	return data, nil
}

func (r *importReport) readFile(cmd command, format string, limit int) ([]byte, error) {
	data, err := readImportBytes(cmd, format, limit)
	if err != nil {
		return nil, err
	}
	if !utf8.Valid(data) {
		return nil, fmt.Errorf("请选择 UTF-8 编码的 %s 文件", format)
	}
	r.Digest, r.Bytes = fileDigest(data), len(data)
	return bytes.TrimPrefix(data, []byte{0xef, 0xbb, 0xbf}), nil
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

// Both importers prepare fresh offline rows before entering the lock.
func (e *Engine) applyImport(root string, r *importReport, rows []Exchange, marks []moment, write bool, expected importConfirmation, peer *remotePeer) error {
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
		if write && expected != r.importConfirmation {
			return errReadRevision
		}
		return nil
	}
	if !write {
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

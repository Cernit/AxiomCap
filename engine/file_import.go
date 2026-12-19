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
	importConfirmation
	Session                                          string
	Bytes, Count, Partial, Hosts, Failures, Comments int
}

func fileDigest(data []byte) string {
	return fmt.Sprintf("%x", sha256.Sum256(data))
}

func (r *importReport) readFile(cmd command, format string, limit int) ([]byte, error) {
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
	if !utf8.Valid(data) {
		return nil, fmt.Errorf("请选择 UTF-8 编码的 %s 文件", format)
	}
	r.Digest, r.Bytes = fileDigest(data), len(data)
	return bytes.TrimPrefix(data, []byte{0xef, 0xbb, 0xbf}), nil
}

// Both importers prepare fresh offline rows before entering the lock. Simulate
// trimLocked in the same order, pinning the confirmation to the exact victims
// and their revisions. Never publish a partial session or evict a waiting row.
func (e *Engine) applyImport(root string, r *importReport, rows []Exchange, marks []moment, write bool, expected importConfirmation) error {
	weight := 0
	for i := range rows {
		weight += rows[i].weight()
	}
	if weight > byteLimit {
		return errors.New("记录超过 16 MiB 内存上限，请拆分后导入")
	}
	r.Count = len(rows)
	validate := func() error {
		used, count := e.used+weight, len(e.order)+len(rows)
		var evicted strings.Builder
		for _, id := range e.order {
			if count <= rowLimit && used <= byteLimit {
				break
			}
			x := e.rows[id]
			if x.Ticket != "" {
				continue
			}
			used -= x.weight()
			count--
			r.Evictions++
			evicted.WriteString(strconv.Quote(id))
			evicted.WriteString(strconv.FormatInt(x.changedAt, 10))
		}
		if count > rowLimit || used > byteLimit {
			return errors.New("等待中的断点占用内存，请先处理后再导入")
		}
		if r.Evictions > 0 {
			r.Digest = fileDigest([]byte(r.Digest + evicted.String()))
		}
		if write && expected != r.importConfirmation {
			return errors.New("文件或将被移出的记录已变化，请重新预览")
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

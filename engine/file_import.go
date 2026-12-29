package main

import (
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"strconv"
	"strings"

	"dev.axiomcap/remote"
)

type importConfirmation struct {
	Digest    string
	Evictions int
}

type importReport struct {
	importConfirmation
	EvictedSessions                                                   []string `json:",omitempty"`
	Session                                                           string
	Bytes, Count, Cached, Partial, Hosts, Failures, Comments, Skipped int
	HTTP, Messages, Modified, MomentCount                             int
	Export                                                            *jsonSharing `json:",omitempty"`
	Method, Host, Note                                                string       `json:",omitempty"`
	input                                                             string       // Digest of the original document.
	record                                                            string       // A plain HTTP sample has exactly one record.
	diskBytes                                                         int64        // Temporary recording space for a paired import.
}

func (r importReport) preview(format string) mutationPreview {
	return mutationPreview{Format: format, Bytes: r.Bytes, Partial: r.Partial, Skipped: r.Skipped, Evictions: r.Evictions}
}

func fileDigest(data []byte) string {
	return fmt.Sprintf("%x", sha256.Sum256(data))
}

func importLimit(format string) (int, error) {
	switch format {
	case "http", "https":
		return remote.HTTPFileBytes, nil
	case "har":
		return harLimit, nil
	case "json":
		return sessionFileLimit, nil
	}
	return 0, errReadInvalid
}

func importSizeError(limit int) error {
	if limit >= 1<<30 {
		return fmt.Errorf("导入文件不能为空或超过 %d GiB", limit>>30)
	}
	return fmt.Errorf("导入文件不能为空或超过 %d MiB", limit>>20)
}

// Hash the original bytes, including BOM and trailing whitespace. Limit
// even provider pipes with no advertised length. Only a single HTTP sample
// (1 MiB) uses the complete input as its message parser's buffer.
func (b *sessionImport) parse(e *Engine, format string, input io.Reader) error {
	limit, err := importLimit(format)
	if err != nil {
		return err
	}
	h := sha256.New()
	src := &io.LimitedReader{R: io.TeeReader(input, h), N: int64(limit) + 1}
	switch format {
	case "har", "json":
		in := newArchiveInput(src)
		if format == "har" {
			err = b.parseHAR(in)
		} else {
			err = b.parseJSON(in)
		}
		if err == nil {
			if _, end := in.next(); end != io.EOF {
				err = errArchiveJSON
			}
		}
	default:
		var data []byte
		data, err = io.ReadAll(src)
		if err == nil && src.N > 0 {
			var x Exchange
			x, err = e.parseHTTP(data, format)
			if err == nil {
				b.Method, b.Host, b.Note, b.record = x.Method, x.Host, x.Note, x.ID
				x.Session = b.session
				if x.incomplete() {
					b.Partial = 1
				}
				err = b.add(x)
			}
		}
	}
	b.Bytes = limit + 1 - int(src.N)
	if b.Bytes == 0 || b.Bytes > limit {
		return importSizeError(limit)
	}
	if err != nil {
		return err
	}
	b.input = hex.EncodeToString(h.Sum(nil))
	return b.finish()
}

func newSessionImport(root string) *sessionImport {
	return &sessionImport{root: root, session: uid(), hosts: make(map[[32]byte]struct{})}
}

// Preview does not create a recording. On confirmation each validated row
// is written while reading the file again. Nothing is published until the
// whole envelope, parent graph, byte digest and exact eviction plan agree.
func (e *Engine) importSession(root, format string, input io.Reader, expected *importConfirmation, paired *remoteImport) (importReport, error) {
	b := newSessionImport(root)
	defer b.close()
	var peer *remotePeer
	if paired != nil {
		b.paired, peer = paired, paired.peer
	}
	if expected != nil && root != "" {
		if err := b.stage(); err != nil {
			return importReport{}, err
		}
	}
	if err := b.parse(e, format, input); err != nil {
		return importReport{}, err
	}
	var temp string
	if w := b.writer; w != nil {
		temp = w.dir
		if err := w.f.Close(); err != nil {
			return importReport{}, err
		}
		w.f = nil
	}
	validate := func() error { return b.validateLocked(e, expected, peer) }
	e.mu.Lock()
	err := validate()
	e.mu.Unlock()
	if err != nil || expected == nil {
		return b.importReport, err
	}
	recent := b.rows[len(b.rows)-b.Cached:]
	if err := e.publishImport(root, temp, b.session, recent, b.marks, validate); err != nil {
		return b.importReport, err
	}
	b.Session = b.session
	return b.importReport, nil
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

func (b *sessionImport) validateLocked(e *Engine, expected *importConfirmation, peer *remotePeer) error {
	if peer != nil && peer.revoked() {
		return errUnauthorized
	}
	rows, capacity := rowLimit, byteLimit
	// A saved session can page in older records later. Reserve space for
	// waiting requests first so even a full-size import can coexist with
	// them. Pure memory imports must still fit in their entirety.
	if b.root != "" {
		for _, x := range e.rows {
			if x.Ticket != "" {
				rows--
				capacity -= x.weight()
			}
		}
	}
	count, weight := b.window(rows, capacity)
	if count == 0 {
		return errReadBusy
	}
	b.Cached = count
	impact, err := e.evictionsLocked(count, weight, peer)
	if err != nil {
		if peer == nil && err == errReadBusy {
			return errors.New("等待中的断点占用内存，请先处理后再导入")
		}
		return err
	}
	b.Evictions, b.EvictedSessions, b.Digest = impact.count, impact.sessions, b.input
	if impact.count != 0 || count != b.Count {
		b.Digest = fileDigest([]byte(b.input + ":" + impact.digest + ":" + strconv.Itoa(count)))
	}
	if expected != nil && *expected != b.importConfirmation {
		return errReadRevision
	}
	return nil
}

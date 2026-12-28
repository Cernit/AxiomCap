package main

import (
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"time"

	"dev.axiomcap/engine/internal/packets"
	"dev.axiomcap/engine/internal/query"
	"dev.axiomcap/remote"
)

const (
	workingSet    = remote.WorkingSet
	closedHistory = remote.ClosedHistory
	liveHistory   = remote.LiveHistory
	readPageLimit = recordingPageSize
	maxReadSlots  = 2
	cursorTTL     = 2 * time.Minute
)

var (
	errReadForbidden = errors.New("forbidden")
	errReadInvalid   = errors.New("invalid_argument")
	errReadMissing   = errors.New("not_found")
	errReadScope     = errors.New("unsupported_scope")
	errReadCursor    = errors.New("cursor_expired")
	errReadRevision  = errors.New("revision_conflict")
	errReadBusy      = errors.New("busy")
	errReadDamaged   = errors.New("history_damaged")
	errReadActive    = errors.New("history_active")
	errReadClosing   = errors.New("history_closing")
)

// The host supplies the private store. Each paired computer gets a
// separate cursor namespace. All current and future sessions are visible.
type readClient struct {
	e              *Engine
	root, clientID string
	local          bool
}

func (e *Engine) localReader(root string) readClient {
	return readClient{e: e, root: root, clientID: "android", local: true}
}

func (c readClient) visible(id string) bool {
	return id != "" && c.clientID != "" && (c.local || recordID.MatchString(id))
}

var detailFields = []string{"notes", "url", "headers", "bodies", "messages", "checks", "tags"}

type readCapabilities struct {
	PluginRevision string   `json:"pluginRevision,omitempty"`
	TagRevision    string   `json:"tagRevision,omitempty"`
	InstanceID     string   `json:"instanceId"`
	Operations     []string `json:"operations"`
	Sources        []string `json:"sources"`
	MaxPageSize    int      `json:"maxPageSize"`
	RowLimit       int      `json:"workingSetRowLimit"`
	WeightLimit    int      `json:"workingSetWeightBytes"`
	QueryFields    []string `json:"queryFields"`
	DetailFields   []string `json:"detailFields"`
}

func (c readClient) capabilities() readCapabilities {
	ops := []string{"capabilities", "sessions_list", "session_get", "records_list", "records_get", "records_explore", "records_analyze", "records_compare"}
	ops = append(ops, "guard_events", "plugins_list", "records_body", "capture_status", "records_messages", "records_checks", "records_fields", "records_tags", "records_inspect")
	if c.local {
		ops = append(ops, "records_annotate", "operations_get")
	}
	caps := readCapabilities{
		InstanceID: c.e.reads.instance, Operations: ops, Sources: remote.ReadSources(),
		MaxPageSize: readPageLimit, RowLimit: rowLimit, WeightLimit: byteLimit,
		QueryFields: slices.Clone(queryFields), DetailFields: slices.Clone(detailFields),
	}
	c.addAnalysisTools(&caps)
	return caps
}

// PacketTotals describes one published checkpoint, independent of HTTP rows.
// Keep zero counts explicit, including in a finalized packet-only session.
type PacketTotals struct {
	PacketCount  int64 `json:"packetCount"`
	PacketFlows  int   `json:"packetFlows"`
	PacketMissed int64 `json:"packetMissed"`
}

func packetTotals(p *packets.Status) PacketTotals {
	return PacketTotals{PacketCount: p.Count, PacketFlows: p.Flows,
		PacketMissed: p.QueueDrops + p.StorageDrops + p.FlowDrops + p.Invalid}
}

type captureStatus struct {
	UpBytes   int64 `json:"upBytes"`
	DownBytes int64 `json:"downBytes"`
	Skipped   int   `json:"skipped"`
	captureScope
	PacketTotals
	Packets                bool   `json:"packets"`
	ServerFirstPort        int    `json:"serverFirstPort,omitempty"`
	PacketIssue            string `json:"packetIssue,omitempty"`
	Backend                string `json:"backend,omitempty"`
	PendingBreakpoints     int    `json:"pendingBreakpoints"`
	Switching              bool   `json:"switching"`
	ResumeGuard            bool   `json:"resumeGuard"`
	RestoreFailed          bool   `json:"restoreFailed"`
	ControlsTraffic        bool   `json:"controlsTraffic"`
	WorkspaceVisible       bool   `json:"workspaceVisible"`
	Standby                bool   `json:"standby"`
	StartRequiresWorkspace bool   `json:"startRequiresWorkspace"`
	Mode                   string `json:"mode"`
	SessionID              string `json:"sessionId,omitempty"`
	Paused                 bool   `json:"capturePaused"`
	Running                bool   `json:"running"`
}

func (c readClient) captureStatus() (captureStatus, error) {
	c.e.mu.Lock()
	defer c.e.mu.Unlock()
	return c.e.publishedLocked(), nil
}

type pageRequest struct {
	Limit  int    `json:"limit,omitempty"`
	Cursor string `json:"cursor,omitempty"`
}

type pageInfo struct {
	Version string `json:"version"`
	Next    string `json:"nextCursor,omitempty"`
	Total   int    `json:"total"`
}

func (p pageRequest) valid() bool {
	return p.Limit >= 0 && p.Limit <= readPageLimit && (p.Cursor == "" || recordID.MatchString(p.Cursor))
}

func (p pageRequest) size() int {
	if p.Limit == 0 {
		return readPageLimit
	}
	return p.Limit
}

// Cursors are short-lived handles, not user-supplied offsets. Only the
// bounded live snapshots retain in-flight rows. The stop path drops them
// under mu, so never hold mu during file I/O or while acquiring Engine.mu.
type readState struct {
	instance   string
	slots      chan struct{}
	buffers    chan []query.Row
	mu         sync.Mutex
	cursors    []readCursor
	live       []*liveSnapshot
	analyses   []*analysisScan
	extensions []*extensionScan
}

type readCursor struct {
	token, key, version string
	offset              int
	expires             time.Time
}

func readDigest(values ...any) string {
	raw, _ := json.Marshal(values)
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:16])
}

func (s *readState) resume(token, key string) (int, error) {
	if token == "" {
		return 0, nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, p := range s.cursors {
		if p.token == token && p.key == key && time.Now().Before(p.expires) {
			return p.offset, nil
		}
	}
	return 0, errReadCursor
}

func (s *readState) next(key string, offset int) string {
	return s.nextVersion(key, offset, "")
}

func (s *readState) nextVersion(key string, offset int, version string) string {
	p := readCursor{uid(), key, version, offset, time.Now().Add(cursorTTL)}
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.cursors) == 256 {
		s.cursors = slices.Delete(s.cursors, 0, 1)
	}
	s.cursors = append(s.cursors, p)
	return p.token
}

// Bound disk operations separately. A slow archive scan never queues a
// capture status check, in-memory read, or stop behind it.
func (s *readState) acquire(ctx context.Context) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	select {
	case s.slots <- struct{}{}:
		return nil
	default:
		return errReadBusy
	}
}

func (s *readState) release() { <-s.slots }

type sessionSummary struct {
	RecommendedSource string `json:"recommendedSource"`
	SessionID         string `json:"sessionId"`
	StartedMs         int64  `json:"startedMs"`
	WorkingCount      int    `json:"workingSetCount"`
	HistoryStatus     string `json:"historyStatus"`
	HistoryCount      *int   `json:"historyCount,omitempty"`
	Packets           bool   `json:"packets,omitempty"`
	// Only report final counts here. Publishing live checkpoints would
	// invalidate the sessions cursor every second during a packet capture.
	*PacketTotals
}

type sessionPage struct {
	pageInfo
	Items []sessionSummary `json:"items"`
}

func (c readClient) listSessions(ctx context.Context, p pageRequest) (sessionPage, error) {
	if !p.valid() || !filepath.IsAbs(c.root) {
		return sessionPage{}, errReadInvalid
	}
	e := c.e
	if err := e.reads.acquire(ctx); err != nil {
		return sessionPage{}, err
	}
	defer e.reads.release()

	// Imports are published by rename, then validated under e.mu. Avoid
	// listing a directory before its final validation has finished.
	e.history.publish.Lock()
	dirs, err := os.ReadDir(c.root)
	e.history.publish.Unlock()
	if err != nil && !os.IsNotExist(err) {
		return sessionPage{}, errReadDamaged
	}
	byID := make(map[string]sessionSummary)
	e.mu.Lock()
	for _, id := range e.order {
		x := e.rows[id]
		if !c.visible(x.Session) {
			continue
		}
		s := byID[x.Session]
		if s.WorkingCount == 0 || x.At < s.StartedMs {
			s.StartedMs = x.At
		}
		s.SessionID, s.WorkingCount = x.Session, s.WorkingCount+1
		byID[x.Session] = s
	}
	if e.cfg.Mode == "debug" && c.visible(e.session) {
		s := byID[e.session]
		s.SessionID = e.session
		byID[e.session] = s
	}
	for id, r := range e.recordings {
		if c.visible(id) {
			s := byID[id]
			s.SessionID, s.StartedMs, s.HistoryStatus = id, r.status.Load().Started, "active"
			s.Packets = r.tap != nil
			if r.stopped.Load() {
				s.HistoryStatus = "closing"
			}
			byID[id] = s
		}
	}
	for id := range e.history.pending {
		if c.visible(id) {
			s := byID[id]
			s.SessionID, s.HistoryStatus = id, "closing"
			byID[id] = s
		}
	}
	e.mu.Unlock()

	for _, d := range dirs {
		if err := ctx.Err(); err != nil {
			return sessionPage{}, err
		}
		id := d.Name()
		if !d.IsDir() || !recordID.MatchString(id) || !c.visible(id) {
			continue
		}
		s := byID[id]
		if s.HistoryStatus != "" {
			continue
		}
		store, _ := openStore(c.root, id)
		m, err := store.metadata()
		if err == nil && m.untouchedSample() {
			continue
		}
		s.SessionID, s.HistoryStatus = id, "partial"
		if err == nil && m.Ended != 0 {
			// Keep only the counts, not every archive's apps and moments.
			s.StartedMs, s.HistoryCount = m.Started, new(m.Count)
			if m.Packets != nil {
				s.Packets = true
				s.PacketTotals = new(packetTotals(m.Packets))
			}
			if m.Issue == "" && m.Missed == 0 && m.BodyMisses == 0 {
				s.HistoryStatus = "closed"
			}
		}
		byID[id] = s
	}

	items := make([]sessionSummary, 0, len(byID))
	for _, s := range byID {
		switch s.HistoryStatus {
		case "active":
			s.RecommendedSource = liveHistory
		case "closed", "partial":
			s.RecommendedSource = closedHistory
		default:
			if s.HistoryStatus == "" {
				s.HistoryStatus = "none"
			}
			s.RecommendedSource = workingSet
		}
		items = append(items, s)
	}
	slices.SortFunc(items, func(a, b sessionSummary) int {
		if n := cmp.Compare(b.StartedMs, a.StartedMs); n != 0 {
			return n
		}
		return cmp.Compare(a.SessionID, b.SessionID)
	})
	page := sessionPage{pageInfo: pageInfo{Version: readDigest(e.reads.instance, items), Total: len(items)}}
	if err := ctx.Err(); err != nil {
		return sessionPage{}, err
	}
	key := readDigest(c.clientID, c.root, "sessions", page.Version, p.size())
	start, err := e.reads.resume(p.Cursor, key)
	if err != nil {
		return sessionPage{}, err
	}
	end := min(start+p.size(), len(items))
	page.Items = slices.Clone(items[start:end])
	if end < len(items) {
		page.Next = e.reads.next(key, end)
	}
	return page, nil
}

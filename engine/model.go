package main

import (
	"context"
	"crypto/rand"
	"crypto/x509"
	"encoding/hex"
	"fmt"
	"io"
	"iter"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"dev.axiomcap/engine/internal/query"
	"dev.axiomcap/remote"
)

const (
	bodyLimit = remote.BodyPageBytes
	rowLimit  = 500
	byteLimit = 16 << 20
)

// Body contains the wire payload or the decoded content supplied by a HAR.
// JSON encodes Body as base64, including binary data.
type Message struct {
	Method, URL string
	Code        int
	Headers     http.Header
	Trailers    http.Header `json:",omitempty"`
	Body        []byte
	Size        int64
	Partial     bool
	Decoded     bool   `json:",omitempty"` // Imported HTTP content already decoded by its producer.
	WireSize    *int64 `json:",omitempty"` // Optional transfer length when it differs from Size.
}
type Hit struct{ ID, Name, Action string }

type Summary struct {
	// Opaque tab identity, scoped to a session. No unsent editor state.
	RepeaterID                                                           string      `json:",omitempty"`
	RepeaterTemporary                                                    bool        `json:",omitempty"`
	OriginalSource                                                       string      `json:",omitempty"`
	Simulation                                                           *simulation `json:",omitempty"`
	TLSReason                                                            string      `json:",omitempty"`
	Scan                                                                 string      `json:",omitempty"`
	Findings                                                             []finding   `json:",omitempty"`
	ScriptRuns                                                           []scriptRun `json:",omitempty"`
	Highlight, Comment                                                   string      `json:",omitempty"`
	Origin, ResponseType                                                 string      `json:",omitempty"`
	HasParameters                                                        bool        `json:",omitempty"`
	MessageCount                                                         int         `json:",omitempty"`
	StreamID                                                             string      `json:",omitempty"`
	Hits                                                                 []Hit
	Connection                                                           string
	Port                                                                 int
	ID, Session, Parent, Source, App, IP, Host, Protocol, Method, Path   string
	State, Note, RuleID, RuleName, RequestAction, ResponseAction, Ticket string
	PreparationMs, UpstreamMs, WaitMs                                    int64
	At, Duration, Deadline, Size                                         int64
	Code, DeliveredCode                                                  int
	Partial, CanReplay                                                   bool
	ReadOnly                                                             bool   `json:",omitempty"`
	TimingMissing                                                        bool   `json:",omitempty"`
	Transport                                                            string `json:",omitempty"`
	Application                                                          string `json:",omitempty"`
	ALPN                                                                 string `json:",omitempty"`
	UpstreamProtocol                                                     string `json:",omitempty"`
	GRPCStatus                                                           string `json:",omitempty"`
}
type Exchange struct {
	Summary
	DNS                                *DNSInfo `json:",omitempty"`
	Request, Response, Sent, Delivered *Message
	Messages                           []StreamMessage `json:",omitempty"`
	changedAt                          int64           // Engine revision, never serialized into archives.
	firstSeen                          int64           // Stable order for equal timestamps and a paused list.
	scanPhase                          int
	writtenAt                          int64
}
type Rule struct {
	ID, Name, Action, App, Host, IP, Path, Method, Header string
	Code                                                  int
	Enabled                                               bool
}
type Config struct {
	Recording             *recordingOptions
	TLS                   httpsPolicy
	plugins               *pluginHost
	capturePaused         bool
	serverFirstPort       int
	Mode, Backend, Target string
	Apps                  *captureApps
	ObserverPort          int
	ObserverToken         string
	AutoObserver          bool
	UIDFiltered           bool
	HTTPS                 bool
	UnpinMacKey           []byte   `json:",omitempty"`
	UnpinMacGen           uint64   `json:",omitempty"`
	UpstreamPreconnect    *bool    `json:",omitempty"`
	UpstreamMirror        *bool    `json:",omitempty"`
	PreconnectIdleMs      int      `json:",omitempty"`
	BundleTransport       string   `json:",omitempty"`
	BundleDir             string   `json:",omitempty"`
	LocalProxies          []string `json:",omitempty"`
	Rules                 []Rule
	Scripts               []Script
	RewriteOrder          map[string][]string
}
type flow struct {
	TLSReason                                   string
	App, IP, Host, Protocol, Source, Connection string
	Transport, Application, ALPN                string
	Port                                        int
	upstream                                    *proxyUpstream
	localProxy                                  bool
	noSNI                                       bool
}
type decision struct {
	Action string
	Edit   *Message
}
type waiting struct {
	id       string
	answer   chan decision
	ctx      context.Context
	deadline time.Time
}

// Each capture owns its counters so callbacks from a closing tunnel cannot
// affect the next session's rate display.
type trafficCounters struct {
	up, down   atomic.Int64
	tcp4, tcp6 rootTCPStats
	udp4, udp6 rootUDPStats
}
type Engine struct {
	udpMappings    udpMappings
	practice       atomic.Pointer[Engine] // Android's temporary, isolated analysis workspace
	localWrites    map[string]*localReceipt
	replays        map[string]int // also counts in-flight children evicted from the working set
	repeaterTemp   string         // One in-memory Repeater session, never a capture destination.
	schemas        protoLibrary
	plugins        pluginHost
	tagJobs        tagJobs
	passive        passiveQueue
	moments        map[string][]moment
	recordings     map[string]*recorder
	lastRecorder   *recorder
	recordingIndex recordIndexCache
	browser        sessionBrowser
	history        sessionHistory
	reads          readState
	androidView    querySnapshot
	androidBase    querySnapshot
	remote         remoteControl
	mutationLog    []mutationAudit
	workspace      workspaceStore
	control        captureControl
	// Nil in production, so every upstream TLS connection uses system trust.
	originRoots    *x509.CertPool
	metrics        unpinMetrics
	recentH2       recentH2Tracker
	autoBypass     tlsAutoBypassTracker
	signDigest     func(keyHash, digest []byte) ([]byte, error)
	openExport     func(operation string) int
	originalDst    func(*net.TCPConn) (net.IP, int, error)
	traffic        *trafficCounters
	mu             sync.Mutex
	cfg            Config
	localProxies   map[string]struct{}
	ca             *axiomCapCA
	session        string
	current        context.Context
	cancel         context.CancelFunc
	vpnTun         *tunLink
	backendIssue   string
	skipped        int
	rev            int64
	rows           map[string]Exchange
	order          []string
	pending        map[string]waiting
	used, dropped  int
	lastCapture    string
	captureDropped int
	replayDropped  int // Subset of captureDropped, excluded from captured request counts.
	timeout        time.Duration
}

func newEngine() *Engine {
	return &Engine{
		tagJobs: tagJobs{gate: make(chan struct{}, 1)}, moments: make(map[string][]moment), cfg: Config{Mode: "off"}, rows: map[string]Exchange{},
		pending: map[string]waiting{}, timeout: 60 * time.Second, rev: 1,
		reads: readState{instance: uid(), slots: make(chan struct{}, maxReadSlots), buffers: make(chan []query.Row, maxReadSlots)},
	}
}
func uid() string {
	var b [12]byte
	_, _ = rand.Read(b[:])
	return hex.EncodeToString(b[:])
}
func (e *Engine) config() (Config, string, context.Context) {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.cfg, e.session, e.current
}

// Close the session's listening sockets and TUN before a switch returns.
// AfterFunc alone can leave the old port accepting connections after stop.
// Only ingress descriptors belong here, never a handler that needs e.mu.
func (e *Engine) ownIngress(ctx context.Context, fd io.Closer) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.current != ctx || ctx.Err() != nil {
		_ = fd.Close()
		return
	}
	cancel := e.cancel
	e.cancel = sync.OnceFunc(func() {
		cancel()
		_ = fd.Close()
	})
}

func (e *Engine) stopIngress(ctx context.Context) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.current == ctx && ctx.Err() == nil {
		e.cancel()
	}
}

func (e *Engine) switchMode(c Config) context.Context {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.cancel != nil {
		e.cancel()
	}
	for token, p := range e.pending {
		e.finishLocked(token, p, decision{Action: "切换模式，已终止"})
	}
	e.rev++
	for id, x := range e.rows {
		if x.Session == e.session && !x.isReplay() {
			switch x.State {
			case "连接中", "已连接", "等待上游", "传输中", "协议升级", "模拟延迟":
				x.State = "切换模式，已中断"
				x.Duration = time.Now().UnixMilli() - x.At
				x.changedAt = e.rev
				e.rows[id] = x
				if x.Scan != "pending" {
					e.writeRecordLocked(x)
				}
			}
		}
	}
	e.stopRecordingLocked()
	e.autoBypass.clear()
	e.vpnTun = nil
	e.ca = nil
	e.localProxies = nil
	if c.Mode != "off" && c.Backend == "tproxy" {
		e.localProxies = buildLocalProxySet(c.LocalProxies)
	}
	e.traffic = &trafficCounters{}
	e.backendIssue, e.skipped = "", 0
	c.plugins = nil
	if c.Mode == "debug" && c.Backend != "ecapture" {
		c.plugins = &e.plugins
	}
	recording := c.Recording
	c.serverFirstPort = 0
	if recording != nil && recording.Packets && c.packetScope() {
		c.serverFirstPort = recording.ServerFirstPort
	}
	e.workspace.switched(&c)
	c.Recording = nil
	c.capturePaused = false
	e.cfg = c
	e.current, e.cancel = context.WithCancel(context.Background())
	previous := e.session
	e.session = uid()
	e.pruneMomentsLocked(previous)
	if c.Mode == "debug" {
		e.lastRecorder = nil
		if recording != nil {
			e.startRecordingLocked(*recording, c)
		}
		e.lastCapture = e.session
		e.captureDropped = 0
		e.replayDropped = 0
	}
	e.plugins.resetSession(e.session, c)
	if c.Mode == "off" {
		e.cancel()
	}
	return e.current
}
func (e *Engine) setCA(ctx context.Context, ca *axiomCapCA) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.current == ctx {
		e.ca = ca
		e.autoBypass.clear()
	}
}
func (e *Engine) updateUnpinMac(macKey []byte, macGen uint64, bundleTransport, bundleDir string) {
	e.mu.Lock()
	if e.cfg.Mode != "debug" || e.cfg.Backend == "ecapture" {
		e.mu.Unlock()
		return
	}
	if len(macKey) == 32 {
		e.cfg.UnpinMacKey = append([]byte(nil), macKey...)
		e.cfg.UnpinMacGen = macGen
		if bundleTransport != "" {
			e.cfg.BundleTransport = bundleTransport
		}
		if bundleDir != "" {
			e.cfg.BundleDir = bundleDir
		}
	} else {
		e.cfg.UnpinMacKey = nil
		e.cfg.UnpinMacGen = 0
	}
	ca := e.ca
	transport := e.cfg.bundleTransportMode()
	dir := e.cfg.BundleDir
	e.autoBypass.clear()
	e.mu.Unlock()
	if ca != nil {
		ca.setBundleTransport(transport, dir)
		ca.setShadowMac(macKey, macGen)
	}
}

func (c Config) upstreamPreconnectEnabled(hasShadowMac bool) bool {
	if c.UpstreamPreconnect != nil {
		return *c.UpstreamPreconnect
	}
	return hasShadowMac
}

func (c Config) upstreamMirrorEnabled(hasShadowMac bool) bool {
	if c.UpstreamMirror != nil {
		return *c.UpstreamMirror
	}
	return hasShadowMac
}

func (c Config) preconnectIdleTimeout() time.Duration {
	if c.PreconnectIdleMs > 0 {
		return time.Duration(c.PreconnectIdleMs) * time.Millisecond
	}
	return defaultPreconnectIdleTimeout
}

func (c Config) bundleTransportMode() string {
	if c.BundleTransport == "shm" && c.BundleDir != "" {
		return "shm"
	}
	return "ext"
}

// shouldSkipPreconnect avoids opening an upstream TLS connection ahead of HTTP parsing
// when the target host is covered by an enabled local responder/mock plugin, simulated
// disconnect, or path-level block rule (preserving zero-upstream-connect guarantees).
func (c Config) shouldSkipPreconnect(f flow, session string) bool {
	if c.Mode != "debug" {
		return false
	}
	for r := range c.rulesFor("block") {
		if !r.Enabled {
			continue
		}
		// Require an explicit host or IP scope so a path-only global block rule
		// (e.g. block "/local" on any host) does not disable preconnect globally.
		if r.Host == "" && r.IP == "" {
			continue
		}
		if r.App != "" && r.App != f.App {
			continue
		}
		if r.Host != "" && domain(r.Host) != domain(f.Host) {
			continue
		}
		if r.IP != "" && !net.ParseIP(r.IP).Equal(net.ParseIP(f.IP)) {
			continue
		}
		return true
	}
	if h := c.plugins; h != nil && session != "" {
		h.mu.RLock()
		defer h.mu.RUnlock()
		if h.session != session {
			return false
		}
		if g := h.network; g != nil && g.session == session && g.profile.DropPercent >= 100 {
			if (g.scope.App == "" || g.scope.App == f.App) &&
				(g.scope.Host == "" || domain(g.scope.Host) == domain(f.Host)) {
				return true
			}
		}
		for _, p := range h.list {
			if !p.saved.Enabled || len(p.pkg.Manifest.Contributes["responders"]) == 0 || p.saved.Scope.Host == "" {
				continue
			}
			sc := p.saved.Scope
			if (sc.App == "" || sc.App == f.App) &&
				domain(sc.Host) == domain(f.Host) {
				return true
			}
		}
	}
	return false
}
func domain(s string) string { return strings.ToLower(strings.TrimSuffix(strings.TrimSpace(s), ".")) }
func hostname(s string) string {
	if h, _, err := net.SplitHostPort(s); err == nil {
		return domain(h)
	}
	return domain(strings.Trim(s, "[]"))
}

// Rules have conjunctive conditions. Missing evidence never matches a condition.
func (r Rule) deep() bool {
	return r.Method != "" || r.Path != "" || r.Header != "" || r.Code != 0 || r.Action == "request" || r.Action == "response"
}

func (r Rule) matches(f flow, req *http.Request, code int) bool {
	if !r.Enabled || r.App != "" && r.App != f.App ||
		r.Host != "" && domain(r.Host) != domain(f.Host) ||
		r.IP != "" && !net.ParseIP(r.IP).Equal(net.ParseIP(f.IP)) {
		return false
	}
	if r.deep() && req == nil {
		return false
	}
	if r.Code != 0 && r.Code != code || r.Method != "" && !strings.EqualFold(req.Method, r.Method) ||
		r.Path != "" && req.URL.EscapedPath() != r.Path {
		return false
	}
	if r.Header != "" {
		name, value, _ := strings.Cut(r.Header, ":")
		headerName := strings.TrimSpace(name)
		want := strings.TrimSpace(value)
		matched := false
		if strings.EqualFold(headerName, "Host") {
			hosts := req.Header.Values("Host")
			if req.Host != "" {
				hosts = append([]string{req.Host}, hosts...)
			}
			for _, v := range hosts {
				if want == "" || strings.EqualFold(strings.TrimSpace(v), want) {
					matched = true
					break
				}
			}
		} else {
			for _, v := range req.Header.Values(headerName) {
				if want == "" || v == want {
					matched = true
					break
				}
			}
		}
		if !matched {
			return false
		}
	}
	return true
}

// Request decisions are stored as rewrites and use the same matching
// conditions as breakpoints, including during preconnect checks.
func (c *Config) rulesFor(action string) iter.Seq[*Rule] {
	return func(yield func(*Rule) bool) {
		for i := range c.Rules {
			r := &c.Rules[i]
			if r.Action == action && !yield(r) {
				return
			}
		}
		if action == "block" || action == "allow" {
			for i := range c.Scripts {
				r := &c.Scripts[i].Rule
				if r.Action == action && !yield(r) {
					return
				}
			}
		}
	}
}

func (c Config) match(f flow, req *http.Request, code int, actions ...string) *Rule {
	if c.Mode != "debug" {
		return nil
	}
	for _, action := range actions {
		for r := range c.rulesFor(action) {
			if r.matches(f, req, code) {
				return r
			}
		}
	}
	return nil
}
func (e *Engine) responseHooks(session string, f flow, req *http.Request, code int) (*Rule, *Script) {
	c, s, _ := e.config()
	if s != session {
		return nil, nil
	}
	return c.match(f, req, code, "response"), c.matchScript(f, req, code, "response")
}

func (e *Engine) record(f flow, session string) Exchange {
	return Exchange{Summary: Summary{ID: uid(), Session: session, At: time.Now().UnixMilli(), State: "连接中",
		Transport: f.Transport, Application: f.Application, ALPN: f.ALPN,
		Connection: f.Connection, TLSReason: f.TLSReason, Port: f.Port, Source: f.Source, App: f.App, IP: f.IP, Host: f.Host, Protocol: f.Protocol}}
}
func (x *Exchange) hit(r *Rule) {
	if r != nil {
		x.Hits = append(x.Hits, Hit{r.ID, r.Name, r.Action})
		x.RuleID, x.RuleName = r.ID, r.Name
		if r.Action == "block" {
			x.State = "已阻断"
		}
		if r.Action == "allow" {
			x.State = "已放行"
		}
	}
}
func (x Exchange) weight() int {
	n := len(x.Path)
	for _, f := range x.Findings {
		n += f.weight()
	}
	for _, run := range x.ScriptRuns {
		n += len(run.PluginID) + len(run.Name) + len(run.Action) + len(run.Result)
	}
	if x.DNS != nil {
		n += len(x.DNS.Name) + len(x.DNS.Type) + len(x.DNS.Code)
		for _, a := range x.DNS.Answers {
			n += len(a)
		}
	}
	for _, msg := range x.Messages {
		n += msg.weight()
	}
	for _, m := range []*Message{x.Request, x.Sent, x.Response, x.Delivered} {
		if m == nil {
			continue
		}
		n += len(m.Body) + len(m.URL)
		for _, fields := range []http.Header{m.Headers, m.Trailers} {
			for k, vs := range fields {
				n += len(k)
				for _, s := range vs {
					n += len(s)
				}
			}
		}
	}
	return n
}
func (e *Engine) put(x Exchange) {
	e.mu.Lock()
	defer e.mu.Unlock()
	// Late socket callbacks must not resurrect a stopped or deleted session.
	if e.current != nil && x.Session != e.session && !x.isReplay() {
		return
	}
	e.publishLocked(x)
}

func (e *Engine) publishLocked(x Exchange) {
	e.putLocked(x)
	if x.isReplay() && x.State != "发送中" && (e.recordings[x.Session] == nil || e.recordings[x.Session].stopped.Load()) {
		if saved, ok := e.rows[x.ID]; ok {
			x = saved
		}
		e.queueChangeLocked(x)
	}
}

// Long-running exchanges can outlive their slot in the bounded session.
// Progress or late responses must not reinsert a deleted or evicted row.
func (e *Engine) updateCapture(x Exchange) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if x.Session == e.session && e.cfg.Mode == "debug" {
		if _, found := e.rows[x.ID]; found {
			e.putLocked(x)
		} else if e.recordings[x.Session] != nil && x.State != "传输中" {
			x.describeRecord()
			if old, ok := e.passive.detached[x.ID]; ok {
				x.Scan, x.Findings, x.scanPhase = old.Scan, old.Findings, old.scanPhase
				x.Comment, x.Highlight = old.Comment, old.Highlight
			}
			if note, ok := e.recordings[x.Session].edited[x.ID]; ok {
				x.Comment, x.Highlight = note.Comment, note.Highlight
			}
			// Wake list readers even when the completed exchange no longer
			// has a working-set slot. Its identity and sort position remain.
			e.rev++
			x.changedAt = e.rev
			e.enqueueChecksLocked(&x, false)
			if x.Scan == "pending" {
				e.detachLocked(x)
			} else {
				e.passive.release(x.ID)
				e.writeRecordLocked(x)
			}
		}
	}
}

func (x *Exchange) describeRecord() {
	x.describeHistory()
	x.Partial = x.Source == jsonSource && x.Partial || x.incomplete()
}

func (e *Engine) putLocked(x Exchange) {
	x.describeRecord()
	old, existed := e.rows[x.ID]
	if existed {
		x.firstSeen = old.firstSeen
		x.writtenAt = old.writtenAt
		// A socket callback can have an older copy than the one the user annotated.
		x.Highlight, x.Comment = old.Highlight, old.Comment
		x.Scan, x.Findings, x.scanPhase = old.Scan, old.Findings, old.scanPhase
		e.used -= old.weight()
	} else {
		x.firstSeen = e.rev + 1
		e.order = append(e.order, x.ID)
	}
	e.enqueueChecksLocked(&x, false)
	e.rev++
	x.changedAt = e.rev
	e.recordProgressLocked(&x, old, existed)
	e.rows[x.ID] = x
	e.used += x.weight()
	e.trimLocked()
}

func (x *Exchange) incomplete() bool {
	for _, m := range []*Message{x.Request, x.Response, x.Sent, x.Delivered} {
		if m != nil && m.Partial {
			return true
		}
	}
	if x.MessageCount > len(x.Messages) {
		return true
	}
	for _, m := range x.Messages {
		if m.Partial {
			return true
		}
	}
	return false
}

func (e *Engine) trimLocked() {
	for len(e.order) > rowLimit || e.used > byteLimit {
		idx := -1
		for i, k := range e.order {
			if e.rows[k].Ticket == "" {
				idx = i
				break
			}
		}
		if idx < 0 {
			break
		}
		e.evictLocked(idx)
	}
}

func (e *Engine) evictLocked(idx int) {
	id := e.order[idx]
	e.detachLocked(e.rows[id])
	e.order = append(e.order[:idx], e.order[idx+1:]...)
	x := e.rows[id]
	if r := e.recordings[x.Session]; r != nil && (x.Comment != "" || x.Highlight != "") {
		r.rememberNote(x)
	}
	if x.Session == e.lastCapture && e.lastCapture != "" {
		e.captureDropped++
		if x.isReplay() {
			e.replayDropped++
		}
	}
	e.used -= x.weight()
	delete(e.rows, id)
	e.plugins.dropTags(id)
	e.pruneMomentsLocked(x.Session)
	e.dropped++
}
func (e *Engine) lookup(id string) (Exchange, bool) {
	e.mu.Lock()
	defer e.mu.Unlock()
	x, ok := e.rows[id]
	return x, ok
}
func (e *Engine) snapshotFor(rev int64, android bool) any {
	e.mu.Lock()
	if android {
		// The caller's revision is the delta it has actually published.
		// Keep only that base while its replacement is in flight, including
		// when a cancelled refresh asks for the same delta again.
		if rev == e.rev || rev == 0 {
			e.androidBase = querySnapshot{}
		} else if rev == e.androidView.revision {
			e.androidBase = e.androidView
		} else if rev != e.androidBase.revision {
			e.androidBase = querySnapshot{}
		}
	}
	if rev == e.rev {
		e.mu.Unlock()
		return nil
	}
	var view querySnapshot
	if android {
		view = querySnapshot{revision: e.rev, rows: make([]query.Row, len(e.order)), extensions: make(map[string]extensionRow, len(e.order))}
	}
	// Every revision carries current IDs in display order, so clients can drop
	// evictions/deletions without retaining a change log or re-parsing all rows.
	order := make([]string, 0, len(e.order))
	rows := []Summary{}
	for i := len(e.order) - 1; i >= 0; i-- {
		x := e.rows[e.order[i]]
		order = append(order, x.ID)
		if android {
			x.fillQueryRow(&view.rows[i])
			view.extensions[x.ID] = extensionRow{x.changedAt, x.Scan, x.Findings}
			x.DeliveredCode = view.rows[i].DeliveredCode
		}
		if rev == 0 || x.changedAt > rev {
			rows = append(rows, x.Summary)
		}
	}
	result := map[string]any{"Rev": e.rev, "HistoryRev": e.history.revision, "Session": e.session, "Order": order, "Rows": rows, "Dropped": e.dropped, "CaptureDropped": e.captureDropped, "Pending": len(e.pending)}
	if android {
		e.androidView = view
	}
	e.mu.Unlock()
	if android {
		result["Rows"] = view.project(rows, order)
	}
	return result
}
func (e *Engine) pause(ctx context.Context, x *Exchange, stage string, r *Rule) decision {
	e.mu.Lock()
	if job := e.control.active; job != nil && job.executing && job.plan.Action == "capture_stop" {
		e.mu.Unlock()
		return decision{Action: "切换模式，已终止"}
	}
	if ctx.Err() != nil || e.session != x.Session || len(e.pending) >= 32 || x.weight() > byteLimit/32 {
		e.mu.Unlock()
		return decision{Action: "已失效或超出等待上限"}
	}
	p := waiting{x.ID, make(chan decision, 1), ctx, time.Now().Add(e.timeout)}
	token := uid()
	e.pending[token] = p
	x.hit(r)
	x.Ticket, x.Deadline = token, p.deadline.UnixMilli()
	x.State = "等待请求"
	if stage == "response" {
		x.State = "等待响应"
	}
	e.putLocked(*x)
	e.mu.Unlock()
	timer := time.NewTimer(time.Until(p.deadline))
	defer timer.Stop()
	var d decision
	select {
	case d = <-p.answer:
	case <-ctx.Done():
		e.resolve(token, decision{Action: "连接已取消"})
		d = <-p.answer
	case <-timer.C:
		e.resolve(token, decision{Action: "等待超时，已终止"})
		d = <-p.answer
	}
	x.Ticket, x.Deadline = "", 0
	if stage == "request" {
		x.RequestAction = d.Action
	} else {
		x.ResponseAction = d.Action
	}
	return d
}
func (e *Engine) finishLocked(token string, p waiting, d decision) {
	delete(e.pending, token)
	x := e.rows[p.id]
	x.Ticket, x.Deadline = "", 0
	if x.State == "等待请求" {
		x.RequestAction = d.Action
	} else {
		x.ResponseAction = d.Action
	}
	x.State = d.Action
	e.putLocked(x)
	p.answer <- d
}
func (e *Engine) resolve(token string, d decision) error {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.resolveLocked(token, d)
}

func (e *Engine) resolveLocked(token string, d decision) error {
	p, ok := e.pending[token]
	if !ok {
		return fmt.Errorf("断点已失效")
	}
	if p.ctx.Err() != nil || !time.Now().Before(p.deadline) {
		if p.ctx.Err() != nil {
			d = decision{Action: "连接已取消"}
		} else {
			d = decision{Action: "等待超时，已终止"}
		}
		e.finishLocked(token, p, d)
		return fmt.Errorf("%s", d.Action)
	}
	if d.Edit != nil {
		row := e.rows[p.id]
		if err := validate(d.Edit, row.State == "等待请求"); err != nil {
			return err
		}
	}
	e.finishLocked(token, p, d)
	return nil
}

func (e *Engine) counters() *trafficCounters {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.traffic
}

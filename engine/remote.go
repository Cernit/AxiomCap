package main

import (
	"context"
	"crypto/rand"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"path/filepath"
	"slices"
	"sync"
	"time"

	"golang.org/x/net/netutil"
)

const (
	remoteLifetime = 30 * time.Minute
	pairLifetime   = 2 * time.Minute
	remoteSessions = 16
)

// Only the Android host can open the listener, select sessions or approve
// a request. A stopped server never resolves credentials against a new one.
type remoteControl struct {
	mu      sync.Mutex
	current *remoteServer
	closed  func()
}

type remoteServer struct {
	schemaRoot    string
	e             *Engine
	root, host    string
	link, pin     string
	pairUntil     time.Time
	window        string
	port          int
	expires       time.Time
	http          *http.Server
	timer         *time.Timer
	cancelElapsed func()
	// Protected by e.remote.mu. At most one pending or approved peer per role.
	peers  map[string]*remotePeer
	active map[net.Conn]*remotePeer
}

type remotePeer struct {
	// Keep the monotonic deadline too. ExpiresMs alone can move a pending
	// approval back into the future when the phone's wall clock is corrected.
	confirmUntil time.Time
	schemaRoot   string
	files        transferPool
	profile      string
	// Protected by Engine.mu. Starting a new session grants control, never record access.
	started   map[string]bool
	jobs      map[string]*captureJob
	mutations map[string]*mutationJob
	proposal  *mutationJob
	change    *configChange
	info      peerInfo
	token     string
	reader    readClient
	ctx       context.Context
	cancel    context.CancelFunc
}

// JNI receives a request id and a visual check code, never the bearer token.
type peerInfo struct {
	Address       string          `json:"address,omitempty"`
	Review        *mutationReview `json:"review,omitempty"`
	Mutations     []string        `json:"mutations,omitempty"`
	AnalysisTools []string        `json:"analysisTools,omitempty"`
	ConfigDomains []string        `json:"configDomains,omitempty"`
	ConfigAccess  string          `json:"configAccess,omitempty"`
	Change        *configChange   `json:"change,omitempty"`
	Controls      []string        `json:"controls,omitempty"`
	ID            string          `json:"id"`
	Client        string          `json:"client"`
	Code          string          `json:"code"`
	ExpiresMs     int64           `json:"expiresMs"`
	Sessions      []string        `json:"sessions,omitempty"`
	AllowStatus   bool            `json:"allowStatus"`
	QueryFields   []string        `json:"queryFields,omitempty"`
	DetailFields  []string        `json:"detailFields,omitempty"`
}

type remoteStatus struct {
	LAN         string          `json:"lan,omitempty"`
	Pin         string          `json:"pin,omitempty"`
	PairUntilMs int64           `json:"pairUntilMs,omitempty"`
	Audit       []mutationAudit `json:"audit,omitempty"`
	Window      string          `json:"window"`
	Port        int             `json:"port"`
	ExpiresMs   int64           `json:"expiresMs"`
	Peers       []peerInfo      `json:"peers"`
}

type remoteConnKey struct{}

func (e *Engine) remoteCommand(cmd command) (remoteStatus, error) {
	control := &e.remote
	control.mu.Lock()
	defer control.mu.Unlock()
	s := control.current
	if s != nil && (cmd.Op == "remoteStop" && (cmd.ID == "" || cmd.ID == s.window) || s.expired()) {
		s.stopLocked()
		s = nil
	}
	switch cmd.Op {
	case "remoteStart", "remoteStartLAN":
		if (cmd.Op == "remoteStartLAN") != (cmd.LAN != "") {
			return remoteStatus{}, errReadInvalid
		}
		if s != nil && s.link != cmd.LAN {
			return remoteStatus{}, errReadBusy
		}
		if s == nil {
			var err error
			s, err = e.startRemoteLocked(cmd.Path, cmd.LAN)
			if s != nil {
				s.schemaRoot = cmd.Out
			}
			if err != nil {
				return remoteStatus{}, err
			}
		}
	case "remotePairing":
		if s == nil || s.link == "" || cmd.ID != s.window {
			return remoteStatus{}, errReadMissing
		}
		s.openPairingLocked()
	case "remoteStandby":
		// Only a live local service for this exact listener may enable
		// background starts. Late intents cannot affect its successor.
		if s == nil || cmd.ID != s.window {
			return remoteStatus{}, errReadMissing
		}
		s.standbyLocked(cmd.Device)
	case "remoteApprove", "remoteRevoke":
		if s == nil {
			return remoteStatus{}, errReadMissing
		}
		p := s.findLocked(cmd.ID)
		if p == nil {
			return remoteStatus{}, errReadMissing
		}
		if cmd.Op == "remoteRevoke" {
			s.revokeLocked(p)
		} else {
			start := slices.Contains(cmd.Controls, "capture_start")
			if p.reader.grant != "" || len(cmd.IDs) == 0 && !start && cmd.ConfigAccess == "" && len(cmd.Mutations) == 0 && len(cmd.AnalysisTools) == 0 || len(cmd.IDs) > remoteSessions ||
				len(cmd.ConfigDomains) > 0 && cmd.ConfigAccess == "" || !validGrant(cmd.ConfigDomains, configDomains) ||
				cmd.ConfigAccess != "" && cmd.ConfigAccess != "read" && cmd.ConfigAccess != "edit" ||
				len(cmd.IDs) == 0 && !start && len(cmd.Controls) > 0 ||
				!validGrant(cmd.Controls, captureActions) || len(cmd.Controls) > 0 && cmd.Action != "capture_status" ||
				start != (cmd.Profile != "") || len(cmd.Profile) > 64 ||
				cmd.Action != "" && cmd.Action != "capture_status" {
				return remoteStatus{}, errReadInvalid
			}
			allowed := make(map[string]bool, len(cmd.IDs))
			for _, id := range cmd.IDs {
				if !recordID.MatchString(id) || allowed[id] {
					return remoteStatus{}, errReadInvalid
				}
				allowed[id] = true
			}
			if !validMutationGrant(cmd) || !validAnalysisGrant(cmd) {
				return remoteStatus{}, errReadInvalid
			}
			if !validGrant(cmd.QueryFields, queryFields) || !validGrant(cmd.DetailFields, detailFields) {
				return remoteStatus{}, errReadInvalid
			}
			p.schemaRoot = s.schemaRoot
			p.info.Mutations = slices.Clone(cmd.Mutations)
			p.info.AnalysisTools = slices.Clone(cmd.AnalysisTools)
			p.mutations = make(map[string]*mutationJob)
			p.info.ConfigDomains = slices.Clone(cmd.ConfigDomains)
			p.info.ConfigAccess = cmd.ConfigAccess
			p.info.Controls = slices.Clone(cmd.Controls)
			p.profile = cmd.Profile
			p.jobs = make(map[string]*captureJob)
			p.started = make(map[string]bool)
			p.info.QueryFields = slices.Clone(cmd.QueryFields)
			p.info.DetailFields = slices.Clone(cmd.DetailFields)
			p.info.Sessions = slices.Clone(cmd.IDs)
			p.info.AllowStatus = cmd.Action == "capture_status"
			p.info.ExpiresMs = s.expires.UnixMilli()
			p.reader = readClient{e: e, root: s.root, grant: uid(), sessions: allowed, allowStatus: p.info.AllowStatus,
				mutations: p.info.Mutations, tools: p.info.AnalysisTools, queryFields: slices.Clone(p.info.QueryFields), detailFields: slices.Clone(p.info.DetailFields)}
		}
	}
	var status remoteStatus
	if s != nil {
		status.Window, status.Port, status.ExpiresMs = s.window, s.port, s.expires.UnixMilli()
		if s.link != "" {
			status.LAN, status.Pin, status.PairUntilMs = s.link, s.pin, s.pairUntil.UnixMilli()
		}
		for _, role := range []string{"web", "mcp"} {
			if p := s.peerLocked(role); p != nil {
				info := p.info
				if len(info.Mutations) > 0 {
					e.mu.Lock()
					info.Review = p.reviewLocked()
					e.mu.Unlock()
				}
				if info.ConfigAccess == "edit" {
					e.mu.Lock()
					info.Change = p.changeLocked()
					e.mu.Unlock()
				}
				status.Peers = append(status.Peers, info)
			}
		}
	}
	// A phone user can inspect recent outcomes without reopening a listener.
	// Include expirations discovered while refreshing the peer list above.
	e.mu.Lock()
	status.Audit = slices.Clone(e.mutationLog)
	e.mu.Unlock()
	return status, nil
}

func validGrant(fields, allowed []string) bool {
	for i, field := range fields {
		if !slices.Contains(allowed, field) || slices.Contains(fields[:i], field) {
			return false
		}
	}
	return true
}

func (e *Engine) startRemoteLocked(root, link string) (*remoteServer, error) {
	if !filepath.IsAbs(root) {
		return nil, errReadInvalid
	}
	prefix := netip.MustParsePrefix("127.0.0.1/32")
	if link != "" {
		var err error
		prefix, err = remoteLANPrefix(link)
		if err != nil {
			return nil, err
		}
	}
	ln, err := net.Listen("tcp4", netip.AddrPortFrom(prefix.Addr(), 0).String())
	if err != nil {
		return nil, errors.New("无法监听指定地址，请检查网络和权限")
	}
	return e.serveRemoteLocked(root, ln, prefix, link != "")
}

func (e *Engine) serveRemoteLocked(root string, ln net.Listener, prefix netip.Prefix, lan bool) (*remoteServer, error) {
	s := &remoteServer{
		e: e, root: root, host: ln.Addr().String(), port: ln.Addr().(*net.TCPAddr).Port,
		window: uid(), expires: time.Now().Add(remoteLifetime),
		peers: make(map[string]*remotePeer), active: make(map[net.Conn]*remotePeer),
	}
	ln = remoteListener{netutil.LimitListener(ln, 12), s.expires}
	if lan {
		config, pin, err := remoteIdentity(prefix.Addr(), s.expires)
		if err != nil {
			_ = ln.Close()
			return nil, errors.New("无法创建本次局域网身份")
		}
		s.link, s.pin = prefix.String(), pin
		s.openPairingLocked()
		ln = tls.NewListener(subnetListener{ln, prefix}, config)
	}
	s.http = &http.Server{
		Handler: s, MaxHeaderBytes: 8192, ReadHeaderTimeout: 3 * time.Second,
		ReadTimeout: 5 * time.Second, WriteTimeout: 10 * time.Second,
		ErrorLog: log.New(io.Discard, "", 0),
		ConnContext: func(ctx context.Context, conn net.Conn) context.Context {
			return context.WithValue(ctx, remoteConnKey{}, conn)
		},
		ConnState: func(conn net.Conn, state http.ConnState) {
			if state == http.StateClosed {
				e.remote.mu.Lock()
				delete(s.active, conn)
				e.remote.mu.Unlock()
			}
		},
	}
	// One request per socket. A revoke can cut off even a partially written
	// response without ever closing the other client's next request.
	s.http.SetKeepAlivesEnabled(false)
	e.remote.current = s
	stop := func() {
		e.remote.mu.Lock()
		defer e.remote.mu.Unlock()
		if e.remote.current == s {
			s.stopLocked()
		}
	}
	s.timer = time.AfterFunc(remoteLifetime, stop)
	s.cancelElapsed = watchElapsed(time.Until(s.expires), stop)
	go func() {
		_ = s.http.Serve(ln)
		stop()
		// Re-read the current listener on Android, never tear down a
		// successor in response to a delayed close. No locks across JNI.
		if e.remote.closed != nil {
			e.remote.closed()
		}
	}()
	return s, nil
}

// After suspend, Accept can run before any timer callback. End Serve before
// starting TLS: a client that rejects an expired certificate never sends an
// HTTP request, so the normal request-time checks would not run.
type remoteListener struct {
	net.Listener
	deadline time.Time
}

func (l remoteListener) Accept() (net.Conn, error) {
	c, err := l.Listener.Accept()
	if err == nil && remoteExpired(l.deadline) {
		_ = c.Close()
		return nil, net.ErrClosed
	}
	return c, err
}

func remoteExpired(deadline time.Time) bool {
	now := time.Now()
	return !now.Before(deadline) || now.UnixMilli() >= deadline.UnixMilli()
}

func (s *remoteServer) expired() bool { return remoteExpired(s.expires) }

// Lock order is remote.mu then Engine.mu, as for revocation.
func (s *remoteServer) standbyLocked(d captureDevice) {
	s.e.mu.Lock()
	defer s.e.mu.Unlock()
	s.e.control.standby = d.Standby
	s.e.control.backgroundStart = d.Standby && d.BackgroundStart
}

func (s *remoteServer) stopLocked() {
	s.e.remote.current = nil
	s.standbyLocked(captureDevice{})
	s.timer.Stop()
	if s.cancelElapsed != nil {
		s.cancelElapsed()
	}
	for _, p := range s.peers {
		p.revokeControl()
		s.e.reads.dropAnalyses(p.reader.grant)
	}
	_ = s.http.Close()
}

func (s *remoteServer) revokeLocked(p *remotePeer) {
	delete(s.peers, p.info.Client)
	p.revokeControl()
	s.e.reads.dropAnalyses(p.reader.grant)
	for conn, owner := range s.active {
		if owner == p {
			_ = conn.Close()
		}
	}
}

func (s *remoteServer) peerLocked(role string) *remotePeer {
	p := s.peers[role]
	if p == nil {
		return nil
	}
	now := time.Now()
	if now.UnixMilli() >= p.info.ExpiresMs || p.reader.grant == "" && !now.Before(p.confirmUntil) {
		s.revokeLocked(p)
		return nil
	}
	return p
}

func (s *remoteServer) findLocked(id string) *remotePeer {
	for role := range s.peers {
		if p := s.peerLocked(role); p != nil && p.info.ID == id {
			return p
		}
	}
	return nil
}

type pairResponse struct {
	Token     string `json:"token"`
	Code      string `json:"code"`
	ExpiresMs int64  `json:"expiresMs"`
}

func (s *remoteServer) openPairingLocked() {
	s.pairUntil = time.Now().Add(pairLifetime)
	// Android suspend can advance the displayed wall deadline without
	// advancing Go's monotonic clock. Bound pairing by both, as in remoteExpired.
	if s.pairUntil.After(s.expires) || s.pairUntil.UnixMilli() > s.expires.UnixMilli() {
		s.pairUntil = s.expires
	}
}

func (s *remoteServer) pair(role, address string) (pairResponse, error) {
	s.e.remote.mu.Lock()
	defer s.e.remote.mu.Unlock()
	if s.e.remote.current != s || s.expired() {
		return pairResponse{}, errUnauthorized
	}
	if s.link != "" && address == "" {
		return pairResponse{}, errReadForbidden
	}
	if s.link != "" && remoteExpired(s.pairUntil) {
		return pairResponse{}, errPairingClosed
	}
	if s.peerLocked(role) != nil {
		return pairResponse{}, errReadBusy
	}
	n, err := rand.Int(rand.Reader, big.NewInt(1000000))
	if err != nil {
		return pairResponse{}, errReadBusy
	}
	ctx, cancel := context.WithCancel(context.Background())
	confirmUntil := time.Now().Add(pairLifetime)
	info := peerInfo{ID: uid(), Client: role, Code: fmt.Sprintf("%06d", n.Int64()),
		ExpiresMs: min(confirmUntil.UnixMilli(), s.expires.UnixMilli())}
	if s.link != "" {
		info.Address = address
	}
	p := &remotePeer{info: info, confirmUntil: confirmUntil, token: rand.Text(), ctx: ctx, cancel: cancel}
	s.peers[role] = p
	return pairResponse{p.token, info.Code, info.ExpiresMs}, nil
}

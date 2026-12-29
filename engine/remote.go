package main

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"net/netip"
	"path/filepath"
	"slices"
	"sync"
	"time"

	"dev.axiomcap/remote"
	"golang.org/x/net/netutil"
)

// Only Android may open a listener or accept a new computer. Pairings
// survive listener shutdown. Runtime objects (jobs, cursors, files) do not.
type remoteControl struct {
	space   transferSpace // shared by all pairings using the phone's storage
	mu      sync.Mutex
	current *remoteServer
	store   string
	trust   trustedComputers
	sign    func([]byte, []byte) ([]byte, error)
	changed func()
}

func (c *remoteControl) notify() {
	if c.changed != nil {
		c.changed()
	}
}

type remoteServer struct {
	e                                    *Engine
	root, schemaRoot, host, link, window string
	port                                 int
	http                                 *http.Server
	setup                                *setupServer
	// All protected by e.remote.mu. At most one outstanding comparison.
	pairing *pairing
	peers   map[string]*remotePeer // client SPKI fingerprint
	active  map[net.Conn]*remotePeer
}

type remotePeer struct {
	schemaRoot string
	files      transferPool
	info       peerInfo
	reader     readClient
	ctx        context.Context
	cancel     context.CancelFunc
	// Protected by Engine.mu.
	jobs      map[string]*captureJob
	mutations map[string]*mutationJob
	proposal  *mutationJob
	change    *configChange
}

type peerInfo struct {
	ID        string `json:"id"`
	Client    string `json:"client"`
	Address   string `json:"address,omitempty"`
	Code      string `json:"code,omitempty"`
	ExpiresMs int64  `json:"expiresMs,omitempty"`
}

// Android consumes queued work automatically, including while its Activity
// is closed. The ticket ties a callback to one exact operation.
type remoteTask struct {
	ID      string `json:"id"`
	Token   string `json:"token"`
	Action  string `json:"action"`
	Session string `json:"session,omitempty"`
	Domain  string `json:"domain,omitempty"`
}

type remoteStatus struct {
	Setup  *setupInfo      `json:"setup,omitempty"`
	LAN    string          `json:"lan,omitempty"`
	Audit  []mutationAudit `json:"audit,omitempty"`
	Window string          `json:"window"`
	Port   int             `json:"port"`
	Peers  []peerInfo      `json:"peers"`
	Tasks  []remoteTask    `json:"tasks,omitempty"`
}

type remoteConnKey struct{}

func (e *Engine) remoteCommand(cmd command) (remoteStatus, error) {
	c := &e.remote
	c.mu.Lock()
	defer c.mu.Unlock()
	if cmd.Out != "" && c.store == "" {
		if err := c.load(cmd.Out); err != nil {
			return remoteStatus{}, err
		}
	}
	s := c.current
	switch cmd.Op {
	case "remoteStart", "remoteStartLAN":
		if (cmd.Op == "remoteStartLAN") != (cmd.LAN != "") || !filepath.IsAbs(cmd.Path) || c.store == "" {
			return remoteStatus{}, errReadInvalid
		}
		if s != nil && s.link != cmd.LAN {
			return remoteStatus{}, errReadBusy
		}
		if s == nil {
			var err error
			s, err = e.startRemoteLocked(cmd)
			if err != nil {
				return remoteStatus{}, err
			}
		}
	case "remoteStop":
		if s != nil && (cmd.ID == "" || cmd.ID == s.window) {
			s.stopLocked()
			s = nil
		}
	case "remoteStandby":
		if s == nil || cmd.ID != s.window {
			return remoteStatus{}, errReadMissing
		}
		s.standbyLocked(cmd.Device)
	case "remoteApprove":
		if s == nil {
			return remoteStatus{}, errReadMissing
		}
		if err := s.approveLocked(cmd.ID); err != nil {
			return remoteStatus{}, err
		}
	case "remoteRevoke":
		if err := c.forgetLocked(cmd.ID); err != nil {
			return remoteStatus{}, err
		}
	}
	var status remoteStatus
	if s != nil {
		status.Window, status.Port, status.LAN = s.window, s.port, s.link
		if s.setup != nil {
			status.Setup = &s.setup.info
		}
		if p := s.pendingLocked(); p != nil && p.info.Code != "" {
			status.Peers = append(status.Peers, p.info)
		}
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	for _, device := range c.trust.PCs {
		info := device.peerInfo
		if s != nil {
			if p := s.peers[device.Key]; p != nil {
				info.Address = p.info.Address
				p.expireMutationLocked()
				if j := p.proposal; j != nil && j.result.State == "pending" {
					status.Tasks = append(status.Tasks, remoteTask{ID: info.ID, Token: j.ticket, Action: j.result.Action, Session: j.result.Session})
				}
				if change := p.changeLocked(); change != nil && change.State == "pending" {
					status.Tasks = append(status.Tasks, remoteTask{ID: info.ID, Token: change.ID, Action: "config_apply", Domain: change.Domain})
				}
			}
		}
		status.Peers = append(status.Peers, info)
	}
	status.Audit = slices.Clone(e.mutationLog)
	return status, nil
}

func (e *Engine) startRemoteLocked(cmd command) (*remoteServer, error) {
	prefix := netip.MustParsePrefix("127.0.0.1/32")
	if cmd.LAN != "" {
		var err error
		prefix, err = remoteLANPrefix(cmd.LAN)
		if err != nil {
			return nil, err
		}
	}
	leaf, err := e.remote.certificate(cmd.Data)
	if err != nil {
		return nil, errors.New("无法使用远程连接密钥")
	}
	c := &e.remote
	if key := remote.ID(leaf.Leaf); c.trust.Phone != key {
		// A regenerated phone key must never inherit another identity's trust.
		if err := c.save(trustedComputers{Phone: key}); err != nil {
			return nil, err
		}
	}
	ln, err := listenRemote(prefix.Addr(), remote.Port)
	if err != nil {
		return nil, errors.New("无法监听指定地址，请检查网络和权限")
	}
	s := &remoteServer{e: e, root: cmd.Path, schemaRoot: cmd.Out, host: ln.Addr().String(), link: cmd.LAN, port: ln.Addr().(*net.TCPAddr).Port,
		window: uid(), peers: make(map[string]*remotePeer), active: make(map[net.Conn]*remotePeer)}
	for _, pc := range c.trust.PCs {
		s.attachLocked(pc)
	}
	ln = netutil.LimitListener(ln, 12)
	if cmd.LAN != "" {
		ln = subnetListener{ln, prefix}
	}
	// Unrecognized keys may only begin a visual comparison. The TLS stack
	// verifies possession, and authorization is checked on every request.
	ln = tls.NewListener(ln, &tls.Config{
		MinVersion: tls.VersionTLS13, SessionTicketsDisabled: true,
		Certificates: []tls.Certificate{leaf}, ClientAuth: tls.RequireAnyClientCert,
		VerifyConnection: func(cs tls.ConnectionState) error { return remote.Verify(cs, x509.ExtKeyUsageClientAuth, "") },
	})
	s.http = &http.Server{
		Handler: s, MaxHeaderBytes: 8192, ReadHeaderTimeout: 3 * time.Second,
		ReadTimeout: 5 * time.Second, WriteTimeout: 10 * time.Second, IdleTimeout: 30 * time.Second,
		ErrorLog: log.New(io.Discard, "", 0),
		ConnContext: func(ctx context.Context, conn net.Conn) context.Context {
			return context.WithValue(ctx, remoteConnKey{}, conn)
		},
		ConnState: func(conn net.Conn, state http.ConnState) {
			// A subsequent request on an idle connection always rechecks trust.
			if state == http.StateIdle || state == http.StateClosed {
				c.mu.Lock()
				delete(s.active, conn)
				c.mu.Unlock()
			}
		},
	}
	c.current = s
	if cmd.LAN != "" {
		s.startSetupLocked(prefix, cmd.APK)
	}
	s.standbyLocked(captureDevice{BackgroundStart: cmd.Device.BackgroundStart})
	go func() {
		_ = s.http.Serve(ln)
		c.mu.Lock()
		if c.current == s {
			s.stopLocked()
		}
		c.mu.Unlock()
		c.notify()
	}()
	return s, nil
}

func (s *remoteServer) attachLocked(pc trustedPC) {
	ctx, cancel := context.WithCancel(context.Background())
	s.peers[pc.Key] = &remotePeer{info: pc.peerInfo, ctx: ctx, cancel: cancel, schemaRoot: s.schemaRoot,
		reader:    readClient{e: s.e, root: s.root, clientID: uid()},
		mutations: make(map[string]*mutationJob), jobs: make(map[string]*captureJob)}
}

// Lock order is remote.mu then Engine.mu.
func (s *remoteServer) standbyLocked(d captureDevice) {
	s.e.mu.Lock()
	defer s.e.mu.Unlock()
	s.e.control.standby = d.Standby
	// The optional foreground service keeps the listener reachable. Whether
	// Android allows starting capture is a separate, window-scoped fact.
	s.e.control.backgroundStart = d.BackgroundStart
}

func (s *remoteServer) stopLocked() {
	s.e.remote.current = nil
	if s.setup != nil {
		_ = s.setup.http.Close()
	}
	s.standbyLocked(captureDevice{})
	for _, p := range s.peers {
		p.revokeControl()
		s.e.reads.dropAnalyses(p.reader.clientID)
	}
	_ = s.http.Close()
}

func (s *remoteServer) revokeLocked(key string) {
	p := s.peers[key]
	delete(s.peers, key)
	p.revokeControl()
	s.e.reads.dropAnalyses(p.reader.clientID)
	for conn, owner := range s.active {
		if owner == p {
			_ = conn.Close()
		}
	}
}

func (s *remoteServer) findLocked(id string) *remotePeer {
	for _, p := range s.peers {
		if p.info.ID == id {
			return p
		}
	}
	return nil
}

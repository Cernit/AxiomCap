package main

import (
	"context"
	"embed"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"strings"
	"time"

	"dev.axiomcap/engine/internal/workspace"
	"dev.axiomcap/remote"
)

//go:embed remote_web/*
var remoteWeb embed.FS

var (
	errUnauthorized = errors.New("unauthorized")

	errNeedsDevice = errors.New("needs_device_action")
)

func remoteError(w http.ResponseWriter, err error) {
	var status int
	switch err {
	case errReadInvalid, errReadScope:
		status = http.StatusBadRequest
	case errUnauthorized:
		status = http.StatusUnauthorized
	case errReadForbidden, errNeedsDevice:
		status = http.StatusForbidden
	case errReadMissing:
		status = http.StatusNotFound
	case errStaleSession, errReadRevision, errReadCursor, errReadActive, errReadClosing, errConfirmation:
		status = http.StatusConflict
	case errReadBusy:
		status = http.StatusTooManyRequests
	case errReadDamaged, errStorage, errStorageLow, errOutputLimit:
		status = http.StatusUnprocessableEntity
	case context.Canceled, context.DeadlineExceeded, errMutationTimeout:
		status, err = http.StatusRequestTimeout, errMutationTimeout
	default:
		// Never return a file, socket or decoder error to a remote caller.
		status, err = http.StatusInternalServerError, errors.New("internal_error")
	}
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]string{"error": err.Error()})
}

func (s *remoteServer) authorize(r *http.Request) (*remotePeer, error) {
	c := &s.e.remote
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.current != s {
		return nil, errUnauthorized
	}
	key := remote.ID(r.TLS.PeerCertificates[0])
	p := s.peers[key]
	if p == nil {
		if pending := s.pendingLocked(); pending != nil && pending.key == key && pending.info.Code != "" {
			return nil, errNeedsDevice
		}
		return nil, errUnauthorized
	}
	p.info.Address, _, _ = net.SplitHostPort(r.RemoteAddr)
	s.active[r.Context().Value(remoteConnKey{}).(net.Conn)] = p
	return p, nil
}

func (s *remoteServer) forget(r *http.Request, p *remotePeer) error {
	c := &s.e.remote
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.current != s || p.revoked() {
		return errUnauthorized
	}
	// Let this one request receive its receipt. Subsequent requests must
	// authenticate against the updated trust list, including on this socket.
	delete(s.active, r.Context().Value(remoteConnKey{}).(net.Conn))
	return c.forgetLocked(p.info.ID)
}

func (s *remoteServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	h := w.Header()
	h.Set("Cache-Control", "no-store")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("Referrer-Policy", "same-origin")
	h.Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
	h.Set("Content-Type", "application/json")
	if r.TLS == nil || len(r.TLS.PeerCertificates) != 1 || r.Host != s.host || r.RequestURI != r.URL.Path ||
		len(r.Header.Values("Origin")) != 0 || len(r.Header.Values("Authorization")) != 0 {
		remoteError(w, errReadForbidden)
		return
	}
	var peer *remotePeer
	var authErr error
	if r.URL.Path != "/v1/pair" {
		peer, authErr = s.authorize(r)
	}
	if r.Method == http.MethodGet && peer != nil {
		serveRemoteWeb(w, r.URL.Path)
		return
	}
	media, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if r.Method != http.MethodPost || media != "application/json" || len(r.Header.Values("Content-Type")) != 1 {
		remoteError(w, errReadInvalid)
		return
	}
	// Consume even denied requests within a small bound. Otherwise closing
	// an unread socket can reset a valid 401/403 response.
	limit := int64(maxReadInput)
	if peer != nil {
		limit = int64(remote.InputLimit(strings.TrimPrefix(r.URL.Path, "/v1/")))
	}
	raw, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
	if err != nil {
		remoteError(w, errReadInvalid)
		return
	}
	if authErr != nil {
		remoteError(w, authErr)
		return
	}
	if peer == nil {
		var q remote.PairRequest
		if !decodeRead(raw, &q) {
			remoteError(w, errReadInvalid)
			return
		}
		pair, err := s.pair(r, q)
		if err != nil {
			remoteError(w, err)
			return
		}
		if pair.ExpiresMs != 0 {
			s.e.remote.notify()
		}
		_ = json.NewEncoder(w).Encode(pair)
		return
	}
	if r.URL.Path == "/v1/unpair" {
		if !decodeRead(raw, &struct{}{}) {
			remoteError(w, errReadInvalid)
			return
		}
		if err := s.forget(r, peer); err != nil {
			remoteError(w, err)
			return
		}
		w.Header().Set("Connection", "close")
		_ = json.NewEncoder(w).Encode(struct{}{})
		s.e.remote.notify()
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cancel()
	stop := context.AfterFunc(peer.ctx, cancel)
	defer stop()
	result, err := peer.remoteOperation(ctx, r.URL.Path, raw)
	if err == nil {
		if control, ok := result.(controlResult); ok && control.State == "pending" && r.Header.Get("Prefer") == "wait=3" {
			result = peer.waitControl(ctx, control, 3*time.Second)
		}
		// Wake Android outside engine locks. Neither the remote screen nor
		// a periodic status poll is needed to finish writes.
		if job, ok := result.(mutationResult); ok && job.State == "pending" || r.URL.Path == "/v1/config_apply" {
			s.e.remote.notify()
		}
	}
	if peer.ctx.Err() != nil {
		remoteError(w, errUnauthorized)
	} else if ctx.Err() != nil {
		remoteError(w, ctx.Err())
	} else if err != nil {
		remoteError(w, err)
	} else {
		_ = json.NewEncoder(w).Encode(result)
	}
}

type remoteCapabilities struct {
	ConfigDomains          []string `json:"configDomains,omitempty"`
	PacketRecording        bool     `json:"packetRecording"`
	Standby                bool     `json:"standby"`
	StartRequiresWorkspace bool     `json:"startRequiresWorkspace"`
	readCapabilities
	APIVersion string `json:"apiVersion"`
}

// This is the complete network allowlist. Neither the JNI command type nor
// any caller-selected path or identity is accepted here.
func (p *remotePeer) remoteOperation(ctx context.Context, path string, raw []byte) (any, error) {
	c := p.reader
	switch path {
	case "/v1/capabilities", "/v1/capture_status":
		if !decodeRead(raw, &struct{}{}) {
			return nil, errReadInvalid
		}
		if path == "/v1/capture_status" {
			return c.captureStatus()
		}
		caps := c.capabilities()
		caps.Operations = append(caps.Operations, "config_get", "config_preview", "config_apply", "files_stage", "files_read", "operations_get")
		caps.Operations = append(caps.Operations, "capture_preflight", "capture_apps")
		caps.Operations = append(caps.Operations, captureActions...)
		caps.Operations = append(caps.Operations, mutationActions...)
		c.e.mu.Lock()
		defer c.e.mu.Unlock()
		return remoteCapabilities{ConfigDomains: configDomains, readCapabilities: caps, APIVersion: "v1", PacketRecording: true,
			Standby: c.e.control.standby, StartRequiresWorkspace: c.e.control.requiresWorkspace()}, nil
	case "/v1/config_get", "/v1/config_preview", "/v1/config_apply":
		return p.configOperation(path, raw)
	case "/v1/capture_apps":
		var q struct {
			Query   string `json:"query"`
			ByLabel bool   `json:"byLabel"`
		}
		if !decodeRead(raw, &q) || q.Query == "" || !safeLabel(q.Query, 80) && (q.ByLabel || len(q.Query) > 255 || !workspace.ValidPackage(q.Query)) {
			return nil, errReadInvalid
		}
		return p.inspectCapture(ctx, inspectionPlan{Action: "capture_apps", Query: q.Query, ByLabel: q.ByLabel})
	case "/v1/capture_preflight":
		var opts remote.PacketOptions
		if !decodeRead(raw, &opts) || !opts.Valid() {
			return nil, errReadInvalid
		}
		return p.inspectCapture(ctx, inspectionPlan{Action: "capture_preflight", packets: packetChoiceFor(opts)})
	case "/v1/capture_start":
		var start struct {
			ID string `json:"operationId"`
			remote.PacketOptions
		}
		if !decodeRead(raw, &start) || !start.PacketOptions.Valid() {
			return nil, errReadInvalid
		}
		return p.submitControl("capture_start", controlRequest{ID: start.ID, packets: packetChoiceFor(start.PacketOptions)})
	case "/v1/operations_get":
		var key struct {
			ID string `json:"operationId"`
		}
		if !decodeRead(raw, &key) {
			return nil, errReadInvalid
		}
		return p.operation(key.ID)
	case "/v1/capture_pause", "/v1/capture_resume", "/v1/capture_stop":
		var target struct {
			ID      string `json:"operationId"`
			Session string `json:"sessionId"`
		}
		if !decodeRead(raw, &target) {
			return nil, errReadInvalid
		}
		return p.submitControl(strings.TrimPrefix(path, "/v1/"), controlRequest{ID: target.ID, Session: target.Session})
	case "/v1/capture_mark":
		var q struct {
			ID      string `json:"operationId"`
			Session string `json:"sessionId"`
			Label   string `json:"label"`
		}
		if !decodeRead(raw, &q) {
			return nil, errReadInvalid
		}
		return p.submitControl("capture_mark", controlRequest{ID: q.ID, Session: q.Session, Label: q.Label})
	case "/v1/files_stage":
		q := stageChunk{Offset: -1} // offset is required even for the first chunk
		if !decodeRequest(raw, &q, maxChunkInput) || q.Offset < 0 {
			return nil, errReadInvalid
		}
		return p.stage(q)
	case "/v1/files_read":
		q := readChunk{Offset: -1}
		if !decodeRead(raw, &q) || q.Offset < 0 {
			return nil, errReadInvalid
		}
		return p.download(q)
	case "/v1/plugin_configure":
		return callRequest(ctx, raw, remote.InputLimit("plugin_configure"), p.requestPlugin)
	case "/v1/schema_list":
		if !decodeRead(raw, &struct{}{}) {
			return nil, errReadInvalid
		}
		return p.listSchemas()
	case "/v1/schema_import":
		return callRead(ctx, raw, p.requestSchemaImport)
	case "/v1/schema_select", "/v1/schema_remove":
		var q schemaTarget
		if !decodeRead(raw, &q) || q.Group == nil {
			return nil, errReadInvalid
		}
		return p.requestSchema(ctx, strings.TrimPrefix(path, "/v1/"), q.schemaRequest, *q.Group, nil)
	case "/v1/pending_resolve":
		return callRead(ctx, raw, p.requestResolve)
	case "/v1/records_replay":
		return callRead(ctx, raw, p.requestReplay)
	case "/v1/session_delete":
		return callRead(ctx, raw, p.requestDelete)
	case "/v1/session_import":
		return callRead(ctx, raw, p.requestImport)
	case "/v1/session_export":
		var q exportRequest
		if !decodeRequest(raw, &q, maxMutationInput) {
			return nil, errReadInvalid
		}
		return p.requestExport(ctx, q)
	case "/v1/records_annotate":
		var q annotationRequest
		if !decodeRequest(raw, &q, maxMutationInput) {
			return nil, errReadInvalid
		}
		return c.annotateRecords(p, q)
	default:
		if op, ok := strings.CutPrefix(path, "/v1/"); ok {
			return c.readOperation(ctx, op, raw)
		}
		return nil, errReadMissing
	}
}

func serveRemoteWeb(w http.ResponseWriter, path string) {
	var mimeType string
	switch path {
	case "/":
		path, mimeType = "/index.html", "text/html"
	case "/app.css":
		mimeType = "text/css"
	case "/app.js", "/capture.js", "/config.js", "/messages.js", "/extensions.js", "/mutations.js", "/tools.js", "/repeater.js", "/workspace.js":
		mimeType = "text/javascript"
	default:
		remoteError(w, errReadMissing)
		return
	}
	data, err := remoteWeb.ReadFile("remote_web" + path)
	if err != nil {
		remoteError(w, errReadMissing)
		return
	}
	w.Header().Set("Content-Type", mimeType+"; charset=utf-8")
	_, _ = w.Write(data)
}

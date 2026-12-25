package main

import (
	"context"
	"crypto/subtle"
	"embed"
	"encoding/json"
	"errors"
	"io"
	"mime"
	"net"
	"net/http"
	"strings"
	"time"
)

//go:embed remote_web/*
var remoteWeb embed.FS

var (
	errUnauthorized  = errors.New("unauthorized")
	errPairingClosed = errors.New("pairing_closed")
	errNeedsDevice   = errors.New("needs_device_action")
)

func remoteError(w http.ResponseWriter, err error) {
	var status int
	switch err {
	case errReadInvalid, errReadScope:
		status = http.StatusBadRequest
	case errUnauthorized:
		status = http.StatusUnauthorized
	case errReadForbidden, errNeedsDevice, errPairingClosed:
		status = http.StatusForbidden
	case errReadMissing:
		status = http.StatusNotFound
	case errStaleSession, errReadRevision, errReadCursor, errReadActive, errReadClosing, errConfirmation:
		status = http.StatusConflict
	case errReadBusy:
		status = http.StatusTooManyRequests
	case errReadDamaged, errStorage, errOutputLimit:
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

func (s *remoteServer) authorize(r *http.Request, role string) (*remotePeer, error) {
	s.e.remote.mu.Lock()
	defer s.e.remote.mu.Unlock()
	p := s.peerLocked(role)
	addr, _, _ := net.SplitHostPort(r.RemoteAddr)
	if s.e.remote.current != s || s.expired() || p == nil || s.link != "" && addr != p.info.Address || len(r.Header.Values("Authorization")) != 1 ||
		subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+p.token)) != 1 {
		return nil, errUnauthorized
	}
	if p.reader.grant == "" {
		return nil, errNeedsDevice
	}
	s.active[r.Context().Value(remoteConnKey{}).(net.Conn)] = p
	return p, nil
}

func (s *remoteServer) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	h := w.Header()
	h.Set("Cache-Control", "no-store")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("Referrer-Policy", "same-origin")
	h.Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
	h.Set("Content-Type", "application/json")
	scheme := "http://"
	if s.link != "" {
		scheme = "https://"
	}
	if (s.link != "") != (r.TLS != nil) || r.Host != s.host || r.RequestURI != r.URL.Path {
		remoteError(w, errReadForbidden)
		return
	}
	role := "mcp"
	if origins := r.Header.Values("Origin"); len(origins) != 0 {
		if len(origins) != 1 || origins[0] != scheme+s.host {
			remoteError(w, errReadForbidden)
			return
		}
		role = "web"
	}
	if r.Method == http.MethodGet {
		serveRemoteWeb(w, r.URL.Path)
		return
	}
	media, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if r.Method != http.MethodPost || media != "application/json" || len(r.Header.Values("Content-Type")) != 1 {
		remoteError(w, errReadInvalid)
		return
	}
	// Register the socket before the body arrives so revocation interrupts
	// slow uploads. Even on a denied read, consume the bounded request before
	// replying: closing with unread TCP data can reset a valid 401/403 reply.
	var peer *remotePeer
	var authErr error
	if r.URL.Path != "/v1/pair" {
		peer, authErr = s.authorize(r, role)
	}
	limit := int64(maxReadInput)
	if authErr == nil && peer != nil && peer.info.ConfigAccess == "edit" && len(peer.info.ConfigDomains) > 0 && r.URL.Path == "/v1/config_preview" {
		limit = maxConfigInput
	}
	if authErr == nil && peer != nil {
		if op, ok := strings.CutPrefix(r.URL.Path, "/v1/"); ok && peer.reader.canUseTool(op) {
			limit = int64(toolInputLimit(op))
		}
		switch r.URL.Path {
		case "/v1/records_annotate", "/v1/session_export":
			if peer.permits(strings.TrimPrefix(r.URL.Path, "/v1/")) {
				limit = maxMutationInput
			}
		case "/v1/files_stage":
			if peer.canUpload() {
				limit = maxChunkInput
			}
		}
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
		var q struct {
			Client string `json:"client"`
		}
		if !decodeRead(raw, &q) || q.Client != role {
			remoteError(w, errReadInvalid)
			return
		}
		addr, _, _ := net.SplitHostPort(r.RemoteAddr)
		pair, err := s.pair(role, addr)
		if err != nil {
			remoteError(w, err)
			return
		}
		_ = json.NewEncoder(w).Encode(pair)
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), 5*time.Second)
	defer cancel()
	stop := context.AfterFunc(peer.ctx, cancel)
	defer stop()
	result, err := peer.remoteOperation(ctx, r.URL.Path, raw)
	if peer.ctx.Err() != nil || s.expired() {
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
	Standby                bool     `json:"standby"`
	StartRequiresWorkspace bool     `json:"startRequiresWorkspace"`
	readCapabilities
	APIVersion string `json:"apiVersion"`
	ExpiresMs  int64  `json:"expiresMs"`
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
			if !c.allowStatus {
				return nil, errReadForbidden
			}
			c.e.mu.Lock()
			defer c.e.mu.Unlock()
			return p.projectLocked(c.e.publishedLocked()), nil
		}
		caps := c.capabilities()
		if p.info.ConfigAccess != "" {
			caps.Operations = append(caps.Operations, "config_get")
			if p.info.ConfigAccess == "edit" {
				caps.Operations = append(caps.Operations, "config_preview", "config_apply")
			}
		}
		if len(p.info.Controls) > 0 {
			caps.Operations = append(caps.Operations, p.info.Controls...)
		}
		caps.Operations = append(caps.Operations, p.info.Mutations...)
		if p.canUpload() {
			caps.Operations = append(caps.Operations, "files_stage")
		}
		if p.permits("session_export") {
			caps.Operations = append(caps.Operations, "files_read")
		}
		if len(p.info.Controls) > 0 || len(p.info.Mutations) > 0 {
			caps.Operations = append(caps.Operations, "operations_get")
		}
		c.e.mu.Lock()
		defer c.e.mu.Unlock()
		return remoteCapabilities{ConfigDomains: p.info.ConfigDomains, readCapabilities: caps, APIVersion: "v1", ExpiresMs: p.info.ExpiresMs,
			Standby: c.e.control.standby, StartRequiresWorkspace: c.e.control.requiresWorkspace()}, nil
	case "/v1/config_get", "/v1/config_preview", "/v1/config_apply":
		return p.configOperation(path, raw)
	case "/v1/capture_start", "/v1/operations_get":
		var key struct {
			ID string `json:"operationId"`
		}
		if !decodeRead(raw, &key) {
			return nil, errReadInvalid
		}
		if path == "/v1/operations_get" {
			return p.operation(key.ID)
		}
		return p.submitControl("capture_start", controlRequest{ID: key.ID})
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
		var q controlRequest
		if !decodeRead(raw, &q) {
			return nil, errReadInvalid
		}
		return p.submitControl("capture_mark", q)
	case "/v1/sessions_list":
		return callRead(ctx, raw, c.listSessions)
	case "/v1/files_stage":
		if !p.canUpload() {
			return nil, errReadForbidden
		}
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
	case "/v1/records_list":
		return callRead(ctx, raw, c.listRecords)
	case "/v1/records_messages":
		return callRead(ctx, raw, c.readMessages)
	case "/v1/records_tags":
		return callRead(ctx, raw, c.readTags)
	case "/v1/records_checks":
		return callRead(ctx, raw, c.readChecks)
	case "/v1/records_analyze":
		return callRead(ctx, raw, c.analyzeRecords)
	case "/v1/records_get":
		return callRead(ctx, raw, c.getRecord)
	case "/v1/records_inspect":
		return callRead(ctx, raw, c.inspectRecord)
	case "/v1/records_compare":
		return callRead(ctx, raw, c.compareRecords)
	case "/v1/bytes_transform", "/v1/bytes_smart_decode", "/v1/protobuf_types", "/v1/records_protobuf",
		"/v1/rules_preview", "/v1/scripts_check", "/v1/scripts_test", "/v1/plugin_actions",
		"/v1/plugin_tool", "/v1/plugin_transform", "/v1/plugin_inspect", "/v1/plugin_session":
		return c.analysisTool(ctx, strings.TrimPrefix(path, "/v1/"), raw)
	default:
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
	case "/app.js", "/capture.js", "/config.js", "/messages.js", "/extensions.js", "/mutations.js", "/tools.js":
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

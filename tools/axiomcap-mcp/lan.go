package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/http/httptrace"
	"net/netip"
	"regexp"
	"strings"
	"sync/atomic"
	"time"

	"dev.axiomcap/remote"
	zeroconf "github.com/libp2p/zeroconf/v2"
)

var (
	errIdentity     = remote.ErrIdentity
	errLocalKey     = errors.New("本机密钥不可用")
	errVersion      = errors.New("version_mismatch")
	errUnauthorized = errors.New("unauthorized")
	errNeedsDevice  = errors.New("needs_device_action")
	errPair         = errors.New("pair_required")
	unavailable     = errors.New("device_unavailable")
)

// The destination comes only from the local CLI or paired device store.
// No system proxy, redirects, DNS resolution or cleartext fallback.
func endpointAddress(address string) (string, error) {
	ap, err := netip.ParseAddrPort(address)
	if err != nil {
		ip, e := netip.ParseAddr(address)
		if e != nil {
			return "", errors.New("请输入手机的私有 IPv4 地址或 127.0.0.1，可带端口")
		}
		ap = netip.AddrPortFrom(ip, remote.Port)
	}
	if !ap.Addr().Is4() || !(ap.Addr().IsPrivate() || ap.Addr() == netip.MustParseAddr("127.0.0.1")) || ap.Port() == 0 {
		return "", errors.New("只支持局域网 IPv4 和 ADB 回环地址")
	}
	return ap.String(), nil
}

type endpoint struct {
	origin string
	client http.Client
}

func target(address, pin string, cert tls.Certificate) *endpoint {
	return newEndpoint(address, pin, &tls.Config{Certificates: []tls.Certificate{cert}})
}

func newEndpoint(address, pin string, config *tls.Config) *endpoint {
	config.MinVersion = tls.VersionTLS13
	// The remote identity is the paired public key and can move IP.
	config.InsecureSkipVerify = true
	config.VerifyConnection = func(cs tls.ConnectionState) error {
		return remote.Verify(cs, x509.ExtKeyUsageServerAuth, pin)
	}
	return &endpoint{
		origin: "https://" + address,
		client: http.Client{
			Timeout: 12 * time.Second,
			Transport: &http.Transport{
				TLSClientConfig: config, DisableCompression: true, MaxConnsPerHost: 12,
				DialContext:         (&net.Dialer{Timeout: 2 * time.Second}).DialContext,
				TLSHandshakeTimeout: 4 * time.Second, IdleConnTimeout: 20 * time.Second,
			},
			CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
		},
	}
}

// Keep only the stage of a failed exchange. Socket errors can contain
// private addresses and URLs and must not reach the agent.
type transportFailure struct {
	dial, handshake, connected, reused, timeout bool
}

func (*transportFailure) Error() string { return unavailable.Error() }
func (*transportFailure) Unwrap() error { return unavailable }

func (e *endpoint) request(ctx context.Context, method, path string, data []byte) (*http.Response, error) {
	var dial, handshake, connected, reused atomic.Bool
	trace := &httptrace.ClientTrace{
		ConnectStart:      func(_, _ string) { dial.Store(true) },
		TLSHandshakeStart: func() { handshake.Store(true) },
		GotConn: func(info httptrace.GotConnInfo) {
			connected.Store(true)
			reused.Store(info.Reused)
		},
	}
	req, err := http.NewRequestWithContext(httptrace.WithClientTrace(ctx, trace), method, e.origin+path, bytes.NewReader(data))
	if err != nil {
		return nil, unavailable
	}
	if method == http.MethodPost {
		req.Header.Set("Content-Type", "application/json")
		if captureWrite(strings.TrimPrefix(path, "/v1/")) || path == "/v1/operations_get" {
			// Older phones can ignore this and reply pending as before.
			req.Header.Set("Prefer", "wait=3")
		}
	}
	resp, err := e.client.Do(req)
	if errors.Is(err, errIdentity) {
		return nil, errIdentity
	}
	if errors.Is(err, errPair) {
		return nil, errPair
	}
	if errors.Is(err, errLocalKey) {
		return nil, errLocalKey
	}
	if err != nil {
		netErr, ok := errors.AsType[net.Error](err)
		return nil, &transportFailure{
			dial: dial.Load(), handshake: handshake.Load(), connected: connected.Load(), reused: reused.Load(),
			timeout: ok && netErr.Timeout(),
		}
	}
	return resp, nil
}

type phone struct {
	// Pin multi-request MCP reads to the selection at the start of the call.
	pin     func() (*phone, error)
	request func(context.Context, string, string, []byte) (*http.Response, error)
}

var operationID = regexp.MustCompile("^[A-Za-z0-9_-]{16,64}$")

func captureWrite(name string) bool {
	switch name {
	case "capture_start", "capture_pause", "capture_resume", "capture_mark", "capture_stop":
		return true
	}
	return false
}

// Add a recovery key only if omitted. Preserve the original object members
// (including duplicate keys) so the phone still rejects ambiguous requests.
func withCaptureID(data []byte) ([]byte, string) {
	var key struct {
		ID json.RawMessage `json:"operationId"`
	}
	if len(data) < 2 || data[0] != '{' || json.Unmarshal(data, &key) != nil || key.ID != nil {
		return data, ""
	}
	id := rand.Text()
	prefix := []byte(`{"operationId":"` + id + `"`)
	if len(data) > 2 {
		prefix = append(prefix, ',')
	}
	return append(prefix, data[1:]...), id
}

func (p *phone) post(ctx context.Context, name string, args, output any) error {
	data, err := json.Marshal(args)
	var id string
	if err == nil && captureWrite(name) {
		data, id = withCaptureID(data)
	}
	if err != nil || len(data) > inputLimit(name) || !operationName(name) {
		return errors.New("invalid_argument")
	}
	// The CLI can pass raw JSON without MCP schema validation. Only one-shot
	// packet options are accepted alongside an ID. Never override scope here.
	if name == "capture_preflight" || name == "capture_start" {
		var fields map[string]json.RawMessage
		if json.Unmarshal(data, &fields) != nil || fields == nil {
			return errors.New("invalid_argument")
		}
		if name == "capture_start" {
			var key string
			if json.Unmarshal(fields["operationId"], &key) != nil || !operationID.MatchString(key) {
				return errors.New("invalid_argument")
			}
			delete(fields, "operationId")
		}
		for field, v := range fields {
			if (field != "packets" && field != "serverFirstPort") || string(v) == "null" {
				return errors.New("invalid_argument")
			}
		}
		var opts remote.PacketOptions
		if json.Unmarshal(data, &opts) != nil || !opts.Valid() {
			return errors.New("invalid_argument")
		}
	}
	resp, err := p.request(ctx, http.MethodPost, "/v1/"+name, data)
	if err == nil {
		err = decode(resp, name, output)
	}
	if err != nil && (errors.Is(err, unavailable) || err.Error() == "timeout" || err.Error() == "outcome_unknown") {
		if id == "" && captureWrite(name) {
			var op captureOperation
			if json.Unmarshal(data, &op) == nil && operationID.MatchString(op.ID) {
				id = op.ID
			}
		}
		if id != "" {
			return &recoveryError{err, id}
		}
	}
	return err
}

func decode(resp *http.Response, name string, output any) error {
	defer resp.Body.Close()
	limit := outputLimit(name)
	body, err := io.ReadAll(io.LimitReader(resp.Body, int64(limit+1)))
	if err != nil || len(body) > limit {
		return unavailable
	}
	if resp.StatusCode != http.StatusOK {
		var failure struct {
			Error string `json:"error"`
		}
		_ = json.Unmarshal(body, &failure)
		switch failure.Error {
		case "unauthorized":
			return errUnauthorized
		case "needs_device_action":
			return errNeedsDevice
		case "internal_error", "forbidden", "not_found", "invalid_argument",
			"busy", "cursor_expired", "history_active", "history_closing", "history_damaged",
			"revision_conflict", "confirmation_expired", "storage_failed", "storage_low", "outcome_unknown", "stale_session", "unsupported_scope", "output_limit", "timeout":
			return errors.New(failure.Error)
		}
		return unavailable
	}
	if name == "capabilities" {
		var caps struct {
			Version string `json:"apiVersion"`
		}
		if json.Unmarshal(body, &caps) != nil || caps.Version == "" {
			return unavailable
		}
		if caps.Version != apiVersion {
			return errVersion
		}
	}
	if json.Unmarshal(body, output) != nil {
		return unavailable
	}
	return nil
}

func operationName(name string) bool {
	return name != "" && name != "pair" && name != "unpair" && strings.IndexFunc(name, func(r rune) bool { return r != '_' && (r < 'a' || r > 'z') }) < 0
}

// A dropped keep-alive can leave the outcome unknown. Only these reads
// can be repeated even if the phone received the entire request. Some
// other reads consume a single-use cursor or execute a plugin.
func repeatableRead(method, path string) bool {
	if method != http.MethodPost {
		return false
	}
	switch path {
	case "/v1/capabilities", "/v1/capture_status", "/v1/capture_apps", "/v1/capture_preflight",
		"/v1/operations_get", "/v1/config_get", "/v1/session_get", "/v1/records_get", "/v1/records_body":
		return true
	}
	return false
}

// Read the active selection on each call, including in a running stdio
// server. A web process remains scoped to the device that supplied its UI.
func (d *desktop) phone(bound string) *phone {
	p := &phone{request: func(ctx context.Context, method, path string, body []byte) (*http.Response, error) {
		dev, err := d.selected(bound)
		if err != nil {
			return nil, err
		}
		e, err := d.endpoint(dev)
		if err != nil {
			return nil, err
		}
		resp, err := e.request(ctx, method, path, body)
		if err == nil || ctx.Err() != nil {
			return resp, err
		}
		failure, failed := errors.AsType[*transportFailure](err)
		var findErr error
		switch {
		case failed && failure.connected:
			if !failure.reused || failure.timeout || !repeatableRead(method, path) {
				return nil, err
			}
			e.client.CloseIdleConnections()
		case (failed || err == errIdentity) && !strings.HasPrefix(dev.Address, "127."):
			// Only discover before HTTP had a connection. A CLI connect
			// may have updated the address even if multicast failed.
			_, findErr = d.rediscover(ctx, dev)
		default:
			return nil, err
		}
		current, selectErr := d.selected(dev.ID)
		if selectErr != nil {
			return nil, selectErr
		}
		if findErr != nil && current == dev {
			return nil, err
		}
		e, err = d.endpoint(current)
		if err != nil {
			return nil, err
		}
		return e.request(ctx, method, path, body)
	}}
	if bound == "" {
		p.pin = func() (*phone, error) {
			dev, err := d.selected("")
			if err != nil {
				return nil, err
			}
			return d.phone(dev.ID), nil
		}
	}
	return p
}

// DNS-SD is only an address hint. A candidate must prove possession of the
// selected phone key before receiving even a capabilities request.
func browse(ctx context.Context, visit func(string) bool) {
	ctx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	results := make(chan *zeroconf.ServiceEntry, 16)
	go func() {
		_ = zeroconf.Browse(ctx, remote.Service, "local.", results, zeroconf.SelectIPTraffic(zeroconf.IPv4))
		cancel()
	}()
	seen := map[string]bool{}
	for len(seen) < 16 {
		select {
		case <-ctx.Done():
			return
		case entry, ok := <-results:
			if !ok {
				return
			}
			if entry.Port < 1 || entry.Port > 65535 {
				continue
			}
			for _, ip := range entry.AddrIPv4 {
				addr, ok := netip.AddrFromSlice(ip.To4())
				if !ok || !addr.IsPrivate() {
					continue
				}
				address := netip.AddrPortFrom(addr, uint16(entry.Port)).String()
				if !seen[address] {
					seen[address] = true
					if visit(address) {
						return
					}
				}
			}
		}
	}
}

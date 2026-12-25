package main

import (
	"bytes"
	"crypto/rand"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"mime"
	"net"
	"net/http"
	"os"
	"regexp"
	"strings"
	"sync"
	"time"
)

// Only a tab's random local handle crosses loopback. A later pairing never
// upgrades a stale tab, and a restarted helper cannot reuse phone grants.
type browser struct {
	host          string
	phone         *phone
	mu            sync.Mutex
	handle, token string
}

func serveBrowser(p *phone) error {
	// Verify the phone before advertising a URL. Every subsequent request
	// (including scripts) independently verifies the same identity.
	resp, err := p.client.Get(p.origin + "/")
	if errors.Is(err, errIdentity) {
		return errIdentity
	}
	if err != nil {
		return unavailable
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK || resp.TLS == nil {
		return unavailable
	}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return errors.New("loopback listener unavailable")
	}
	b := &browser{host: ln.Addr().String(), phone: p}
	s := &http.Server{
		Handler: b, MaxHeaderBytes: 8192, ReadHeaderTimeout: 3 * time.Second,
		ReadTimeout: 5 * time.Second, WriteTimeout: 15 * time.Second, IdleTimeout: 15 * time.Second,
		ErrorLog: log.New(io.Discard, "", 0),
	}
	end := time.AfterFunc(min(30*time.Minute, time.Until(resp.TLS.PeerCertificates[0].NotAfter)), func() { _ = s.Close() })
	defer end.Stop()
	fmt.Fprintln(os.Stderr, "AxiomCap · http://"+b.host+"/")
	if err := s.Serve(ln); err != nil && !errors.Is(err, http.ErrServerClosed) {
		return errors.New("loopback listener closed")
	}
	return nil
}

var browserOperation = regexp.MustCompile(`^/v1/[a-z_]+$`)
var browserResource = regexp.MustCompile(`^/([a-z]+\.(css|js))?$`)

func (b *browser) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	w.Header().Set("Content-Type", "application/json")
	fail := func(status int, code string) {
		w.WriteHeader(status)
		_ = json.NewEncoder(w).Encode(map[string]string{"error": code})
	}
	origins := r.Header.Values("Origin")
	if r.Host != b.host || r.RequestURI != r.URL.Path ||
		len(origins) > 1 || len(origins) == 1 && origins[0] != "http://"+b.host {
		fail(403, "forbidden")
		return
	}
	var data []byte
	var token string
	switch {
	case r.Method == "GET" && browserResource.MatchString(r.URL.Path):
		// Static files carry no credentials, including cookies.
	case r.Method == "POST" && browserOperation.MatchString(r.URL.Path):
		media, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
		if len(origins) != 1 || err != nil || media != "application/json" || len(r.Header.Values("Content-Type")) != 1 {
			fail(403, "forbidden")
			return
		}
		name := strings.TrimPrefix(r.URL.Path, "/v1/")
		data, err = io.ReadAll(http.MaxBytesReader(w, r.Body, int64(inputLimit(name))))
		if err != nil {
			fail(400, "invalid_argument")
			return
		}
		if name != "pair" {
			b.mu.Lock()
			if b.handle != "" && len(r.Header.Values("Authorization")) == 1 &&
				subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+b.handle)) == 1 {
				token = b.token
			}
			b.mu.Unlock()
			if token == "" {
				fail(401, "unauthorized")
				return
			}
		}
	default:
		fail(403, "forbidden")
		return
	}

	// Rebuild from scratch. No forwarding of arbitrary headers, URLs, role,
	// browser credentials, redirects or client-selected TLS options.
	target := b.phone.origin
	req, err := http.NewRequestWithContext(r.Context(), r.Method, target+r.URL.Path, bytes.NewReader(data))
	if err != nil {
		fail(400, "invalid_argument")
		return
	}
	if r.Method == "POST" {
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("Origin", target)
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
	}
	resp, err := b.phone.client.Do(req)
	if err != nil {
		if errors.Is(err, errIdentity) {
			fail(502, errIdentity.Error())
		} else {
			fail(502, unavailable.Error())
		}
		return
	}
	defer resp.Body.Close()
	maxBody := max(1<<20, outputLimit(strings.TrimPrefix(r.URL.Path, "/v1/")))
	body, err := io.ReadAll(io.LimitReader(resp.Body, int64(maxBody+1)))
	if err != nil || len(body) > maxBody || resp.StatusCode/100 == 3 {
		fail(502, unavailable.Error())
		return
	}
	if r.URL.Path == "/v1/pair" && resp.StatusCode == 200 {
		var reply struct {
			pairing
			Token string `json:"token"`
		}
		if json.Unmarshal(body, &reply) != nil || reply.Token == "" || len(reply.Code) != 6 {
			fail(502, unavailable.Error())
			return
		}
		b.mu.Lock()
		b.token, b.handle = reply.Token, rand.Text()
		reply.Token = b.handle
		b.mu.Unlock()
		body, _ = json.Marshal(reply)
	}
	for _, name := range []string{"Content-Type", "Content-Security-Policy", "Referrer-Policy"} {
		if value := resp.Header.Get(name); value != "" {
			w.Header().Set(name, value)
		}
	}
	w.WriteHeader(resp.StatusCode)
	_, _ = w.Write(body)
}

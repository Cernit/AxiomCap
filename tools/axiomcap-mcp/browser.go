package main

import (
	"context"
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
	"os/exec"
	"regexp"
	"runtime"
	"strings"
	"time"
)

// A random per-process browser handle stays on loopback. The computer's
// mTLS key and the phone's address never enter JavaScript.
type browser struct {
	host   string
	phone  *phone
	handle string
}

func openBrowser(url string) {
	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "darwin":
		cmd = exec.Command("open", url)
	case "windows":
		cmd = exec.Command("rundll32.exe", "url.dll,FileProtocolHandler", url)
	default:
		cmd = exec.Command("xdg-open", url)
	}
	if cmd.Start() == nil {
		go cmd.Wait()
	}
}

func serveBrowser(ctx context.Context, p *phone, launch bool) error {
	if err := p.post(ctx, "capabilities", struct{}{}, &struct{}{}); err != nil {
		return err
	}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return errors.New("loopback listener unavailable")
	}
	b := &browser{host: ln.Addr().String(), phone: p, handle: rand.Text()}
	s := &http.Server{
		Handler: b, MaxHeaderBytes: 8192, ReadHeaderTimeout: 3 * time.Second,
		ReadTimeout: 5 * time.Second, WriteTimeout: 25 * time.Second, IdleTimeout: 15 * time.Second,
		ErrorLog: log.New(io.Discard, "", 0),
	}
	stop := context.AfterFunc(ctx, func() { _ = s.Close() })
	defer stop()
	url := "http://" + b.host + "/#" + b.handle
	fmt.Fprintln(os.Stderr, "AxiomCap · "+url)
	if launch {
		openBrowser(url)
	}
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
		if !operationName(name) {
			fail(403, "forbidden")
			return
		}
		if b.handle == "" || len(r.Header.Values("Authorization")) != 1 ||
			subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+b.handle)) != 1 {
			fail(401, "unauthorized")
			return
		}
	default:
		fail(403, "forbidden")
		return
	}

	// Rebuild from scratch. No forwarding of arbitrary headers, URLs, role,
	// browser credentials, redirects or client-selected TLS options.
	resp, err := b.phone.request(r.Context(), r.Method, r.URL.Path, data)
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
	for _, name := range []string{"Content-Type", "Content-Security-Policy", "Referrer-Policy"} {
		if value := resp.Header.Get(name); value != "" {
			w.Header().Set(name, value)
		}
	}
	w.WriteHeader(resp.StatusCode)
	_, _ = w.Write(body)
}

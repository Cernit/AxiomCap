package main

import (
	"archive/zip"
	"crypto/sha256"
	"encoding/json"
	"fmt"
	"io"
	"io/fs"
	"log"
	"maps"
	"net/http"
	"net/netip"
	"path"
	"slices"
	"strconv"
	"strings"
	"time"

	"golang.org/x/net/netutil"
)

const setupPort = 9528

// The phone displays the digest of the guide and its embedded manifest
// separately from the instructions copied for the desktop.
type setupInfo struct {
	URL    string `json:"url"`
	SHA256 string `json:"sha256"`
}

type setupServer struct {
	info setupInfo
	http *http.Server
}

// A missing bundle or an unavailable download port must not break normal
// paired access. Use the control listener's address (loopback for ADB).
func (s *remoteServer) startSetupLocked(prefix netip.Prefix, apkPath string) {
	apk, err := zip.OpenReader(apkPath)
	if err != nil {
		return
	}
	bundle, err := fs.Sub(&apk.Reader, "assets/ai")
	if err != nil {
		apk.Close()
		return
	}
	guide, err := loadSetup(bundle, s.host)
	if err != nil {
		apk.Close()
		return
	}
	ln, err := listenRemote(prefix.Addr(), setupPort)
	if err != nil {
		apk.Close()
		return
	}
	guide.host = ln.Addr().String()
	setup := &setupServer{
		info: setupInfo{"http://" + guide.host + "/", fmt.Sprintf("%x", sha256.Sum256(guide.index))},
		http: &http.Server{
			Handler: guide, MaxHeaderBytes: 8192, ReadHeaderTimeout: 3 * time.Second,
			ReadTimeout: 5 * time.Second, WriteTimeout: 90 * time.Second, IdleTimeout: 10 * time.Second,
			ErrorLog: log.New(io.Discard, "", 0),
		},
	}
	s.setup = setup
	go func() {
		_ = setup.http.Serve(subnetListener{netutil.LimitListener(ln, 4), prefix})
		_ = setup.http.Close()
		_ = apk.Close()
		c := &s.e.remote
		c.mu.Lock()
		if c.current == s {
			s.setup = nil
		}
		c.mu.Unlock()
	}()
}

type setupAsset struct {
	Path string `json:"path"`
	Size int64  `json:"size"`
}

// This handler can only see the bundle. It has no reference to the remote
// API, device state, private directories or the rest of the APK.
type setupGuide struct {
	host     string
	index    []byte
	manifest []byte
	bundle   fs.FS
	files    map[string]int64
}

func loadSetup(bundle fs.FS, control string) (*setupGuide, error) {
	template, err := fs.ReadFile(bundle, "index.md")
	if err != nil {
		return nil, err
	}
	raw, err := fs.ReadFile(bundle, "manifest.json")
	if err != nil {
		return nil, err
	}
	var catalog struct {
		Version  string                `json:"version"`
		Packages map[string]setupAsset `json:"packages"`
		Skills   []setupAsset          `json:"skills"`
	}
	if json.Unmarshal(raw, &catalog) != nil || catalog.Version == "" || len(catalog.Packages) == 0 {
		return nil, fs.ErrInvalid
	}
	files := make(map[string]int64)
	for _, file := range slices.AppendSeq(catalog.Skills, maps.Values(catalog.Packages)) {
		name, absolute := strings.CutPrefix(file.Path, "/")
		download := strings.HasPrefix(name, "downloads/") && strings.HasSuffix(name, ".zip")
		skill := strings.HasPrefix(name, "skills/axiomcap/") && strings.HasSuffix(name, ".md")
		if !absolute || !fs.ValidPath(name) || (!download && !skill) || files[file.Path] != 0 {
			return nil, fs.ErrInvalid
		}
		stat, err := fs.Stat(bundle, name)
		if err != nil || !stat.Mode().IsRegular() || file.Size <= 0 || stat.Size() != file.Size {
			return nil, fs.ErrInvalid
		}
		files[file.Path] = file.Size
	}
	if files["/skills/axiomcap/SKILL.md"] == 0 {
		return nil, fs.ErrInvalid
	}
	endpoint, err := netip.ParseAddrPort(control)
	if err != nil {
		return nil, err
	}
	render := strings.NewReplacer("{{address}}", control, "{{controlPort}}", strconv.Itoa(int(endpoint.Port())))
	index := render.Replace(string(template)) + "\n```json\n" + string(raw) + "\n```\n"
	return &setupGuide{index: []byte(index), manifest: raw, bundle: bundle, files: files}, nil
}

func (g *setupGuide) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	h := w.Header()
	h.Set("Cache-Control", "no-store")
	h.Set("X-Content-Type-Options", "nosniff")
	h.Set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'")
	h.Set("Cross-Origin-Resource-Policy", "same-origin")
	if r.Host != g.host || r.RequestURI != r.URL.Path || r.ContentLength != 0 ||
		len(r.Header.Values("Origin")) != 0 || len(r.Header.Values("Authorization")) != 0 {
		w.WriteHeader(http.StatusForbidden)
		return
	}
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		h.Set("Allow", "GET, HEAD")
		w.WriteHeader(http.StatusMethodNotAllowed)
		return
	}
	name := r.URL.Path
	h.Set("Content-Type", "text/markdown; charset=utf-8")
	if size, ok := g.files[name]; ok {
		file, err := g.bundle.Open(name[1:])
		if err != nil {
			w.WriteHeader(http.StatusInternalServerError)
			return
		}
		defer file.Close()
		if strings.HasSuffix(name, ".zip") {
			h.Set("Content-Type", "application/zip")
			h.Set("Content-Disposition", `attachment; filename="`+path.Base(name)+`"`)
		}
		h.Set("Content-Length", strconv.FormatInt(size, 10))
		if r.Method == http.MethodGet {
			_, _ = io.CopyN(w, file, size)
		}
		return
	}
	var data []byte
	switch name {
	case "/", "/index.md":
		data = g.index
	case "/manifest.json":
		h.Set("Content-Type", "application/json")
		data = g.manifest
	default:
		w.WriteHeader(http.StatusNotFound)
		return
	}
	h.Set("Content-Length", strconv.Itoa(len(data)))
	if r.Method == http.MethodGet {
		_, _ = w.Write(data)
	}
}

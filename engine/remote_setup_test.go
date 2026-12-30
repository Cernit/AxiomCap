package main

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"testing/fstest"
	"time"
)

func setupFixture() fstest.MapFS {
	return fstest.MapFS{
		"index.md": {Data: []byte("connect {{address}}\nforward --no-rebind tcp:{{controlPort}} tcp:{{controlPort}}\n")},
		"manifest.json": {Data: []byte(`{"version":"test",
			"packages":{"linux-amd64":{"path":"/downloads/linux.zip","size":3}},
			"skills":[{"path":"/skills/axiomcap/SKILL.md","size":5}]}`)},
		"downloads/linux.zip":      {Data: []byte("zip")},
		"skills/axiomcap/SKILL.md": {Data: []byte("skill")},
		"skills/axiomcap/extra.md": {Data: []byte("unlisted")},
		"other.zip":                {Data: []byte("private")},
	}
}

func TestSetupGuideOnlyServesListedFiles(t *testing.T) {
	bundle := setupFixture()
	guide, err := loadSetup(bundle, "10.1.2.3:41589")
	if err != nil {
		t.Fatal(err)
	}
	guide.host = "10.1.2.3:51760"
	manifest := string(bundle["manifest.json"].Data)
	index := "connect 10.1.2.3:41589\nforward --no-rebind tcp:41589 tcp:41589\n\n```json\n" + manifest + "\n```\n"
	for _, test := range []struct{ path, mime, body string }{
		{"/", "text/markdown", index}, {"/index.md", "text/markdown", index},
		{"/manifest.json", "application/json", manifest},
		{"/downloads/linux.zip", "application/zip", "zip"},
		{"/skills/axiomcap/SKILL.md", "text/markdown", "skill"},
	} {
		for _, method := range []string{"GET", "HEAD"} {
			r := httptest.NewRequest(method, test.path, nil)
			r.Host = guide.host
			w := httptest.NewRecorder()
			guide.ServeHTTP(w, r)
			h := w.Header()
			if w.Code != 200 || !strings.HasPrefix(h.Get("Content-Type"), test.mime) ||
				h.Get("Content-Length") != strconv.Itoa(len(test.body)) || h.Get("Cache-Control") != "no-store" ||
				method == "GET" && w.Body.String() != test.body || method == "HEAD" && w.Body.Len() != 0 {
				t.Fatalf("%s %s: %d %v %q", method, test.path, w.Code, h, w.Body)
			}
		}
	}
	for _, test := range []struct {
		method, path, header string
		status               int
	}{
		{"GET", "/other.zip", "", 404},
		{"GET", "/skills/axiomcap/extra.md", "", 404},
		{"GET", "/downloads/", "", 404},
		{"GET", "/v1/capabilities", "", 404},
		{"POST", "/v1/pair", "", 405},
		{"POST", "/", "", 405},
		{"GET", "/?q=test", "", 403},
		{"GET", "/downloads/%6cinux.zip", "", 403},
		{"GET", "/", "Host", 403},
		{"GET", "/", "Authorization", 403},
		{"GET", "/", "Origin", 403},
	} {
		r := httptest.NewRequest(test.method, test.path, nil)
		r.Host = guide.host
		if test.header == "Host" {
			r.Host = "localhost"
		} else if test.header != "" {
			r.Header.Set(test.header, "other")
		}
		w := httptest.NewRecorder()
		guide.ServeHTTP(w, r)
		if w.Code != test.status || w.Body.Len() != 0 || w.Header().Get("Access-Control-Allow-Origin") != "" {
			t.Fatalf("%+v: %d %q", test, w.Code, w.Body)
		}
	}
}

func TestSetupIncompleteBundleStaysUnavailable(t *testing.T) {
	for _, missing := range []string{"index.md", "manifest.json", "downloads/linux.zip", "skills/axiomcap/SKILL.md"} {
		bundle := setupFixture()
		delete(bundle, missing)
		if _, err := loadSetup(bundle, "10.1.2.3:9527"); err == nil {
			t.Fatal("accepted missing", missing)
		}
	}
	bundle := setupFixture()
	bundle["downloads/linux.zip"].Data = []byte("truncated")
	if _, err := loadSetup(bundle, "10.1.2.3:9527"); err == nil {
		t.Fatal("accepted incorrect size")
	}
}

func TestSetupMissingBundleKeepsADBAvailable(t *testing.T) {
	d := startRemoteTest(t)
	d.host(command{Op: "remoteStop"})
	d.start.APK = filepath.Join(d.root, "missing.apk")
	d.reopen()
	if s := d.host(command{Op: "remoteStatus"}); s.Setup != nil || s.Port == 0 {
		t.Fatalf("unexpected ADB status %+v", s)
	}
	d.post(d.pair("test"), "capabilities", "{}", http.StatusOK, nil)
}

func TestSetupOnADBUsesLoopbackAndStopsWithRemote(t *testing.T) {
	d := startRemoteTest(t)
	d.host(command{Op: "remoteStop"})
	assets := fstest.MapFS{}
	for name, file := range setupFixture() {
		assets["assets/ai/"+name] = file
	}
	var apk bytes.Buffer
	w := zip.NewWriter(&apk)
	if err := w.AddFS(assets); err != nil {
		t.Fatal(err)
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	d.start.APK = filepath.Join(d.root, "app.apk")
	if err := os.WriteFile(d.start.APK, apk.Bytes(), 0600); err != nil {
		t.Fatal(err)
	}
	d.reopen()
	s := d.host(command{Op: "remoteStatus"})
	if s.LAN != "" || s.Setup == nil || !strings.HasPrefix(s.Setup.URL, "http://127.0.0.1:") {
		t.Fatalf("unexpected ADB status %+v", s)
	}
	client := &http.Client{Timeout: 3 * time.Second}
	defer client.CloseIdleConnections()
	resp, err := client.Get(s.Setup.URL)
	if err != nil {
		t.Fatal(err)
	}
	page, err := io.ReadAll(resp.Body)
	resp.Body.Close()
	if err != nil || resp.StatusCode != 200 || fmt.Sprintf("%x", sha256.Sum256(page)) != s.Setup.SHA256 ||
		!strings.HasPrefix(string(page), fmt.Sprintf("connect 127.0.0.1:%d\nforward --no-rebind tcp:%d tcp:%d\n", s.Port, s.Port, s.Port)) {
		t.Fatalf("invalid ADB guide %q: %v", page, err)
	}
	d.post(d.pair("test"), "capabilities", "{}", http.StatusOK, nil)
	if stopped := d.host(command{Op: "remoteStop"}); stopped.Setup != nil {
		t.Fatal("stale guide after stop")
	}
	if resp, err := client.Get(s.Setup.URL); err == nil {
		resp.Body.Close()
		t.Fatal("ADB guide still reachable after stop")
	}
}

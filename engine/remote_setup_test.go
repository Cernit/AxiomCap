package main

import (
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"testing/fstest"
)

func setupFixture() fstest.MapFS {
	return fstest.MapFS{
		"index.md": {Data: []byte("connect {{address}}\n")},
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
	index := "connect 10.1.2.3:41589\n\n```json\n" + manifest + "\n```\n"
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

func TestSetupNeverOfferedOnADB(t *testing.T) {
	d := startRemoteTest(t)
	if s := d.host(command{Op: "remoteStatus"}); s.Setup != nil || s.Port == 0 {
		t.Fatalf("unexpected ADB status %+v", s)
	}
	d.post(d.pair("test"), "capabilities", "{}", http.StatusOK, nil)
}

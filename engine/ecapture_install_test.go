package main

import (
	"archive/tar"
	"bytes"
	"compress/gzip"
	"crypto/sha256"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestObserverPackageIntegrity(t *testing.T) {
	if _, err := androidObserver("arm"); err == nil {
		t.Fatal("unexpected ABI")
	}
	for _, arch := range []string{"amd64", "arm64"} {
		t.Run(arch, func(t *testing.T) {
			p, err := androidObserver(arch)
			if err != nil || len(p.Digest) != 64 || len(p.archiveDigest) != 64 {
				t.Fatal("missing release pin", err)
			}
			const payload = "fixture, never executable"
			hash := func(data []byte) string { return fmt.Sprintf("%x", sha256.Sum256(data)) }
			var buf bytes.Buffer
			gz := gzip.NewWriter(&buf)
			tw := tar.NewWriter(gz)
			for _, name := range []string{"other", p.name() + "/ecapture"} {
				if err := tw.WriteHeader(&tar.Header{Name: name, Size: int64(len(payload)), Mode: 0777}); err != nil {
					t.Fatal(err)
				}
				if _, err := tw.Write([]byte(payload)); err != nil {
					t.Fatal(err)
				}
			}
			if err := tw.Close(); err != nil {
				t.Fatal(err)
			}
			if err := gz.Close(); err != nil {
				t.Fatal(err)
			}
			dir := t.TempDir()
			install := func(p observerPackage) error { return p.unpack(dir, bytes.NewReader(buf.Bytes())) }
			name := filepath.Join(dir, p.name())
			if err := os.WriteFile(name, []byte("old"), 0600); err != nil {
				t.Fatal(err)
			}
			if install(p) == nil {
				t.Fatal("accepted untrusted archive")
			}
			p.archiveDigest = hash(buf.Bytes())
			if install(p) == nil {
				t.Fatal("accepted wrong binary digest")
			}
			p.Digest = hash([]byte(payload))
			other := p
			other.Arch = "different"
			if install(other) == nil {
				t.Fatal("accepted unrelated archive member")
			}
			if data, err := os.ReadFile(name); err != nil || string(data) != "old" {
				t.Fatal("failed install replaced previous binary")
			}
			if err := install(p); err != nil {
				t.Fatal(err)
			}
			data, err := os.ReadFile(name)
			if err != nil || string(data) != payload {
				t.Fatal("incorrect installed file")
			}
			files, err := os.ReadDir(dir)
			if err != nil || len(files) != 1 {
				t.Fatal("unexpected files", files)
			}
			if info, err := files[0].Info(); err != nil || info.Mode().Perm() != 0600 {
				t.Fatal("untrusted archive permissions")
			}
		})
	}
}

func TestObserverSessionPath(t *testing.T) {
	for _, token := range []string{"/", "abc?def", strings.Repeat("z", 32)} {
		if _, err := connectObserver(28257, token); err == nil || !strings.Contains(err.Error(), "路径") {
			t.Fatalf("unexpected token accepted %q: %v", token, err)
		}
	}
	token := strings.Repeat("af", 16)
	port, closed := runFeedAt(t, "/"+token, observerFixture(t)[:1])
	ws, err := connectObserver(port, token)
	if err != nil {
		t.Fatal(err)
	}
	ws.Close()
	<-closed
}

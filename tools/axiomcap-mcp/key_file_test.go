package main

import (
	"bytes"
	"crypto/rand"
	"crypto/x509"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"testing"

	"dev.axiomcap/remote"
)

func TestLabelOnlyProfileCreatesKeyOnlyWhenPairing(t *testing.T) {
	d := &desktop{dir: t.TempDir()}
	label := rand.Text()
	path := filepath.Join(d.dir, label+".key")
	if err := remote.Save(filepath.Join(d.dir, "identity"), []byte(label)); err != nil {
		t.Fatal(err)
	}
	cert := testCert(t, x509.ExtKeyUsageServerAuth)
	server := testServer(t, cert, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/v1/pair" {
			t.Error("unexpected operation", r.URL.Path)
		}
		w.WriteHeader(http.StatusForbidden)
		io.WriteString(w, `{"error":"busy"}`)
	})
	dev := device{ID: remote.ID(cert.Leaf), Address: server.Listener.Addr().String()}
	if err := d.update(func(s *devices) error {
		s.Active, s.Phones = dev.ID, []device{dev}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	for _, args := range [][]string{{"connect"}, {"call", "capabilities"}, {"web", "--no-open"}, {"forget"}} {
		if err := d.run(t.Context(), args, nil, io.Discard); err != errPair {
			t.Fatal(args, err)
		}
	}
	if _, err := os.Lstat(path); !os.IsNotExist(err) {
		t.Fatal("implicit key creation", err)
	}
	// Even when the phone is busy, retries must use the same new identity
	// and the previous device selection must survive.
	if err := d.run(t.Context(), []string{"connect", dev.Address}, nil, io.Discard); err == nil || err.Error() != "busy" {
		t.Fatal(err)
	}
	if info, err := os.Lstat(path); err != nil || !info.Mode().IsRegular() ||
		runtime.GOOS != "windows" && info.Mode().Perm() != 0600 {
		t.Fatal(info, err)
	}
	if got, err := d.selected(""); err != nil || got != dev {
		t.Fatal(got, err)
	}
	next, err := (&desktop{dir: d.dir}).identity(false)
	if err != nil || remote.ID(next.Leaf) != remote.ID(d.cert.Leaf) {
		t.Fatal("lost file identity on restart", err)
	}
}

func TestFileKeyRejectsInvalidFilesWithoutReplacingThem(t *testing.T) {
	dir := t.TempDir()
	label := rand.Text()
	path := filepath.Join(dir, label+".key")
	bad := []byte("invalid key")
	if err := remote.Save(path, bad); err != nil {
		t.Fatal(err)
	}
	if _, err := fileKey(dir, label, true); err == nil {
		t.Fatal("accepted invalid private key")
	}
	if raw, err := os.ReadFile(path); err != nil || !bytes.Equal(raw, bad) {
		t.Fatal("overwrote invalid private key", err)
	}
	if runtime.GOOS == "windows" {
		return
	}
	other := rand.Text()
	if _, err := fileKey(dir, other, true); err != nil {
		t.Fatal(err)
	}
	otherPath := filepath.Join(dir, other+".key")
	link := rand.Text()
	if err := os.Symlink(otherPath, filepath.Join(dir, link+".key")); err != nil {
		t.Fatal(err)
	}
	if _, err := fileKey(dir, link, true); err == nil {
		t.Fatal("followed a symbolic link")
	}
	if err := os.Chmod(otherPath, 0644); err != nil {
		t.Fatal(err)
	}
	if _, err := fileKey(dir, other, true); err == nil {
		t.Fatal("accepted a world-readable private key")
	}
}

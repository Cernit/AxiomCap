package main

import (
	"bytes"
	"os"
	"path/filepath"
	"syscall"
	"testing"
)

func (e *Engine) testImport(root, format string, data []byte, expected *importConfirmation) (importReport, error) {
	file, err := readImportFile(format, data, 0)
	if err != nil {
		return importReport{}, err
	}
	return e.importSession(root, file, expected, nil)
}

func commitImport(t *testing.T, e *Engine, root, format string, data []byte) importReport {
	t.Helper()
	rev := e.rev
	preview, err := e.testImport(root, format, data, nil)
	if err != nil {
		t.Fatal(err)
	}
	if preview.Session != "" || preview.Digest == "" || preview.Bytes != len(data) || e.rev != rev {
		t.Fatalf("preview mutated state or returned content: %+v", preview)
	}
	r, err := e.testImport(root, format, data, &preview.importConfirmation)
	if err != nil {
		t.Fatal(err)
	}
	if r.Session == "" || r.Count != preview.Count || r.Digest != preview.Digest || len(e.moments[r.Session]) != preview.MomentCount {
		t.Fatalf("commit differs from preview: %+v", r)
	}
	return r
}

func TestImportOwnsDetachedDocumentOnEveryExit(t *testing.T) {
	root := t.TempDir()
	sample := filepath.Join(root, "sample")
	data := append([]byte{0xef, 0xbb, 0xbf}, sampleHAR(t)...)
	if err := os.WriteFile(sample, data, 0600); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ path, format string }{{sample, "har"}, {sample, "unknown"}, {root, "har"}} {
		fd, err := syscall.Open(tc.path, syscall.O_RDONLY, 0)
		if err != nil {
			t.Fatal(err)
		}
		input, err := readImportFile(tc.format, []byte("ignored"), fd)
		if syscall.Fstat(fd, &syscall.Stat_t{}) != syscall.EBADF {
			t.Fatal("detached descriptor remained open", tc)
		}
		if tc.path == sample && tc.format == "har" {
			if err != nil || !bytes.Equal(input.data, data) || input.digest != fileDigest(data) {
				t.Fatal("preview did not bind the original document bytes", err)
			}
		} else if err == nil {
			t.Fatal("accepted invalid input", tc)
		}
	}
}

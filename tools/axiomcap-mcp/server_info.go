package main

import (
	"bufio"
	"context"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
)

// Distribution builds include a version stamp so a running server can inspect
// a replacement without executing it. Source builds can omit it.
var releaseStamp string
var stampPattern = regexp.MustCompile(`AxiomCapMCP/([0-9]{1,5}\.[0-9]{1,5}\.[0-9]{1,5})!`)

const apiVersion = "v1"

type installation struct {
	path    string
	initial os.FileInfo
}

var running = launchedFrom(os.Args[0])

func launchedFrom(arg string) installation {
	// os.Executable may resolve the symlink the host uses for upgrades.
	// Keep argv[0] only if it identifies this executable at startup.
	exe, _ := os.Executable()
	initial, _ := os.Stat(exe)
	if path, err := exec.LookPath(arg); err == nil {
		if abs, err := filepath.Abs(path); err == nil {
			if info, err := os.Stat(abs); err == nil && initial != nil && os.SameFile(initial, info) {
				exe = abs
			}
		}
	}
	return installation{exe, initial}
}

func replacementVersion(path string) any {
	f, err := os.Open(path)
	if err != nil {
		return nil
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() > 32<<20 {
		return nil
	}
	// This is a display hint, never a substitute for verifying a download.
	// Keep a full stamp across read boundaries instead of buffering a binary.
	r := bufio.NewReaderSize(io.LimitReader(f, 32<<20), 64<<10)
	for {
		buf, err := r.Peek(r.Size())
		if match := stampPattern.FindSubmatch(buf); match != nil {
			return string(match[1])
		}
		if err != nil {
			return nil
		}
		r.Discard(len(buf) - 32)
	}
}

func (i installation) info() map[string]any {
	out := map[string]any{"serverVersion": executableVersion, "apiVersion": apiVersion, "installedVersion": nil, "restartRequired": nil}
	if i.initial == nil {
		return out
	}
	current, err := os.Stat(i.path)
	if err != nil || !current.Mode().IsRegular() {
		out["restartRequired"] = true
		return out
	}
	changed := !os.SameFile(i.initial, current) || current.Size() != i.initial.Size() || !current.ModTime().Equal(i.initial.ModTime())
	out["restartRequired"] = changed
	if changed {
		out["installedVersion"] = replacementVersion(i.path)
	} else {
		out["installedVersion"] = executableVersion
	}
	return out
}

// Both the handshake and --version use the same embedded VERSION as the
// distribution stamp. A mismatched stamp would mislead an older process.
func init() {
	if releaseStamp != "" && releaseStamp != "AxiomCapMCP/"+executableVersion+"!" {
		panic("desktop release version mismatch")
	}
}

// These fields always come from this process. Leave the phone's operations
// list and its negotiated API version intact.
func (p *phone) capabilities(ctx context.Context, args any) (map[string]any, error) {
	var caps map[string]any
	if err := p.post(ctx, "capabilities", args, &caps); err != nil {
		return nil, err
	}
	info := running.info()
	for _, field := range []string{"serverVersion", "installedVersion", "restartRequired"} {
		caps[field] = info[field]
	}
	return caps, nil
}

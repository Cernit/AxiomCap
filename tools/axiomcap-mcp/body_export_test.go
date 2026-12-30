package main

import (
	"bytes"
	"compress/gzip"
	"context"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"math/rand"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync/atomic"
	"testing"

	"dev.axiomcap/remote"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

func bodyExportDir(t *testing.T) string {
	t.Helper()
	dir := t.TempDir()
	t.Setenv("TMPDIR", dir)
	t.Setenv("TMP", dir)
	t.Setenv("TEMP", dir)
	return dir
}

func exportArgs() toolJSON {
	return toolJSON{
		"ref":    toolJSON{"instanceId": "i", "sessionId": "s", "recordId": "r"},
		"source": "liveHistory", "version": "v", "direction": "response",
	}
}

func exportPage(t *testing.T, args toolJSON, body []byte) toolJSON {
	t.Helper()
	if args["encoding"] != "base64" || args["limit"] != float64(remote.BodyPageBytes) ||
		args["decompress"] != nil || args["source"] != "liveHistory" || args["version"] != "v" ||
		args["ref"].(toolJSON)["recordId"] != "r" {
		t.Error("unexpected phone arguments", args)
	}
	offset, _ := args["offset"].(float64)
	start := int(offset)
	end := min(len(body), start+remote.BodyPageBytes)
	page := toolJSON{
		"ref": args["ref"], "source": args["source"], "version": args["version"], "message": "Response",
		"retainedBytes": len(body), "size": len(body), "partial": false, "incomplete": false, "decoded": false,
		"offset": start, "bytes": end - start, "encoding": "base64", "data": base64.StdEncoding.EncodeToString(body[start:end]),
	}
	if end < len(body) {
		page["nextOffset"] = end
	}
	return page
}

func gzipExportData(t *testing.T, body []byte, count int) []byte {
	t.Helper()
	var buf bytes.Buffer
	z, err := gzip.NewWriterLevel(&buf, gzip.BestSpeed)
	if err != nil {
		t.Fatal(err)
	}
	for range count {
		if _, err := z.Write(body); err != nil {
			t.Fatal(err)
		}
	}
	if err := z.Close(); err != nil {
		t.Fatal(err)
	}
	return buf.Bytes()
}

func TestBodyExportMCP(t *testing.T) {
	for _, n := range []int{36 << 10, 140 << 10} {
		// One feed-like response and a gzip stream spanning multiple API pages.
		data := make([]byte, n)
		rand.New(rand.NewSource(3)).Read(data)
		plain, _ := json.Marshal(toolJSON{"items": data, "text": strings.Repeat("x", 230<<10-base64.StdEncoding.EncodedLen(n))})
		compressed := gzipExportData(t, plain, 1)
		var calls, pins atomic.Int32
		p := recordPhone(t, func(name string, args toolJSON) toolJSON {
			if name != "records_body" || args["direction"] != "response" || args["actual"] != true {
				t.Error(name, args)
			}
			calls.Add(1)
			page := exportPage(t, args, compressed)
			page["message"] = "Delivered"
			return page
		})
		c := connectTestClient(t, &phone{pin: func() (*phone, error) { pins.Add(1); return p, nil }})
		dir := bodyExportDir(t)
		for i, want := range [][]byte{compressed, plain} {
			args := exportArgs()
			args["actual"] = true
			if i == 1 {
				args["decompress"] = true
			}
			out := recordCall(t, c, "records_body_export", args)
			path := out["path"].(string)
			if !filepath.IsAbs(path) || filepath.Dir(path) != dir || out["data"] != nil || out["message"] != "Delivered" ||
				out["decompressed"] != (i == 1) || out["bytes"] != float64(len(want)) || out["partial"] != false ||
				out["retainedBytes"] != float64(len(compressed)) || out["incomplete"] != false {
				t.Fatal(out)
			}
			if info, err := os.Stat(path); err != nil || runtime.GOOS != "windows" && info.Mode().Perm() != 0600 {
				t.Fatal(info, err)
			}
			if got, err := os.ReadFile(path); err != nil || !bytes.Equal(got, want) {
				t.Fatal("wrong file contents", len(got), err)
			}
			wantCalls := (len(compressed) + remote.BodyPageBytes - 1) / remote.BodyPageBytes
			if p := pins.Swap(0); p != 1 || int(calls.Swap(0)) != wantCalls || (n == 36<<10) != (wantCalls == 1) {
				t.Fatal("unexpected number of reads or device selections", wantCalls, p)
			}
		}
		if files, err := os.ReadDir(dir); err != nil || len(files) != 2 {
			t.Fatal("each call must create a separate file", files, err)
		}
	}
}

func TestBodyExportPassthrough(t *testing.T) {
	bodyExportDir(t)
	for _, tc := range []struct {
		body    []byte
		decoded bool
	}{
		{nil, false},
		{[]byte("plain text"), false},
		{[]byte{0x1f, 0x8b, 0}, true},
	} {
		p := recordPhone(t, func(_ string, args toolJSON) toolJSON {
			page := exportPage(t, args, tc.body)
			page["decoded"], page["incomplete"] = tc.decoded, true
			return page
		})
		args := exportArgs()
		args["decompress"] = true
		out := recordCall(t, connectTestClient(t, p), "records_body_export", args)
		got, err := os.ReadFile(out["path"].(string))
		if err != nil || !bytes.Equal(got, tc.body) || out["decompressed"] != false ||
			out["decoded"] != tc.decoded || out["partial"] != false || out["incomplete"] != true {
			t.Fatal(out, err)
		}
	}
}

func TestBodyExportCLI(t *testing.T) {
	d := &desktop{dir: t.TempDir()}
	if _, err := d.identity(true); err != nil {
		t.Fatal(err)
	}
	cert := testCert(t, x509.ExtKeyUsageServerAuth)
	id := remote.ID(cert.Leaf)
	body := []byte{0x1f, 0x8b, 0, 1}
	s := testServer(t, cert, func(w http.ResponseWriter, r *http.Request) {
		var args toolJSON
		if r.URL.Path != "/v1/records_body" || json.NewDecoder(r.Body).Decode(&args) != nil || args["direction"] != "request" {
			t.Error("unexpected request", r.URL.Path, args)
			return
		}
		page := exportPage(t, args, body)
		page["message"], page["partial"], page["incomplete"], page["size"] = "Request", true, true, 900
		json.NewEncoder(w).Encode(page)
	})
	if err := d.update(func(sv *devices) error {
		sv.Active, sv.Phones = id, []device{{ID: id, Address: s.Listener.Addr().String()}}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	bodyExportDir(t)
	q := exportArgs()
	q["direction"], q["decompress"] = "request", true
	input, _ := json.Marshal(q)
	var stdout bytes.Buffer
	err := d.run(t.Context(), []string{"call", "records_body_export", "-"}, bytes.NewReader(input), &stdout)
	var out toolJSON
	if err != nil || json.Unmarshal(stdout.Bytes(), &out) != nil || out["partial"] != true || out["incomplete"] != true ||
		out["size"] != float64(900) || out["data"] != nil || out["decompressed"] != false {
		t.Fatal(err, stdout.String())
	}
	if got, err := os.ReadFile(out["path"].(string)); err != nil || !bytes.Equal(got, body) {
		t.Fatal("partial gzip data must remain raw", got, err)
	}
}

func TestBodyExportFailureCleanup(t *testing.T) {
	long := make([]byte, remote.BodyPageBytes+1)
	damaged := gzipExportData(t, []byte("private"), 1)
	damaged[len(damaged)-5] ^= 1
	oversize := gzipExportData(t, long, remote.MaxStoredBodyBytes/remote.BodyPageBytes)
	for _, tc := range []struct {
		name string
		body []byte
		code string
	}{
		{"snapshot", long, "revision_conflict"},
		{"offset", long, "device_unavailable"},
		{"missingNext", long, "device_unavailable"},
		{"missingPage", long, "device_unavailable"},
		{"corrupt", damaged, "body_decode_failed"},
		{"tooLarge", oversize, "body_decode_limit"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			dir := bodyExportDir(t)
			p := recordPhone(t, func(_ string, args toolJSON) toolJSON {
				page := exportPage(t, args, tc.body)
				if tc.name == "missingNext" {
					delete(page, "nextOffset")
				}
				if args["offset"] != nil {
					switch tc.name {
					case "snapshot":
						page["version"] = "other"
					case "offset":
						page["offset"] = 0
					case "missingPage":
						return nil
					}
				}
				return page
			})
			q := exportArgs()
			q["decompress"] = true
			r, err := connectTestClient(t, p).CallTool(t.Context(), &mcp.CallToolParams{Name: "records_body_export", Arguments: q})
			if err != nil || !r.IsError || r.StructuredContent.(toolJSON)["code"] != tc.code {
				t.Fatal("unexpected result", r, err)
			}
			if files, err := os.ReadDir(dir); err != nil || len(files) != 0 {
				t.Fatal("left partial export", files, err)
			}
		})
	}
}

func TestBodyExportRejectsInvalidInputs(t *testing.T) {
	p := recordPhone(t, func(_ string, args toolJSON) toolJSON {
		t.Error("unexpected phone request", args)
		return nil
	})
	c := connectTestClient(t, p)
	for key, value := range (toolJSON{"path": "any.bin", "direction": "all", "version": "", "source": "unknown", "decompress": nil, "limit": 1}) {
		q := exportArgs()
		q[key] = value
		r, err := c.CallTool(t.Context(), &mcp.CallToolParams{Name: "records_body_export", Arguments: q})
		if err != nil || !r.IsError {
			t.Fatal(key, err, r)
		}
		raw, _ := json.Marshal(q)
		if err := p.exportBodyCLI(t.Context(), raw, &bytes.Buffer{}); err == nil || err.Error() != "invalid_argument" {
			t.Fatal(key, err)
		}
	}
}

func TestBodyExportCancellation(t *testing.T) {
	dir := bodyExportDir(t)
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	p := recordPhone(t, func(_ string, args toolJSON) toolJSON {
		if args["offset"] != nil {
			cancel()
		}
		return exportPage(t, args, make([]byte, remote.BodyPageBytes+1))
	})
	input, _ := json.Marshal(exportArgs())
	if err := p.exportBodyCLI(ctx, input, &bytes.Buffer{}); err != context.Canceled {
		t.Fatal(err)
	}
	if files, err := os.ReadDir(dir); err != nil || len(files) != 0 {
		t.Fatal("left interrupted file", files, err)
	}
}

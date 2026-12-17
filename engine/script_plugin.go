package main

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
)

// Package a saved script without evaluating it, installing it, or granting
// permissions. Only the script and its explicit filters go into the archive.
func packageScript(s Script) ([]byte, error) {
	if s.ID == "" || s.Name == "" {
		return nil, errors.New("请先保存脚本")
	}
	if err := checkScript(s); err != nil {
		return nil, err
	}
	name := []rune(s.Name)
	name = name[:min(len(name), 44)]
	title := strings.TrimSpace(string(name)) + "（插件）"
	m := pluginManifest{
		API: 1, ID: fmt.Sprintf("local.script.s%.12x", sha256.Sum256([]byte(s.ID))),
		Name: title, Version: "1.0.0", Entry: "main.js",
		Scope:       pluginScope{App: s.App, Host: s.Host, Method: s.Method, Path: s.Path},
		Permissions: []string{"request.url.read", "request.headers.read", "request.body.read", s.Action + ".write"},
		Contributes: map[string][]contribution{s.Action: {{ID: "rewrite", Title: title}}},
	}
	callback := "registerRequest"
	if s.Action == "response" {
		callback = "registerResponse"
		m.Permissions = append(m.Permissions, "response.headers.read", "response.body.read")
	}
	source, err := json.Marshal("\"use strict\";\n" + s.Source)
	if err != nil {
		return nil, err
	}
	// Use Function just like script.js so user code cannot close the wrapper
	// or access the plugin module's lexical scope. Live console calls are silent.
	main := fmt.Sprintf(`const run = new Function("request", "response", "context", "console", %s);
axiom.%s("rewrite", ctx => {
    const {request, response, app, host, protocol} = ctx;
    const stage = "%s";
    delete request.partial;
    if (response) {
        for (const v of Object.values(request.headers)) if (Array.isArray(v)) Object.freeze(v);
        Object.freeze(request.headers);
        Object.freeze(request);
    }
    Object.seal(response || request);
    const quiet = () => {};
    return run(request, response, Object.freeze({stage, app, host, protocol}),
        Object.freeze({log: quiet, info: quiet, warn: quiet, error: quiet}));
});
`, source, callback, s.Action)
	if err := m.validate(map[string]string{"main.js": main}); err != nil {
		return nil, err
	}
	manifest, err := json.MarshalIndent(m, "", "  ")
	if err != nil {
		return nil, err
	}
	var buf bytes.Buffer
	w := zip.NewWriter(&buf)
	for _, file := range []struct{ name, data string }{{"manifest.json", string(manifest)}, {"main.js", main}} {
		f, err := w.Create(file.name)
		if err != nil {
			return nil, err
		}
		if _, err := f.Write([]byte(file.data)); err != nil {
			return nil, err
		}
	}
	if err := w.Close(); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

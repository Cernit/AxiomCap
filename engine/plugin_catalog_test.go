package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"strings"
	"testing"
)

func TestPluginCatalogTrust(t *testing.T) {
	public, private, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	key := base64.StdEncoding.EncodeToString(public)
	pkg := catalogPackage{ID: "test.example", Name: "Tools", Version: "1.0.0", File: "tools/demo.axplugin", Digest: strings.Repeat("a", 64)}
	c := pluginCatalog{Name: "Catalog", Revision: 2, Packages: []catalogPackage{pkg}}
	sign := func(index pluginCatalog) []byte {
		raw, _ := json.Marshal(index)
		env, _ := json.Marshal(map[string][]byte{"index": raw, "signature": ed25519.Sign(private, raw)})
		return env
	}
	good := sign(c)
	v, err := verifyPluginCatalog(good, key, 0, "")
	if err != nil {
		t.Fatal(err)
	}
	hash := v.(map[string]any)["Digest"].(string)
	if _, err := verifyPluginCatalog(good, key, 2, hash); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct {
		k    string
		rev  int64
		hash string
	}{
		{"", 0, ""}, {base64.StdEncoding.EncodeToString(make([]byte, 32)), 0, ""}, {key, 3, hash}, {key, 2, "other"},
	} {
		if _, err := verifyPluginCatalog(good, tc.k, tc.rev, tc.hash); err == nil {
			t.Fatal(tc)
		}
	}
	for _, file := range []string{"https://example.test/unsafe.axplugin", "//a/b.axplugin", "../test.axplugin", "/outside.axplugin", "folder/../../foo.axplugin", "%2e%2e/test.axplugin", "x.js"} {
		c.Packages[0].File = file
		if _, err := verifyPluginCatalog(sign(c), key, 0, ""); err == nil {
			t.Fatal(file)
		}
	}
	c.Packages = []catalogPackage{pkg, pkg}
	if _, err := verifyPluginCatalog(sign(c), key, 0, ""); err == nil {
		t.Fatal("duplicate package id")
	}
	good[32] ^= 1
	if _, err := verifyPluginCatalog(good, key, 0, ""); err == nil {
		t.Fatal("altered package list accepted")
	}
	raw := pluginZip(t, "manifest.json", testManifest, "main.js", testPluginJS)
	if _, err := newEngine().pluginCommand(command{Action: "inspect", Data: raw, Plugin: pluginOptions{Digest: pkg.Digest}}); err == nil {
		t.Fatal("different archive accepted")
	}
}

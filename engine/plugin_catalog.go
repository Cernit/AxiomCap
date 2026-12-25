package main

import (
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"path"
	"strings"
)

type catalogPackage struct {
	ID          string `json:"id"`
	Name        string `json:"name"`
	Version     string `json:"version"`
	Description string `json:"description"`
	File        string `json:"file"`
	Digest      string `json:"sha256"`
}

type pluginCatalog struct {
	Name     string           `json:"name"`
	Revision int64            `json:"revision"`
	Packages []catalogPackage `json:"packages"`
}

// The trust anchor comes from the user, never from the network response.
// Sign the exact decoded bytes so JSON canonicalization is not required.
func verifyPluginCatalog(data []byte, key string, previous int64, digest string) (any, error) {
	public, err := base64.StdEncoding.Strict().DecodeString(key)
	if err != nil || len(public) != ed25519.PublicKeySize {
		return nil, errors.New("请填写 Base64 格式的 32 字节 Ed25519 公钥")
	}
	var envelope struct {
		Index     []byte `json:"index"`
		Signature []byte `json:"signature"`
	}
	if len(data) > 128<<10 || strictJSON(data, &envelope) != nil || !ed25519.Verify(public, envelope.Index, envelope.Signature) {
		return nil, errors.New("订阅源签名校验失败，请核对地址和公钥")
	}
	var c pluginCatalog
	if strictJSON(envelope.Index, &c) != nil || !c.valid() {
		return nil, errors.New("订阅目录无效或超过 64 个插件")
	}
	hash := fmt.Sprintf("%x", sha256.Sum256(envelope.Index))
	if c.Revision < previous || c.Revision == previous && hash != digest {
		return nil, errors.New("订阅目录版本回退或同版本内容发生变化")
	}
	return map[string]any{"Catalog": c, "Digest": hash}, nil
}

func (c pluginCatalog) valid() bool {
	if c.Name == "" || !safeLabel(c.Name, 48) || c.Revision < 1 || c.Packages == nil || len(c.Packages) > 64 {
		return false
	}
	seen := map[string]bool{}
	for _, p := range c.Packages {
		if !pluginID.MatchString(p.ID) || len(p.ID) > 96 || seen[p.ID] || !pluginDigest.MatchString(p.Digest) ||
			len(p.Version) > 40 || !pluginVersion.MatchString(p.Version) || p.Name == "" || !safeLabel(p.Name, 48) || !safeLabel(p.Description, 256) ||
			!pluginPath.MatchString(p.File) || !strings.HasSuffix(p.File, ".axplugin") ||
			strings.HasPrefix(p.File, "/") || strings.HasPrefix(p.File, ".") || path.Clean(p.File) != p.File {
			return false
		}
		seen[p.ID] = true
	}
	return true
}

// A changed digest requires a new package review, even for an unchanged
// version label. This decision never installs or grants permissions.
func (h *pluginHost) catalogUpdates(c pluginCatalog) any {
	h.mu.RLock()
	defer h.mu.RUnlock()
	updates := map[string]map[string]string{}
	for _, pkg := range c.Packages {
		decision := map[string]string{"action": "download"}
		for _, item := range h.list {
			if item.pkg.Manifest.ID != pkg.ID {
				continue
			}
			decision["version"] = item.pkg.Manifest.Version
			decision["action"] = "replace"
			if pkg.Digest == item.pkg.Digest {
				decision["action"] = "installed"
			}
			break
		}
		updates[pkg.ID] = decision
	}
	return map[string]any{"Updates": updates}
}

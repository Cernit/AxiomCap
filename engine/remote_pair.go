package main

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"
	"unicode"

	"dev.axiomcap/remote"
)

const pairLifetime = 2 * time.Minute

type trustedPC struct {
	peerInfo
	Key string `json:"key"`
}

type trustedComputers struct {
	Phone string      `json:"phone"`
	PCs   []trustedPC `json:"computers"`
}

func (c *remoteControl) load(dir string) error {
	if !filepath.IsAbs(dir) {
		return errReadInvalid
	}
	path := filepath.Join(dir, "paired-computers.json")
	raw, err := os.ReadFile(path)
	var trust trustedComputers
	if !errors.Is(err, os.ErrNotExist) {
		if err != nil || json.Unmarshal(raw, &trust) != nil || !remote.ValidID(trust.Phone) {
			return errStorage
		}
		for _, pc := range trust.PCs {
			if !remote.ValidID(pc.Key) || !recordID.MatchString(pc.ID) || pc.Code != "" || pc.ExpiresMs != 0 {
				return errStorage
			}
		}
	}
	c.store, c.trust = path, trust
	return nil
}

func (c *remoteControl) save(trust trustedComputers) error {
	data, err := json.Marshal(trust)
	if err != nil || remote.Save(c.store, data) != nil {
		return errStorage
	}
	c.trust = trust
	return nil
}

func (c *remoteControl) certificate(public []byte) (tls.Certificate, error) {
	parsed, err := x509.ParsePKIXPublicKey(public)
	key, ok := parsed.(*ecdsa.PublicKey)
	if err != nil || !ok || key.Curve != elliptic.P256() || c.sign == nil {
		return tls.Certificate{}, errReadInvalid
	}
	return remote.Certificate(caSigner{key, sha256.Sum256(public), c.sign}, x509.ExtKeyUsageServerAuth)
}

type pairing struct {
	key                        string
	info                       peerInfo
	deadline                   time.Time
	commitment, nonce, binding []byte
}

func (s *remoteServer) pendingLocked() *pairing {
	if p := s.pairing; p != nil && (!time.Now().Before(p.deadline) || time.Now().UnixMilli() >= p.info.ExpiresMs) {
		s.pairing = nil
	}
	return s.pairing
}

func (s *remoteServer) pair(r *http.Request, q remote.PairRequest) (remote.PairResponse, error) {
	c := &s.e.remote
	c.mu.Lock()
	defer c.mu.Unlock()
	var out remote.PairResponse
	if c.current != s {
		return out, errUnauthorized
	}
	key := remote.ID(r.TLS.PeerCertificates[0])
	if s.peers[key] != nil {
		return remote.PairResponse{Paired: true}, nil
	}
	p := s.pendingLocked()
	if q.Request == "" {
		if len(q.Commitment) != 32 || len(q.Nonce) != 0 || len(q.Name) > 96 || strings.TrimSpace(q.Name) == "" ||
			strings.IndexFunc(q.Name, func(ch rune) bool { return !unicode.IsPrint(ch) }) >= 0 {
			return out, errReadInvalid
		}
		// A retry from the same key supersedes its previous comparison.
		// Another computer cannot take over the pending request.
		if p != nil && p.key != key {
			return out, errReadBusy
		}
		binding, err := remote.Binding(r.TLS)
		if err != nil {
			return out, errUnauthorized
		}
		addr, _, _ := net.SplitHostPort(r.RemoteAddr)
		deadline := time.Now().Add(15 * time.Second)
		p = &pairing{key: key, deadline: deadline, commitment: q.Commitment, binding: binding, nonce: remote.Nonce(),
			info: peerInfo{ID: uid(), Client: q.Name, Address: addr, ExpiresMs: deadline.UnixMilli()}}
		s.pairing = p
		return remote.PairResponse{Request: p.info.ID, Nonce: p.nonce}, nil
	}
	if p == nil || p.key != key || p.info.ID != q.Request || p.info.Code != "" {
		return out, errUnauthorized
	}
	if q.Name != "" || len(q.Commitment) != 0 || len(q.Nonce) != 32 || !bytes.Equal(p.commitment, remote.Commit(key, q.Nonce)) {
		s.pairing = nil
		return out, errReadInvalid
	}
	p.info.Code = remote.Code(p.binding, key, c.trust.Phone, q.Nonce, p.nonce)
	p.deadline = time.Now().Add(pairLifetime)
	p.info.ExpiresMs = p.deadline.UnixMilli()
	return remote.PairResponse{Request: p.info.ID, ExpiresMs: p.info.ExpiresMs}, nil
}

func (s *remoteServer) approveLocked(id string) error {
	p := s.pendingLocked()
	if p == nil || p.info.ID != id || p.info.Code == "" {
		return errReadMissing
	}
	c := &s.e.remote
	pc := trustedPC{peerInfo: peerInfo{ID: id, Client: p.info.Client}, Key: p.key}
	next := c.trust
	next.PCs = append(slices.Clone(next.PCs), pc)
	if err := c.save(next); err != nil {
		return err
	}
	s.attachLocked(pc)
	s.peers[pc.Key].info.Address = p.info.Address
	s.pairing = nil
	return nil
}

func (c *remoteControl) forgetLocked(id string) error {
	s := c.current
	if s != nil && s.pairing != nil && s.pairing.info.ID == id {
		s.pairing = nil
		return nil
	}
	for i, pc := range c.trust.PCs {
		if pc.ID != id {
			continue
		}
		next := c.trust
		next.PCs = slices.Delete(slices.Clone(next.PCs), i, i+1)
		if err := c.save(next); err != nil {
			return err
		}
		if s != nil {
			s.revokeLocked(pc.Key)
		}
		return nil
	}
	return errReadMissing
}

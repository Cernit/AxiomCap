package main

import (
	"crypto/sha256"
	"crypto/tls"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"net"
	"strings"
	"sync"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/qlog"
)

const (
	autoBypassMaxHosts       = 1024
	autoBypassMaxStacks      = 256
	autoBypassStackThreshold = 3

	tlsAlertBadCertificate         tls.AlertError = 42
	tlsAlertUnsupportedCertificate tls.AlertError = 43
	tlsAlertCertificateRevoked     tls.AlertError = 44
	tlsAlertCertificateExpired     tls.AlertError = 45
	tlsAlertCertificateUnknown     tls.AlertError = 46
	tlsAlertUnknownCA              tls.AlertError = 48
)

var certRejectionAlerts = [...]tls.AlertError{
	tlsAlertBadCertificate,
	tlsAlertUnsupportedCertificate,
	tlsAlertCertificateRevoked,
	tlsAlertCertificateExpired,
	tlsAlertCertificateUnknown,
	tlsAlertUnknownCA,
}

func isVolatileFingerprintExt(id uint16) bool {
	switch id {
	case extServerName,
		extPadding,
		extSessionTicket,
		extPreSharedKey,
		extEarlyData,
		extKeyShare,
		extEncryptedClientHello:
		return true
	}
	return false
}

// clientHelloFingerprint computes a stable structural fingerprint of a TLS
// ClientHello (analogous to a simplified JA4), excluding per-connection and
// session-bound fields (Random, SessionID, SNI, KeyShare, Padding, Ticket, PSK, ECH).
// Returns "" if raw cannot be parsed.
func clientHelloFingerprint(raw []byte) string {
	body, ok := extractClientHelloRecord(raw)
	if !ok {
		return ""
	}
	ch, ok := parseClientHelloBytes(body)
	if !ok {
		return ""
	}

	h := sha256.New()
	var buf [4]byte
	writeU16 := func(v uint16) {
		binary.BigEndian.PutUint16(buf[:2], v)
		_, _ = h.Write(buf[:2])
	}
	writeU32 := func(v uint32) {
		binary.BigEndian.PutUint32(buf[:4], v)
		_, _ = h.Write(buf[:4])
	}

	_, _ = h.Write([]byte("tls\x00"))
	writeU16(ch.legacyVersion)

	ciphers := make([]uint16, 0, len(ch.cipherSuites))
	for _, id := range ch.cipherSuites {
		if !isGREASEUint16(id) {
			ciphers = append(ciphers, id)
		}
	}
	writeU32(uint32(len(ciphers)))
	for _, id := range ciphers {
		writeU16(id)
	}

	exts := make([]uint16, 0, len(ch.extensions))
	var supportedVersions []uint16
	for _, ext := range ch.extensions {
		if isGREASEUint16(ext.id) {
			continue
		}
		if ext.id == extSupportedVersions {
			if vers, ok := parseSupportedVersions(ext.data); ok {
				for _, v := range vers {
					if !isGREASEUint16(v) {
						supportedVersions = append(supportedVersions, v)
					}
				}
			}
		}
		if isVolatileFingerprintExt(ext.id) {
			continue
		}
		exts = append(exts, ext.id)
	}
	writeU32(uint32(len(exts)))
	for _, id := range exts {
		writeU16(id)
	}

	writeU32(uint32(len(supportedVersions)))
	for _, v := range supportedVersions {
		writeU16(v)
	}

	writeU32(uint32(len(ch.alpns)))
	for _, proto := range ch.alpns {
		writeU32(uint32(len(proto)))
		_, _ = h.Write([]byte(proto))
	}

	sum := h.Sum(nil)
	return hex.EncodeToString(sum[:16])
}

// quicClientHelloFingerprint computes a stable structural fingerprint for a
// QUIC ClientHello using the metadata exposed by crypto/tls.ClientHelloInfo.
func quicClientHelloFingerprint(info *tls.ClientHelloInfo) string {
	if info == nil {
		return ""
	}
	ciphers := make([]uint16, 0, len(info.CipherSuites))
	for _, id := range info.CipherSuites {
		if !isGREASEUint16(id) {
			ciphers = append(ciphers, id)
		}
	}
	versions := make([]uint16, 0, len(info.SupportedVersions))
	for _, v := range info.SupportedVersions {
		if !isGREASEUint16(v) {
			versions = append(versions, v)
		}
	}
	curves := make([]uint16, 0, len(info.SupportedCurves))
	for _, c := range info.SupportedCurves {
		if !isGREASEUint16(uint16(c)) {
			curves = append(curves, uint16(c))
		}
	}
	schemes := make([]uint16, 0, len(info.SignatureSchemes))
	for _, s := range info.SignatureSchemes {
		if !isGREASEUint16(uint16(s)) {
			schemes = append(schemes, uint16(s))
		}
	}
	if len(ciphers) == 0 && len(versions) == 0 && len(curves) == 0 && len(schemes) == 0 && len(info.SupportedProtos) == 0 {
		return ""
	}

	h := sha256.New()
	var buf [4]byte
	writeU16 := func(v uint16) {
		binary.BigEndian.PutUint16(buf[:2], v)
		_, _ = h.Write(buf[:2])
	}
	writeU32 := func(v uint32) {
		binary.BigEndian.PutUint32(buf[:4], v)
		_, _ = h.Write(buf[:4])
	}

	_, _ = h.Write([]byte("quic\x00"))
	for _, list := range [][]uint16{ciphers, versions, curves, schemes} {
		writeU32(uint32(len(list)))
		for _, v := range list {
			writeU16(v)
		}
	}
	writeU32(uint32(len(info.SupportedProtos)))
	for _, proto := range info.SupportedProtos {
		writeU32(uint32(len(proto)))
		_, _ = h.Write([]byte(proto))
	}

	sum := h.Sum(nil)
	return hex.EncodeToString(sum[:16])
}

func isCertRejectionAlertCode(code uint8) bool {
	switch tls.AlertError(code) {
	case tlsAlertBadCertificate,
		tlsAlertUnsupportedCertificate,
		tlsAlertCertificateRevoked,
		tlsAlertCertificateExpired,
		tlsAlertCertificateUnknown,
		tlsAlertUnknownCA:
		return true
	}
	return false
}

// certRejectionAlert reports whether err represents an explicit peer TLS
// certificate-rejection alert (42-46 or 48), excluding EOF/reset/timeout and
// non-certificate protocol alerts.
func certRejectionAlert(err error) (tls.AlertError, bool) {
	if err == nil {
		return 0, false
	}
	var opErr *net.OpError
	if errors.As(err, &opErr) && opErr.Op == "remote error" && opErr.Err != nil {
		var alert tls.AlertError
		if errors.As(opErr.Err, &alert) {
			if isCertRejectionAlertCode(uint8(alert)) {
				return alert, true
			}
			return 0, false
		}
		// Standard TCP crypto/tls wraps the unexported tls.alert type inside
		// net.OpError{Op: "remote error"}; match against canonical AlertError text.
		inner := opErr.Err.Error()
		for _, code := range certRejectionAlerts {
			if inner == code.Error() {
				return code, true
			}
		}
		return 0, false
	}
	var alert tls.AlertError
	if errors.As(err, &alert) {
		if isCertRejectionAlertCode(uint8(alert)) {
			return alert, true
		}
		return 0, false
	}
	msg := err.Error()
	for _, code := range certRejectionAlerts {
		if strings.Contains(msg, "remote error: "+code.Error()) {
			return code, true
		}
	}
	return 0, false
}

func isCertRejectionAlert(err error) bool {
	_, ok := certRejectionAlert(err)
	return ok
}

func quicCloseCertRejectionAlert(ev qlog.ConnectionClosed) (tls.AlertError, bool) {
	if ev.Initiator != qlog.InitiatorRemote || ev.ConnectionError == nil || !ev.ConnectionError.IsCryptoError() {
		return 0, false
	}
	code := uint64(*ev.ConnectionError) - 0x100
	if code <= 0xff && isCertRejectionAlertCode(uint8(code)) {
		return tls.AlertError(code), true
	}
	return 0, false
}

func quicCertRejectionAlert(err error, tracker *quicHandshakeTracker) (tls.AlertError, bool) {
	if tracker != nil {
		if alert, ok := tracker.certRejection(); ok {
			return alert, true
		}
	}
	var te *quic.TransportError
	if errors.As(err, &te) && te.Remote && te.ErrorCode.IsCryptoError() {
		code := uint64(te.ErrorCode) - 0x100
		if code <= 0xff && isCertRejectionAlertCode(uint8(code)) {
			return tls.AlertError(code), true
		}
	}
	return certRejectionAlert(err)
}

func autoBypassHost(f flow) string {
	if host := domain(f.Host); validServerName(host) {
		return host
	}
	if ip := canonicalIP(f.Host); ip != nil {
		return ip.String()
	}
	if ip := canonicalIP(f.IP); ip != nil {
		return ip.String()
	}
	return domain(f.Host)
}

type autoBypassHostKey struct {
	session string
	app     string
	hostKey string
	fp      string
}

type autoBypassStackKey struct {
	session string
	app     string
	fp      string
}

type autoBypassHostEntry struct {
	alert     tls.AlertError
	updatedAt time.Time
	seq       uint64
}

type autoBypassStackEntry struct {
	succeeded   bool
	failedHosts map[string]struct{}
	updatedAt   time.Time
	seq         uint64
}

// tlsAutoBypassTracker remembers session-scoped TLS stacks/hosts that rejected
// the capture certificate so reconnects automatically downgrade to encrypted
// passthrough without affecting other stacks or permanent user exclusions.
type tlsAutoBypassTracker struct {
	mu            sync.Mutex
	seq           uint64
	bypassedHosts map[autoBypassHostKey]autoBypassHostEntry
	stackStats    map[autoBypassStackKey]*autoBypassStackEntry
}

func (t *tlsAutoBypassTracker) nextSeqLocked() uint64 {
	t.seq++
	return t.seq
}

func (t *tlsAutoBypassTracker) shouldBypass(session, app, hostKey, fp string) bool {
	if t == nil || session == "" || hostKey == "" {
		return false
	}
	t.mu.Lock()
	defer t.mu.Unlock()
	hk := autoBypassHostKey{session: session, app: app, hostKey: hostKey, fp: fp}
	if entry, ok := t.bypassedHosts[hk]; ok {
		entry.updatedAt = time.Now()
		entry.seq = t.nextSeqLocked()
		t.bypassedHosts[hk] = entry
		return true
	}
	if fp != "" {
		sk := autoBypassStackKey{session: session, app: app, fp: fp}
		if st := t.stackStats[sk]; st != nil && !st.succeeded && len(st.failedHosts) >= autoBypassStackThreshold {
			st.updatedAt = time.Now()
			st.seq = t.nextSeqLocked()
			return true
		}
	}
	return false
}

func (t *tlsAutoBypassTracker) recordCertReject(session, app, hostKey, fp string, alert tls.AlertError) {
	if t == nil || session == "" || hostKey == "" {
		return
	}
	now := time.Now()
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.bypassedHosts == nil {
		t.bypassedHosts = make(map[autoBypassHostKey]autoBypassHostEntry)
	}
	hk := autoBypassHostKey{session: session, app: app, hostKey: hostKey, fp: fp}
	if _, exists := t.bypassedHosts[hk]; !exists && len(t.bypassedHosts) >= autoBypassMaxHosts {
		var oldestKey autoBypassHostKey
		var oldestSeq uint64
		for k, v := range t.bypassedHosts {
			if oldestSeq == 0 || v.seq < oldestSeq {
				oldestKey, oldestSeq = k, v.seq
			}
		}
		if oldestSeq != 0 {
			delete(t.bypassedHosts, oldestKey)
		}
	}
	t.bypassedHosts[hk] = autoBypassHostEntry{
		alert:     alert,
		updatedAt: now,
		seq:       t.nextSeqLocked(),
	}

	if fp == "" {
		return
	}
	st := t.ensureStackLocked(autoBypassStackKey{session: session, app: app, fp: fp}, now)
	if !st.succeeded && len(st.failedHosts) < autoBypassStackThreshold {
		if st.failedHosts == nil {
			st.failedHosts = make(map[string]struct{}, autoBypassStackThreshold)
		}
		st.failedHosts[hostKey] = struct{}{}
	}
	st.updatedAt = now
	st.seq = t.nextSeqLocked()
}

func (t *tlsAutoBypassTracker) recordSuccess(session, app, hostKey, fp string) {
	if t == nil || session == "" {
		return
	}
	now := time.Now()
	t.mu.Lock()
	defer t.mu.Unlock()
	if hostKey != "" && t.bypassedHosts != nil {
		delete(t.bypassedHosts, autoBypassHostKey{session: session, app: app, hostKey: hostKey, fp: fp})
	}
	if fp == "" {
		return
	}
	st := t.ensureStackLocked(autoBypassStackKey{session: session, app: app, fp: fp}, now)
	st.succeeded = true
	st.failedHosts = nil
	st.updatedAt = now
	st.seq = t.nextSeqLocked()
}

func (t *tlsAutoBypassTracker) ensureStackLocked(sk autoBypassStackKey, now time.Time) *autoBypassStackEntry {
	if t.stackStats == nil {
		t.stackStats = make(map[autoBypassStackKey]*autoBypassStackEntry)
	}
	if st := t.stackStats[sk]; st != nil {
		return st
	}
	if len(t.stackStats) >= autoBypassMaxStacks {
		var oldestKey autoBypassStackKey
		var oldestSeq uint64
		for k, v := range t.stackStats {
			if oldestSeq == 0 || v.seq < oldestSeq {
				oldestKey, oldestSeq = k, v.seq
			}
		}
		if oldestSeq != 0 {
			delete(t.stackStats, oldestKey)
		}
	}
	st := &autoBypassStackEntry{updatedAt: now}
	t.stackStats[sk] = st
	return st
}

func (t *tlsAutoBypassTracker) clear() {
	if t == nil {
		return
	}
	t.mu.Lock()
	t.bypassedHosts = nil
	t.stackStats = nil
	t.mu.Unlock()
}

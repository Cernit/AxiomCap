package main

import (
	"crypto/tls"
	"crypto/x509"
	"encoding/binary"
	"errors"
	"slices"

	utls "github.com/refraction-networking/utls"
)

const (
	tlsRecordTypeHandshake  = 22
	tlsHandshakeClientHello = 1

	extServerName             = 0x0000
	extStatusRequest          = 0x0005
	extSupportedGroups        = 0x000a
	extECPointFormats         = 0x000b
	extSignatureAlgorithms    = 0x000d
	extALPN                   = 0x0010
	extSCT                    = 0x0012
	extPadding                = 0x0015
	extExtendedMasterSecret   = 0x0017
	extCompressCertificate    = 0x001b
	extSessionTicket          = 0x0023
	extPreSharedKey           = 0x0029
	extEarlyData              = 0x002a
	extSupportedVersions      = 0x002b
	extPSKKeyExchangeModes    = 0x002d
	extSignatureAlgsCert      = 0x0032
	extKeyShare               = 0x0033
	extALPSOld                = 0x4469
	extALPSNew                = 0x44cd
	extEncryptedClientHello   = 0xfe0d
	extRenegotiationInfo      = 0xff01
)

type rawTLSExt struct {
	id   uint16
	data []byte
}

type parsedClientHello struct {
	legacyVersion      uint16
	cipherSuites       []uint16
	compressionMethods []uint8
	extensions         []rawTLSExt
	alpns              []string
}

type mirrorBuildStats struct {
	strippedExtensions int
	strippedCurves     int
	strippedCiphers    int
}

func isGREASEUint16(v uint16) bool {
	return (v&0x0f0f) == 0x0a0a && (v>>8) == (v&0xff)
}

// extractClientHelloRecord reassembles a complete TLS Handshake ClientHello message
// across one or more TLS records (e.g. post-quantum X25519MLKEM768 ClientHellos that
// exceed a single record or TCP segment). Returns the handshake message body (after
// the 4-byte Handshake header) and true on success.
func extractClientHelloRecord(raw []byte) ([]byte, bool) {
	var hs []byte
	off := 0
	expectedTotal := -1
	for off+5 <= len(raw) {
		recType := raw[off]
		if recType != tlsRecordTypeHandshake {
			break
		}
		if raw[off+1] != 0x03 || raw[off+2] > 0x04 {
			return nil, false
		}
		recLen := int(binary.BigEndian.Uint16(raw[off+3 : off+5]))
		off += 5
		if recLen == 0 || off+recLen > len(raw) {
			break
		}
		hs = append(hs, raw[off:off+recLen]...)
		off += recLen
		if expectedTotal < 0 && len(hs) >= 4 {
			if hs[0] != tlsHandshakeClientHello {
				return nil, false
			}
			bodyLen := int(hs[1])<<16 | int(hs[2])<<8 | int(hs[3])
			if bodyLen < 38 || bodyLen > 65536 {
				return nil, false
			}
			expectedTotal = 4 + bodyLen
		}
		if expectedTotal > 0 && len(hs) >= expectedTotal {
			return hs[4:expectedTotal], true
		}
	}
	return nil, false
}

// parseClientHelloBytes parses the body of a TLS ClientHello handshake message
// (without the 4-byte handshake header).
func parseClientHelloBytes(body []byte) (*parsedClientHello, bool) {
	// client_version (2) + random (32) + session_id_len (1)
	if len(body) < 35 {
		return nil, false
	}
	out := &parsedClientHello{
		legacyVersion: binary.BigEndian.Uint16(body[0:2]),
	}
	off := 34
	sidLen := int(body[off])
	off++
	if off+sidLen+2 > len(body) {
		return nil, false
	}
	off += sidLen

	csLen := int(binary.BigEndian.Uint16(body[off : off+2]))
	off += 2
	if csLen == 0 || csLen%2 != 0 || off+csLen+1 > len(body) {
		return nil, false
	}
	out.cipherSuites = make([]uint16, csLen/2)
	for i := range out.cipherSuites {
		out.cipherSuites[i] = binary.BigEndian.Uint16(body[off+i*2 : off+i*2+2])
	}
	off += csLen

	compLen := int(body[off])
	off++
	if compLen == 0 || off+compLen > len(body) {
		return nil, false
	}
	out.compressionMethods = append([]uint8(nil), body[off:off+compLen]...)
	off += compLen

	if off == len(body) {
		return out, true
	}
	if off+2 > len(body) {
		return nil, false
	}
	extTotal := int(binary.BigEndian.Uint16(body[off : off+2]))
	off += 2
	if off+extTotal > len(body) {
		return nil, false
	}
	extEnd := off + extTotal
	for off+4 <= extEnd {
		id := binary.BigEndian.Uint16(body[off : off+2])
		elen := int(binary.BigEndian.Uint16(body[off+2 : off+4]))
		off += 4
		if off+elen > extEnd {
			return nil, false
		}
		data := append([]byte(nil), body[off:off+elen]...)
		off += elen
		out.extensions = append(out.extensions, rawTLSExt{id: id, data: data})
		if id == extALPN {
			out.alpns = parseALPNList(data)
		}
	}
	if off != extEnd {
		return nil, false
	}
	return out, true
}

func parseALPNList(data []byte) []string {
	if len(data) < 2 {
		return nil
	}
	listLen := int(binary.BigEndian.Uint16(data[0:2]))
	if 2+listLen > len(data) {
		return nil
	}
	var protos []string
	off := 2
	end := 2 + listLen
	for off < end {
		plen := int(data[off])
		off++
		if plen == 0 || off+plen > end {
			break
		}
		protos = append(protos, string(data[off:off+plen]))
		off += plen
	}
	return protos
}

func parseUint16Vector(data []byte) ([]uint16, bool) {
	if len(data) < 2 {
		return nil, false
	}
	n := int(binary.BigEndian.Uint16(data[0:2]))
	if n%2 != 0 || 2+n != len(data) {
		return nil, false
	}
	out := make([]uint16, n/2)
	for i := range out {
		out[i] = binary.BigEndian.Uint16(data[2+i*2 : 2+i*2+2])
	}
	return out, true
}

func parseUint8Vector(data []byte) ([]uint8, bool) {
	if len(data) < 1 {
		return nil, false
	}
	n := int(data[0])
	if 1+n != len(data) {
		return nil, false
	}
	return append([]uint8(nil), data[1:1+n]...), true
}

func parseSupportedVersions(data []byte) ([]uint16, bool) {
	if len(data) < 1 {
		return nil, false
	}
	n := int(data[0])
	if n == 0 || n%2 != 0 || 1+n != len(data) {
		return nil, false
	}
	out := make([]uint16, n/2)
	for i := range out {
		out[i] = binary.BigEndian.Uint16(data[1+i*2 : 1+i*2+2])
	}
	return out, true
}

func parseKeyShareGroups(data []byte) ([]uint16, bool) {
	if len(data) < 2 {
		return nil, false
	}
	total := int(binary.BigEndian.Uint16(data[0:2]))
	if 2+total != len(data) {
		return nil, false
	}
	var groups []uint16
	off := 2
	end := 2 + total
	for off+4 <= end {
		g := binary.BigEndian.Uint16(data[off : off+2])
		klen := int(binary.BigEndian.Uint16(data[off+2 : off+4]))
		off += 4
		if off+klen > end {
			return nil, false
		}
		groups = append(groups, g)
		off += klen
	}
	return groups, off == end
}

func isClassicalUTLSCurve(id uint16) bool {
	switch utls.CurveID(id) {
	case utls.X25519, utls.CurveP256, utls.CurveP384, utls.CurveP521:
		return true
	default:
		return false
	}
}

func isSupportedUTLSCurve(id uint16) bool {
	return utls.CurveID(id) == utls.X25519MLKEM768 || isClassicalUTLSCurve(id)
}

func supportedUTLSCipherSet() map[uint16]bool {
	set := make(map[uint16]bool, 32)
	for _, c := range utls.CipherSuites() {
		set[c.ID] = true
	}
	for _, c := range utls.InsecureCipherSuites() {
		set[c.ID] = true
	}
	return set
}

var utlsSupportedCiphers = supportedUTLSCipherSet()

func filterHTTPALPNs(clientALPNs, override []string) []string {
	if len(override) > 0 {
		return slices.Clone(override)
	}
	if len(clientALPNs) == 0 {
		return nil
	}
	var httpProtos []string
	for _, p := range clientALPNs {
		if p == "h2" || p == "http/1.1" {
			httpProtos = append(httpProtos, p)
		}
	}
	if len(httpProtos) > 0 {
		return httpProtos
	}
	return slices.Clone(clientALPNs)
}

// buildMirroredUTLSSpec translates a captured ClientHello into a safe uTLS ClientHelloSpec
// using a strict extension whitelist. Stateful, session-bound, or unrecognized extensions
// are NEVER passed through via GenericExtension; they are actively stripped and counted.
func buildMirroredUTLSSpec(
	ch *parsedClientHello,
	serverName string,
	noSNI bool,
	alpnOverride []string,
) (*utls.ClientHelloSpec, mirrorBuildStats, error) {
	var stats mirrorBuildStats
	if ch == nil {
		return nil, stats, errors.New("nil client hello")
	}

	// 1. Filter cipher suites preserving exact order and GREASE slots.
	ciphers := make([]uint16, 0, len(ch.cipherSuites))
	hasNonGREASECipher := false
	for _, id := range ch.cipherSuites {
		if isGREASEUint16(id) {
			ciphers = append(ciphers, utls.GREASE_PLACEHOLDER)
			continue
		}
		if utlsSupportedCiphers[id] {
			ciphers = append(ciphers, id)
			hasNonGREASECipher = true
		} else {
			stats.strippedCiphers++
		}
	}
	if !hasNonGREASECipher {
		return nil, stats, errors.New("no supported cipher suites in client hello")
	}

	// Pre-compute filtered supported_groups so key_share stays strictly paired with it.
	allowedGroups := make(map[utls.CurveID]bool)
	var firstClassicalCurve utls.CurveID
	var hasTLS13 bool
	var offeredALPNs []string
	for _, ext := range ch.extensions {
		switch ext.id {
		case extSupportedGroups:
			if rawGroups, ok := parseUint16Vector(ext.data); ok {
				for _, g := range rawGroups {
					if isGREASEUint16(g) {
						continue
					}
					if isSupportedUTLSCurve(g) {
						cid := utls.CurveID(g)
						allowedGroups[cid] = true
						if firstClassicalCurve == 0 && isClassicalUTLSCurve(g) {
							firstClassicalCurve = cid
						}
					}
				}
			}
		case extSupportedVersions:
			if vers, ok := parseSupportedVersions(ext.data); ok {
				for _, v := range vers {
					if v == utls.VersionTLS13 {
						hasTLS13 = true
					}
				}
			}
		case extALPN:
			offeredALPNs = filterHTTPALPNs(parseALPNList(ext.data), alpnOverride)
		}
	}
	if len(offeredALPNs) == 0 && len(alpnOverride) > 0 {
		offeredALPNs = slices.Clone(alpnOverride)
	}
	if firstClassicalCurve == 0 {
		firstClassicalCurve = utls.X25519
		allowedGroups[utls.X25519] = true
		allowedGroups[utls.CurveP256] = true
	}

	// 2. Rebuild extensions strictly from the safe whitelist in original client order.
	exts := make([]utls.TLSExtension, 0, len(ch.extensions))
	hasALPNExt := false
	hasSNIExt := false

	for _, ext := range ch.extensions {
		if isGREASEUint16(ext.id) {
			exts = append(exts, &utls.UtlsGREASEExtension{})
			continue
		}
		switch ext.id {
		case extServerName:
			if !noSNI && serverName != "" {
				exts = append(exts, &utls.SNIExtension{ServerName: serverName})
				hasSNIExt = true
			}
		case extStatusRequest:
			exts = append(exts, &utls.StatusRequestExtension{})
		case extSupportedGroups:
			rawGroups, ok := parseUint16Vector(ext.data)
			if !ok {
				stats.strippedExtensions++
				continue
			}
			curves := make([]utls.CurveID, 0, len(rawGroups))
			hasClassical := false
			for _, g := range rawGroups {
				if isGREASEUint16(g) {
					curves = append(curves, utls.CurveID(utls.GREASE_PLACEHOLDER))
				} else if isSupportedUTLSCurve(g) {
					curves = append(curves, utls.CurveID(g))
					if isClassicalUTLSCurve(g) {
						hasClassical = true
					}
				} else {
					stats.strippedCurves++
				}
			}
			if !hasClassical {
				curves = append(curves, utls.X25519, utls.CurveP256)
			}
			exts = append(exts, &utls.SupportedCurvesExtension{Curves: curves})
		case extECPointFormats:
			pts, ok := parseUint8Vector(ext.data)
			if !ok || len(pts) == 0 {
				pts = []uint8{0}
			}
			exts = append(exts, &utls.SupportedPointsExtension{SupportedPoints: pts})
		case extSignatureAlgorithms:
			rawAlgs, ok := parseUint16Vector(ext.data)
			if !ok || len(rawAlgs) == 0 {
				stats.strippedExtensions++
				continue
			}
			algs := make([]utls.SignatureScheme, len(rawAlgs))
			for i, a := range rawAlgs {
				algs[i] = utls.SignatureScheme(a)
			}
			exts = append(exts, &utls.SignatureAlgorithmsExtension{SupportedSignatureAlgorithms: algs})
		case extSignatureAlgsCert:
			rawAlgs, ok := parseUint16Vector(ext.data)
			if !ok || len(rawAlgs) == 0 {
				stats.strippedExtensions++
				continue
			}
			algs := make([]utls.SignatureScheme, len(rawAlgs))
			for i, a := range rawAlgs {
				algs[i] = utls.SignatureScheme(a)
			}
			exts = append(exts, &utls.SignatureAlgorithmsCertExtension{SupportedSignatureAlgorithms: algs})
		case extALPN:
			if len(offeredALPNs) > 0 {
				exts = append(exts, &utls.ALPNExtension{AlpnProtocols: slices.Clone(offeredALPNs)})
				hasALPNExt = true
			}
		case extSCT:
			exts = append(exts, &utls.SCTExtension{})
		case extPadding:
			// Dynamically recompute padding length for the rebuilt ClientHello.
			exts = append(exts, &utls.UtlsPaddingExtension{GetPaddingLen: utls.BoringPaddingStyle})
		case extExtendedMasterSecret:
			exts = append(exts, &utls.ExtendedMasterSecretExtension{})
		case extCompressCertificate:
			if len(ext.data) >= 3 && int(ext.data[0]) == len(ext.data)-1 && ext.data[0]%2 == 0 {
				var algos []utls.CertCompressionAlgo
				for off := 1; off+2 <= len(ext.data); off += 2 {
					alg := utls.CertCompressionAlgo(binary.BigEndian.Uint16(ext.data[off : off+2]))
					switch alg {
					case utls.CertCompressionZlib, utls.CertCompressionBrotli, utls.CertCompressionZstd:
						algos = append(algos, alg)
					}
				}
				if len(algos) > 0 {
					exts = append(exts, &utls.UtlsCompressCertExtension{Algorithms: algos})
				} else {
					stats.strippedExtensions++
				}
			} else {
				stats.strippedExtensions++
			}
		case extSessionTicket:
			// Never replay client session ticket bytes; emit empty ticket extension.
			exts = append(exts, &utls.SessionTicketExtension{})
		case extPreSharedKey, extEarlyData:
			// Client-local session state: always strip.
			stats.strippedExtensions++
		case extSupportedVersions:
			rawVers, ok := parseSupportedVersions(ext.data)
			if !ok {
				stats.strippedExtensions++
				continue
			}
			var vers []uint16
			hasRealVer := false
			for _, v := range rawVers {
				if isGREASEUint16(v) {
					vers = append(vers, utls.GREASE_PLACEHOLDER)
				} else if v == utls.VersionTLS13 || v == utls.VersionTLS12 {
					vers = append(vers, v)
					hasRealVer = true
				}
			}
			if !hasRealVer {
				vers = []uint16{utls.VersionTLS13, utls.VersionTLS12}
			}
			exts = append(exts, &utls.SupportedVersionsExtension{Versions: vers})
		case extPSKKeyExchangeModes:
			modes, ok := parseUint8Vector(ext.data)
			if !ok || len(modes) == 0 {
				modes = []uint8{utls.PskModeDHE}
			}
			exts = append(exts, &utls.PSKKeyExchangeModesExtension{Modes: modes})
		case extKeyShare:
			rawGroups, ok := parseKeyShareGroups(ext.data)
			if !ok {
				stats.strippedExtensions++
				continue
			}
			var shares []utls.KeyShare
			hasClassicalShare := false
			for _, g := range rawGroups {
				if isGREASEUint16(g) {
					shares = append(shares, utls.KeyShare{
						Group: utls.CurveID(utls.GREASE_PLACEHOLDER),
						Data:  []byte{0},
					})
				} else if isSupportedUTLSCurve(g) && allowedGroups[utls.CurveID(g)] {
					// Leave Data nil so uTLS generates the proxy's own ephemeral key share.
					shares = append(shares, utls.KeyShare{Group: utls.CurveID(g)})
					if isClassicalUTLSCurve(g) {
						hasClassicalShare = true
					}
				}
			}
			// uTLS v1.8.2 TLS 1.3 handshake requires KeyShareKeys.Ecdhe != nil, which is
			// only populated by a classical curve share (not X25519MLKEM768 alone).
			if hasTLS13 && !hasClassicalShare {
				shares = append(shares, utls.KeyShare{Group: firstClassicalCurve})
			}
			if len(shares) > 0 {
				exts = append(exts, &utls.KeyShareExtension{KeyShares: shares})
			}
		case extALPSOld:
			protos := parseALPNList(ext.data)
			if matched := matchALPSProtocols(protos, offeredALPNs); len(matched) > 0 {
				exts = append(exts, &utls.ApplicationSettingsExtension{SupportedProtocols: matched})
			} else {
				stats.strippedExtensions++
			}
		case extALPSNew:
			protos := parseALPNList(ext.data)
			if matched := matchALPSProtocols(protos, offeredALPNs); len(matched) > 0 {
				exts = append(exts, &utls.ApplicationSettingsExtensionNew{SupportedProtocols: matched})
			} else {
				stats.strippedExtensions++
			}
		case extEncryptedClientHello:
			// Never pass raw ECH bytes through; emit fresh GREASE ECH if supported.
			exts = append(exts, &utls.GREASEEncryptedClientHelloExtension{})
		case extRenegotiationInfo:
			exts = append(exts, &utls.RenegotiationInfoExtension{
				Renegotiation: utls.RenegotiateOnceAsClient,
			})
		default:
			// Unknown extension: always strip (never use GenericExtension).
			stats.strippedExtensions++
		}
	}

	if !hasALPNExt && len(alpnOverride) > 0 {
		exts = append(exts, &utls.ALPNExtension{AlpnProtocols: slices.Clone(alpnOverride)})
	}
	if !noSNI && serverName != "" && !hasSNIExt {
		exts = append([]utls.TLSExtension{&utls.SNIExtension{ServerName: serverName}}, exts...)
	}

	spec := &utls.ClientHelloSpec{
		CipherSuites:       ciphers,
		CompressionMethods: []uint8{0},
		Extensions:         exts,
		TLSVersMin:         utls.VersionTLS12,
		TLSVersMax:         utls.VersionTLS13,
	}
	if !hasTLS13 {
		spec.TLSVersMax = utls.VersionTLS12
	}
	return spec, stats, nil
}

func matchALPSProtocols(alpsProtos, offeredALPNs []string) []string {
	if len(alpsProtos) == 0 || len(offeredALPNs) == 0 {
		return nil
	}
	var out []string
	for _, p := range alpsProtos {
		if (p == "h2" || p == "http/1.1") && slices.Contains(offeredALPNs, p) {
			out = append(out, p)
		}
	}
	return out
}

func captureUTLSConnectionState(cs utls.ConnectionState) (upstreamBundle, bool) {
	return captureConnectionState(tls.ConnectionState{
		PeerCertificates:            cs.PeerCertificates,
		SignedCertificateTimestamps: cs.SignedCertificateTimestamps,
		OCSPResponse:                cs.OCSPResponse,
		NegotiatedProtocol:          cs.NegotiatedProtocol,
	})
}

// verifyUpstreamCertificates validates peer certificates against roots and serverName
// when normal domain verification is active, preserving upstream security parity even
// though VerifyConnection captures the bundle first.
func verifyUpstreamCertificates(certs []*x509.Certificate, serverName string, roots *x509.CertPool) error {
	if len(certs) == 0 {
		return errors.New("tls: server sent no certificates")
	}
	opts := x509.VerifyOptions{
		DNSName:       serverName,
		Roots:         roots,
		Intermediates: x509.NewCertPool(),
	}
	for _, ic := range certs[1:] {
		opts.Intermediates.AddCert(ic)
	}
	_, err := certs[0].Verify(opts)
	return err
}

func isCertVerifyError(err error) bool {
	if err == nil {
		return false
	}
	var unknownAuth x509.UnknownAuthorityError
	var hostErr x509.HostnameError
	var certInvalid x509.CertificateInvalidError
	var sysRootsErr x509.SystemRootsError
	return errors.As(err, &unknownAuth) ||
		errors.As(err, &hostErr) ||
		errors.As(err, &certInvalid) ||
		errors.As(err, &sysRootsErr)
}

package remote

import (
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"encoding/binary"
	"fmt"
	"time"
)

// PairLifetime starts when both peers can display the comparison code.
const PairLifetime = 5 * time.Minute

// A pairing uses two POSTs. The PC commits before seeing the phone nonce,
// then opens its commitment on a connection pinned to the first phone key.
// The six digits never travel over the wire.
type PairRequest struct {
	Name       string `json:"name,omitempty"`
	Commitment []byte `json:"commitment,omitempty"`
	Request    string `json:"request,omitempty"`
	Nonce      []byte `json:"nonce,omitempty"`
}

type PairResponse struct {
	Request   string `json:"request,omitempty"`
	Nonce     []byte `json:"nonce,omitempty"`
	Paired    bool   `json:"paired,omitempty"`
	ExpiresMs int64  `json:"expiresMs,omitempty"`
}

func Nonce() []byte {
	b := make([]byte, sha256.Size)
	rand.Read(b)
	return b
}

func Commit(pc string, nonce []byte) []byte {
	h := sha256.New()
	h.Write([]byte("AxiomCap/pair/commit/v1"))
	h.Write([]byte(pc))
	h.Write(nonce)
	return h.Sum(nil)
}

// RFC 9266 channel binding of the initial TLS connection. TLS exporters do
// not include the client certificate, so bind both identities explicitly.
func Binding(cs *tls.ConnectionState) ([]byte, error) {
	return cs.ExportKeyingMaterial("EXPORTER-Channel-Binding", nil, 32)
}

func Code(binding []byte, pc, phone string, clientNonce, serverNonce []byte) string {
	h := sha256.New()
	h.Write([]byte("AxiomCap/pair/compare/v1"))
	h.Write(binding)
	h.Write([]byte(pc))
	h.Write([]byte(phone))
	h.Write(clientNonce)
	h.Write(serverNonce)
	return fmt.Sprintf("%06d", binary.BigEndian.Uint64(h.Sum(nil))%1_000_000)
}

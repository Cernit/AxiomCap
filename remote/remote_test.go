package remote

import (
	"bytes"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

func TestIdentityFollowsKeyAndRole(t *testing.T) {
	generate := func() *ecdsa.PrivateKey {
		k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		return k
	}
	issue := func(key *ecdsa.PrivateKey, usage x509.ExtKeyUsage) *x509.Certificate {
		cert, err := Certificate(key, usage)
		if err != nil {
			t.Fatal(err)
		}
		return cert.Leaf
	}
	const client, server = x509.ExtKeyUsageClientAuth, x509.ExtKeyUsageServerAuth
	key := generate()
	original, renewed := issue(key, server), issue(key, server)
	pin := ID(original)
	if !ValidID(pin) || ValidID(strings.ToUpper(pin)) || ValidID(pin[:12]) || ValidID(strings.Repeat("z", 64)) ||
		bytes.Equal(original.Raw, renewed.Raw) || ID(renewed) != pin {
		t.Fatal("identity must be the canonical hash of the public key")
	}
	cs := tls.ConnectionState{Version: tls.VersionTLS13, PeerCertificates: []*x509.Certificate{renewed}}
	if Verify(cs, server, pin) != nil || Verify(cs, server, "") != nil || Verify(cs, client, pin) != ErrIdentity {
		t.Fatal("expected a renewed server certificate only")
	}
	for _, test := range []struct {
		name string
		leaf *x509.Certificate
	}{
		{"another key", issue(generate(), server)},
		{"wrong role", issue(key, client)},
		{"expired", issue(key, server)},
		{"corrupt signature", issue(key, server)},
	} {
		switch test.name {
		case "expired":
			test.leaf.NotAfter = time.Now().Add(-time.Hour)
		case "corrupt signature":
			test.leaf.Signature[0] ^= 1
		}
		cs.PeerCertificates = []*x509.Certificate{test.leaf}
		if Verify(cs, server, pin) != ErrIdentity {
			t.Error("accepted", test.name)
		}
	}
	for _, chain := range [][]*x509.Certificate{nil, {original, renewed}} {
		cs.PeerCertificates = chain
		if Verify(cs, server, pin) != ErrIdentity {
			t.Error("invalid chain accepted")
		}
	}
	cs.Version, cs.PeerCertificates = tls.VersionTLS12, []*x509.Certificate{original}
	if Verify(cs, server, pin) != ErrIdentity {
		t.Fatal("downgrade accepted")
	}
}

// Fixed wire values also catch changes to field order, labels and zero padding.
func TestPairingVector(t *testing.T) {
	pc, phone := strings.Repeat("a", 64), strings.Repeat("b", 64)
	binding, a, b := bytes.Repeat([]byte{33}, 32), bytes.Repeat([]byte{2}, 32), bytes.Repeat([]byte{3}, 32)
	if got := hex.EncodeToString(Commit(pc, a)); got != "98037a696c96246352db74f850859fd967827a6809dec5babbe05528a0844dd4" {
		t.Fatal(got)
	}
	if got := Code(binding, pc, phone, a, b); got != "066274" {
		t.Fatal(got)
	}
}

func TestSaveReplacesPrivateFile(t *testing.T) {
	dir := t.TempDir()
	p := filepath.Join(dir, "devices.json")
	for _, s := range []string{"old previously paired computers", "new"} {
		if err := Save(p, []byte(s)); err != nil {
			t.Fatal(err)
		}
		b, err := os.ReadFile(p)
		if err != nil || string(b) != s {
			t.Fatalf("contents %q, %v", b, err)
		}
		info, err := os.Stat(p)
		if err != nil || runtime.GOOS != "windows" && info.Mode().Perm()&0077 != 0 {
			t.Fatalf("not private: %v, %v", info, err)
		}
	}
	// A failed replacement cannot remove the original destination or leak
	// the scratch file containing the pending key or trust list.
	if err := Save(dir, []byte("sensitive")); err == nil {
		t.Fatal("replaced a directory")
	}
	if files, err := os.ReadDir(dir); err != nil || len(files) != 1 || files[0].Name() != "devices.json" {
		t.Fatal(files, err)
	}
}

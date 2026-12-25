package main

import (
	"crypto/tls"
	"errors"
	"net"
	"net/http"
	"net/netip"
	"os"
	"strings"
	"testing"
	"time"

	"dev.axiomcap/remote"
)

func TestRemoteLANRequiresExplicitPrivateInterface(t *testing.T) {
	e := newEngine()
	root := t.TempDir()
	for _, link := range []string{"", "localhost", "0.0.0.0/0", "10.0.0.2/7", "192.168.1.1/15", "172.16.1.1/11", "127.0.0.1/8", "169.254.1.1/16",
		"2001:db8::1/64", "::ffff:192.168.1.1/120", "192.168.0.1/32", "203.0.113.1/24"} {
		if _, err := e.remoteCommand(command{Op: "remoteStartLAN", Path: root, LAN: link}); err == nil || e.remote.current != nil {
			t.Fatal("invalid LAN request started a listener", link)
		}
	}
	if _, err := e.remoteCommand(command{Op: "remoteStart", Path: root, LAN: "192.168.1.2/24"}); err == nil {
		t.Fatal("loopback start accepted LAN")
	}
	for _, link := range []string{"10.0.0.2/8", "172.16.0.2/12", "192.168.23.4/24"} {
		p, err := remoteLANPrefix(link)
		if err != nil || p.String() != link {
			t.Fatal("bad private link", link, err)
		}
	}
	d := startRemoteTest(t)
	if _, err := d.e.remoteCommand(command{Op: "remoteStartLAN", Path: d.root, LAN: "192.168.1.2/24"}); err != errReadBusy {
		t.Fatal("implicit transport switch", err)
	}
}

func TestRemoteMutualTLSRestartAndIdentity(t *testing.T) {
	d := startRemoteTest(t)
	host := strings.TrimPrefix(d.base, "https://")
	if c, err := tls.Dial("tcp4", host, &tls.Config{InsecureSkipVerify: true, MaxVersion: tls.VersionTLS12}); err == nil {
		c.Close()
		t.Fatal("accepted old TLS")
	}
	unauth := &http.Client{Transport: &http.Transport{TLSClientConfig: &tls.Config{InsecureSkipVerify: true}}, Timeout: time.Second}
	defer unauth.CloseIdleConnections()
	if r, err := unauth.Get(d.base + "/"); err == nil {
		r.Body.Close()
		t.Fatal("no client certificate")
	}
	if r, err := unauth.Get("http://" + host + "/"); err == nil {
		r.Body.Close()
		if r.StatusCode < 400 {
			t.Fatal("accepted plaintext")
		}
	}
	p := d.pair("laptop")
	d.post(p, "capabilities", "{}", 200, nil)
	// A new client at the same IP with the same display name still needs
	// a fresh comparison. The first client remains usable.
	other := d.request("laptop")
	d.post(p, "capabilities", "{}", 200, nil)
	d.host(command{Op: "remoteRevoke", ID: other.id})
	d.post(other, "capabilities", "{}", 401, nil)
	d.post(other, "unpair", "{}", 401, nil)
	d.host(command{Op: "remoteStop"})
	saved := d.e.remote.sign
	d.e = newEngine()
	d.e.remote.sign = saved
	d.reopen(p, other)
	d.post(p, "capabilities", "{}", 200, nil)
	d.post(other, "capabilities", "{}", 401, nil)
	d.post(p, "unpair", "{}", 200, nil)
	d.post(p, "capabilities", "{}", 401, nil)
	fresh := d.pair("laptop")
	d.host(command{Op: "remoteStop"})
	d.setIdentity()
	d.reopen(fresh)
	if r, err := fresh.http.Get(d.base + "/"); err == nil {
		r.Body.Close()
		t.Fatal("trusted a replacement phone")
	} else if !errors.Is(err, remote.ErrIdentity) {
		t.Fatal("expected an identity mismatch", err)
	}
	if len(d.host(command{Op: "remoteStatus"}).Peers) != 0 {
		t.Fatal("new key inherited trust")
	}
}

func TestPairCommitmentBindsComputer(t *testing.T) {
	d := startRemoteTest(t)
	a, b := d.computer(), d.computer()
	nonce := remote.Nonce()
	start := remote.PairRequest{Name: "office PC", Commitment: remote.Commit(a.key, nonce)}
	var offer remote.PairResponse
	d.post(a, "pair", start, 200, &offer)
	if len(d.host(command{Op: "remoteStatus"}).Peers) != 0 {
		t.Fatal("showed a code before commitment was opened")
	}
	if _, err := d.e.remoteCommand(command{Op: "remoteApprove", ID: offer.Request}); err != errReadMissing {
		t.Fatal(err)
	}
	d.post(b, "pair", start, 429, nil)
	original := offer.Request
	d.post(a, "pair", start, 200, &offer)
	if original == offer.Request {
		t.Fatal("reused comparison")
	}
	d.post(a, "pair", remote.PairRequest{Request: original, Nonce: nonce}, 401, nil)
	open := remote.PairRequest{Request: offer.Request, Nonce: nonce}
	d.post(b, "pair", open, 401, nil)
	d.post(a, "pair", remote.PairRequest{Request: offer.Request, Nonce: remote.Nonce()}, 400, nil)
	d.post(a, "pair", open, 401, nil)
	d.post(a, "capabilities", "{}", 401, nil)
	d.pair("office PC")
}

func TestRemoteLANRejectOffLinkBeforeTLS(t *testing.T) {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	filter := subnetListener{ln, netip.MustParsePrefix("10.0.0.1/24")}
	done := make(chan struct{})
	go func() {
		defer close(done)
		c, err := filter.Accept()
		if err == nil {
			c.Close()
			t.Error("accepted off-link connection")
		}
	}()
	c, err := net.DialTimeout("tcp4", ln.Addr().String(), time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	_ = c.SetReadDeadline(time.Now().Add(time.Second))
	if _, err := c.Read(make([]byte, 1)); err == nil || errors.Is(err, os.ErrDeadlineExceeded) {
		t.Fatal("off-link connection not closed", err)
	}
	ln.Close()
	<-done
}

// Standalone client for RootProxyTest on the Android emulator. Built from
// engine/ using that module's quic-go, never included in the APK.
package main

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"golang.org/x/net/dns/dnsmessage"
)

func request(roots *x509.CertPool, socket *net.UDPConn, peer *net.UDPAddr, version quic.Version) error {
	tr := &http3.Transport{
		TLSClientConfig: &tls.Config{RootCAs: roots},
		QUICConfig:      &quic.Config{Versions: []quic.Version{version}},
		Dial: func(ctx context.Context, _ string, cfg *tls.Config, conf *quic.Config) (*quic.Conn, error) {
			return quic.Dial(ctx, socket, peer, cfg, conf)
		},
	}
	defer tr.Close()
	return expectBlocked(tr, 3)
}

func tcpRequest(roots *x509.CertPool, addr string) error {
	tr := &http.Transport{
		TLSClientConfig: &tls.Config{RootCAs: roots},
		Protocols:       new(http.Protocols),
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return new(net.Dialer).DialContext(ctx, "tcp", addr)
		},
	}
	tr.Protocols.SetHTTP2(true)
	defer tr.CloseIdleConnections()
	// Reuse the TLS session. A successful connect alone cannot detect a
	// path which diverts SYN but loses the third ACK or later payloads.
	for range 3 {
		if err := expectBlocked(tr, 2); err != nil {
			return err
		}
	}
	return nil
}

func expectBlocked(tr http.RoundTripper, major int) error {
	client := http.Client{Transport: tr, Timeout: 4 * time.Second}
	resp, err := client.Get("https://udp.axiom.test/local")
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if _, err := io.Copy(io.Discard, resp.Body); err != nil {
		return err
	}
	if resp.StatusCode != http.StatusForbidden || resp.ProtoMajor != major {
		return fmt.Errorf("unexpected response %s %d", resp.Proto, resp.StatusCode)
	}
	return nil
}

var echoPorts = []int{18881, 18882}

// Run on the host. Only the emulator loopback alias can reach these
// local origins from the guest.
func serve() {
	listener, err := net.Listen("tcp4", "127.0.0.1:18881")
	if err != nil {
		panic(err)
	}
	defer listener.Close()
	v6, err := net.Listen("tcp6", "[::1]:18881")
	if err != nil {
		panic(err)
	}
	defer v6.Close()
	go serveTCP(v6)
	for network, addr := range map[string]string{"udp4": "127.0.0.1", "udp6": "::1"} {
		for _, port := range echoPorts {
			c, err := net.ListenUDP(network, &net.UDPAddr{IP: net.ParseIP(addr), Port: port})
			if err != nil {
				panic(err)
			}
			go func() {
				buf := make([]byte, 65535)
				for {
					n, peer, err := c.ReadFromUDP(buf)
					if err != nil {
						return
					}
					c.WriteToUDP(buf[:n], peer)
				}
			}()
		}
	}
	fmt.Println("Dual-stack TCP and UDP echo ready")
	serveTCP(listener)
}

func serveTCP(listener net.Listener) {
	for {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		go func() {
			defer conn.Close()
			conn.SetDeadline(time.Now().Add(30 * time.Second))
			io.Copy(conn, conn)
		}()
	}
}

func datagrams(network, host string, sizes ...int) error {
	// Send to two destinations from one unconnected socket. Replies must
	// retain their original source, payload and datagram boundary.
	c, err := net.ListenUDP(network, nil)
	if err != nil {
		return err
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(4 * time.Second))
	for _, size := range sizes {
		for _, port := range echoPorts {
			dest := &net.UDPAddr{IP: net.ParseIP(host), Port: port}
			msg := bytes.Repeat([]byte{byte(port)}, size)
			if _, err := c.WriteToUDP(msg, dest); err != nil {
				return err
			}
			buf := make([]byte, 65535)
			n, peer, err := c.ReadFromUDP(buf)
			if err != nil {
				return fmt.Errorf("echo %s size %d: %w", dest, size, err)
			}
			if !bytes.Equal(msg, buf[:n]) || peer.String() != dest.String() {
				return fmt.Errorf("bad %d byte reply from %v, want %d from %v", n, peer, size, dest)
			}
		}
	}
	return nil
}

func echoStream(network, addr string) error {
	c, err := net.DialTimeout(network, addr, 4*time.Second)
	if err != nil {
		return err
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(4 * time.Second))
	messages := []string{"axiom-", "stream-", "2026"}
	if network == "tcp6" {
		messages = append(messages, strings.Repeat("6", 8192)) // span multiple TUN packets
	}
	for _, s := range messages {
		if _, err := io.WriteString(c, s); err != nil {
			return err
		}
		b := make([]byte, len(s))
		if _, err := io.ReadFull(c, b); err != nil {
			return err
		}
		if string(b) != s {
			return fmt.Errorf("unexpected TCP echo")
		}
	}
	return nil
}

func echoTraffic() error {
	if err := echoStream("tcp4", "10.0.2.2:18881"); err != nil {
		return err
	}
	if err := datagrams("udp4", "10.0.2.2", 17, 1350, 4096); err != nil {
		return err
	}
	// Some emulator networks drop IPv6 fragments even without a proxy.
	// Keep a separate direct baseline for that case.
	return datagrams("udp6", "fec0::2", 17, 1200, 1350)
}

func blockedDNS() error {
	// Exercise connected socket attribution, too. A domain rule rejects
	// the DNS query locally; the instrumentation checks its recorded name.
	dns, err := net.Dial("udp4", "192.0.2.7:53")
	if err != nil {
		return err
	}
	defer dns.Close()
	q := dnsmessage.Message{Header: dnsmessage.Header{ID: 42}, Questions: []dnsmessage.Question{{Name: dnsmessage.MustNewName("blocked.axiom.test."), Type: dnsmessage.TypeA, Class: dnsmessage.ClassINET}}}
	wire, err := q.Pack()
	if err != nil {
		return err
	}
	dns.SetDeadline(time.Now().Add(300 * time.Millisecond))
	if _, err = dns.Write(wire); err != nil {
		return err
	}
	if _, err = dns.Read(make([]byte, 512)); !os.IsTimeout(err) {
		return fmt.Errorf("expected DNS block, got %v", err)
	}
	return nil
}

func main() {
	if len(os.Args) == 2 && os.Args[1] == "serve" {
		serve()
		return
	}
	if len(os.Args) == 2 && os.Args[1] == "echo6-large" {
		if err := datagrams("udp6", "fec0::2", 4096); err != nil {
			fmt.Println(err)
			return
		}
		fmt.Println("OK")
		return
	}
	if len(os.Args) == 2 && os.Args[1] == "echo" {
		if err := echoTraffic(); err != nil {
			fmt.Println(err)
			return
		}
		fmt.Println("OK")
		return
	}
	localOnly := len(os.Args) == 3 && os.Args[2] == "local"
	tcpOnly := len(os.Args) == 3 && os.Args[2] == "tcp"
	if len(os.Args) != 2 && !localOnly && !tcpOnly {
		fmt.Println("expected the public debug CA")
		return
	}
	der, err := base64.StdEncoding.DecodeString(os.Args[1])
	if err != nil {
		fmt.Println(err)
		return
	}
	cert, err := x509.ParseCertificate(der)
	if err != nil {
		fmt.Println(err)
		return
	}
	roots := x509.NewCertPool()
	roots.AddCert(cert)
	for _, addr := range []string{"192.0.2.7:443", "[2001:db8::7]:8443"} {
		if err := tcpRequest(roots, addr); err != nil {
			fmt.Println("HTTP/2", addr, err)
			return
		}
		if tcpOnly {
			continue
		}
		peer, err := net.ResolveUDPAddr("udp", addr)
		if err != nil {
			fmt.Println(err)
			return
		}
		network := "udp6"
		if peer.IP.To4() != nil {
			network = "udp4"
		}
		for _, version := range []quic.Version{quic.Version1, quic.Version2} {
			// Keep all four sockets attributable in /proc while the engine
			// consumes the last datagrams of each closed QUIC connection.
			socket, err := net.ListenUDP(network, nil)
			if err != nil {
				fmt.Println(err)
				return
			}
			defer socket.Close()
			if err := request(roots, socket, peer, version); err != nil {
				fmt.Println(addr, version, err)
				return
			}
		}
	}
	if !localOnly && !tcpOnly {
		if err := echoTraffic(); err != nil {
			fmt.Println(err)
			return
		}
		if err := echoStream("tcp6", "[fec0::2]:18881"); err != nil {
			fmt.Println("IPv6 echo", err)
			return
		}
		if err := blockedDNS(); err != nil {
			fmt.Println(err)
			return
		}
	}
	fmt.Println("OK")
}

package main

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

type bufferedConn struct {
	net.Conn
	reader io.Reader
	closed chan struct{}
	once   sync.Once
}

func (c *bufferedConn) Read(b []byte) (int, error) { return c.reader.Read(b) }
func (c *bufferedConn) Close() error {
	c.once.Do(func() { close(c.closed) })
	return c.Conn.Close()
}

type singleListener struct {
	client *bufferedConn
	sent   bool
}

func (l *singleListener) Accept() (net.Conn, error) {
	if !l.sent {
		l.sent = true
		return l.client, nil
	}
	<-l.client.closed
	return nil, net.ErrClosed
}
func (l *singleListener) Close() error   { return l.client.Close() }
func (l *singleListener) Addr() net.Addr { return l.client.LocalAddr() }

// Parse just the unencrypted ClientHello, retaining every byte for the upstream.
type inspectConn struct {
	net.Conn
	r io.Reader
}

func (s inspectConn) Read(b []byte) (int, error) { return s.r.Read(b) }
func (s inspectConn) Write([]byte) (int, error)  { return 0, io.EOF }
func hello(conn net.Conn, r io.Reader) (string, io.Reader) {
	var saved bytes.Buffer
	var name string
	probe := inspectConn{conn, io.TeeReader(io.LimitReader(r, 65536), &saved)}
	_ = tls.Server(probe, &tls.Config{GetConfigForClient: func(h *tls.ClientHelloInfo) (*tls.Config, error) {
		name = domain(h.ServerName)
		return nil, io.EOF
	}}).Handshake()
	return name, io.MultiReader(&saved, r)
}
func (f flow) addr() string { return net.JoinHostPort(f.IP, strconv.Itoa(f.Port)) }
func inspectPort(port int) bool {
	switch port {
	case 80, 443, 3000, 5000, 8000, 8080, 8081, 8443, 8888, 9000:
		return true
	}
	return false
}

func (e *Engine) tcp(ctx context.Context, f flow, conn net.Conn, cert *tls.Certificate) {
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()
	c, session, active := e.config()
	if ctx != active || ctx.Err() != nil {
		return
	}
	f.Protocol = "TCP"
	reader := bufio.NewReader(conn)
	var data io.Reader = reader
	httpMode, secure := false, false
	inspect := c.Mode == "debug"
	for _, r := range c.Rules {
		if r.Enabled && r.Host != "" && (r.Action == "block" || r.Action == "allow") {
			inspect = true
			break
		}
	}
	if inspect && inspectPort(f.Port) {
		_ = conn.SetReadDeadline(time.Now().Add(8 * time.Second))
		if b, err := reader.Peek(1); err == nil {
			if b[0] == 22 {
				f.Host, data = hello(conn, reader)
				f.Protocol = "TLS"
				secure = c.Mode == "debug" && cert != nil && c.Target != "" && f.App == c.Target && f.Host != "" && domain(c.TLSHost) == f.Host
			} else if b[0] >= 'A' && b[0] <= 'Z' {
				prefix, _ := reader.Peek(4)
				switch string(prefix) {
				case "GET ", "POST", "PUT ", "PATC", "DELE", "HEAD", "OPTI", "TRAC":
					httpMode = true
				}
			}
		}
		_ = conn.SetReadDeadline(time.Time{})
	}
	if ctx.Err() != nil {
		return
	}
	if httpMode {
		client := &bufferedConn{Conn: conn, reader: data, closed: make(chan struct{})}
		e.serve(ctx, client, e.handler(f, f.addr(), false, session))
		return
	}
	x := e.record(f, session)
	x.Note = "未解析正文 · " + f.addr()
	if f.Protocol == "TLS" {
		x.Note = "TLS 加密，未捕获 HTTP 正文 · " + f.addr()
	}
	r := c.match(f, nil, 0, "block", "allow")
	x.hit(r)
	if r != nil && (c.Mode != "debug" || r.Action == "block") {
		e.put(x)
		if r.Action == "block" {
			return
		}
	}
	if secure {
		raw := &bufferedConn{Conn: conn, reader: data, closed: make(chan struct{})}
		t := tls.Server(raw, &tls.Config{Certificates: []tls.Certificate{*cert}, NextProtos: []string{"http/1.1"}, MinVersion: tls.VersionTLS12})
		_ = t.SetDeadline(time.Now().Add(12 * time.Second))
		if err := t.HandshakeContext(ctx); err != nil {
			x.State = "握手失败"
			x.Note = "检查测试应用证书信任与 ALPN · " + err.Error()
			e.put(x)
			return
		}
		_ = t.SetDeadline(time.Time{})
		f.Source = "VPN · 调试证书"
		e.serve(ctx, &bufferedConn{Conn: t, reader: t, closed: make(chan struct{})}, e.handler(f, f.addr(), true, session))
		return
	}
	if c.Mode == "debug" {
		e.put(x)
	}
	d := net.Dialer{Timeout: 12 * time.Second}
	remote, err := d.DialContext(ctx, "tcp", f.addr())
	if err != nil {
		if c.Mode == "debug" {
			x.State = "连接失败"
			x.Note = err.Error()
			e.put(x)
		}
		return
	}
	defer remote.Close()
	cancel := context.AfterFunc(ctx, func() { _ = remote.Close() })
	defer cancel()
	if c.Mode == "debug" {
		x.State = "已连接"
		e.put(x)
	}
	go func() {
		_, _ = io.Copy(remote, data)
		_ = remote.(*net.TCPConn).CloseWrite()
	}()
	n, _ := io.Copy(conn, remote)
	if c.Mode == "debug" {
		x.Size = n
		x.State = "连接结束"
		x.Duration = time.Now().UnixMilli() - x.At
		e.put(x)
	}
}
func (e *Engine) serve(ctx context.Context, client *bufferedConn, h http.Handler) {
	server := http.Server{Handler: h, ReadHeaderTimeout: 20 * time.Second, IdleTimeout: 90 * time.Second, MaxHeaderBytes: 128 << 10,
		BaseContext: func(net.Listener) context.Context { return ctx }}
	_ = server.Serve(&singleListener{client: client})
}
func dnsName(buf []byte) string {
	var p dnsmessage.Parser
	h, err := p.Start(buf)
	if err != nil || h.Response {
		return ""
	}
	q, err := p.Question()
	if err != nil {
		return ""
	}
	return domain(q.Name.String())
}
func (e *Engine) udp(ctx context.Context, f flow, conn net.Conn) {
	defer conn.Close()
	cancel := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer cancel()
	f.Protocol = "UDP"
	if f.Port == 53 {
		f.Protocol = "DNS"
	}
	if f.Port == 443 {
		f.Protocol = "UDP/443"
	}
	buf := make([]byte, 65535)
	var upstream net.Conn
	for {
		_ = conn.SetReadDeadline(time.Now().Add(60 * time.Second))
		n, err := conn.Read(buf)
		if err != nil {
			return
		}
		c, s, active := e.config()
		if ctx != active || ctx.Err() != nil {
			return
		}
		if f.Port == 53 {
			f.Host = dnsName(buf[:n])
		}
		r := c.match(f, nil, 0, "block", "allow")
		if r != nil || c.Mode == "debug" && (upstream == nil || f.Port == 53) {
			x := e.record(f, s)
			x.State = "数据报"
			x.Note = fmt.Sprintf("%s · 未解析正文", f.addr())
			x.Size = int64(n)
			x.hit(r)
			e.put(x)
		}
		if r != nil && r.Action == "block" {
			continue
		}
		if upstream == nil {
			d := net.Dialer{Timeout: 10 * time.Second}
			upstream, err = d.DialContext(ctx, "udp", f.addr())
			if err != nil {
				return
			}
			defer upstream.Close()
			go func(remote net.Conn) {
				b := make([]byte, 65535)
				for {
					count, err := remote.Read(b)
					if err != nil {
						return
					}
					_ = conn.SetReadDeadline(time.Now().Add(60 * time.Second))
					if _, err = conn.Write(b[:count]); err != nil {
						return
					}
				}
			}(upstream)
		}
		if _, err = upstream.Write(buf[:n]); err != nil {
			return
		}
	}
}
func (e *Engine) startLab() error {
	if e.labAddress != "" {
		return nil
	}
	listener, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return err
	}
	e.labAddress = listener.Addr().String()
	srv := &http.Server{ReadTimeout: 5 * time.Second, WriteTimeout: 5 * time.Second, Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.Header().Set("X-Axiom-Lab", "origin")
		page := r.URL.Query().Get("page")
		if page == "" {
			page = "1"
		}
		items := `["松树","银杏"]`
		if page == "2" {
			items = `["枫树","白桦"]`
		}
		if strings.HasPrefix(r.URL.Path, "/ads") {
			items = `["演示广告"]`
		}
		fmt.Fprintf(w, `{"page":%q,"items":%s}`, page, items)
	})}
	go srv.Serve(listener)
	return nil
}

type labClient struct {
	net.Conn
	traffic *trafficCounters
}

func (c labClient) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	c.traffic.down.Add(int64(n))
	return n, err
}

func (c labClient) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	c.traffic.up.Add(int64(n))
	return n, err
}

func (e *Engine) sample(path string) (string, error) {
	c, session, ctx := e.config()
	if c.Mode == "off" || c.Backend != "lab" {
		return "", fmt.Errorf("请先开启本机实验")
	}
	client, server := net.Pipe()
	defer client.Close()
	f := flow{Connection: uid(), App: "dev.axiomcap.lab", IP: "127.0.0.1", Host: "lab.axiom.test", Source: "本机实验"}
	raw := &bufferedConn{Conn: server, reader: server, closed: make(chan struct{})}
	stop := context.AfterFunc(ctx, func() { _ = server.Close() })
	defer stop()
	go e.serve(ctx, raw, e.handler(f, e.labAddress, false, session))
	req, err := http.NewRequest("GET", "http://lab.axiom.test"+path, nil)
	if err != nil {
		return "", err
	}
	req.Close = true
	client = labClient{client, e.counters()}
	if err = req.Write(client); err != nil {
		return "", err
	}
	resp, err := http.ReadResponse(bufio.NewReader(client), req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	b, err := io.ReadAll(io.LimitReader(resp.Body, 1024))
	return fmt.Sprintf("客户端收到 %d · %s", resp.StatusCode, b), err
}

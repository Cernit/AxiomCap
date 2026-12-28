package main

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

const (
	maxLocalProxies              = 16
	maxProxyHeaderBytes          = 64 << 10
	upstreamTCPProxyProbeTimeout = 5 * time.Second
)

// proxyUpstream describes an explicit upstream HTTP proxy (typically a local
// VPN's loopback HTTP proxy such as 127.0.0.1:7890, or a manual LAN proxy)
// that the engine chains captured connections back into.
type proxyUpstream struct {
	addr   string // host:port of the upstream HTTP proxy
	target string // real target host:port for CONNECT tunnels; empty for proxy-form HTTP
	auth   string // optional Proxy-Authorization header forwarded upstream
}

// canonicalLoopbackProxy validates and normalizes a loopback ip:port string.
func canonicalLoopbackProxy(raw string) (string, bool) {
	host, portStr, err := net.SplitHostPort(strings.TrimSpace(raw))
	if err != nil {
		return "", false
	}
	ip := net.ParseIP(host)
	if ip == nil || !ip.IsLoopback() {
		return "", false
	}
	if v4 := ip.To4(); v4 != nil {
		ip = v4
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port < 1 || port > 65535 {
		return "", false
	}
	return net.JoinHostPort(ip.String(), strconv.Itoa(port)), true
}

func validateLocalProxies(list []string) error {
	if len(list) > maxLocalProxies {
		return errors.New("本地代理地址数量过多")
	}
	for _, raw := range list {
		if _, ok := canonicalLoopbackProxy(raw); !ok {
			return errors.New("无效的本地回环代理地址")
		}
	}
	return nil
}

func buildLocalProxySet(list []string) map[string]struct{} {
	if len(list) == 0 {
		return nil
	}
	out := make(map[string]struct{}, len(list))
	for _, raw := range list {
		if addr, ok := canonicalLoopbackProxy(raw); ok {
			out[addr] = struct{}{}
		}
	}
	if len(out) == 0 {
		return nil
	}
	return out
}

func (e *Engine) updateLocalProxies(list []string) {
	set := buildLocalProxySet(list)
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.cfg.Mode == "off" || e.cfg.Backend != "tproxy" {
		return
	}
	e.cfg.LocalProxies = append([]string(nil), list...)
	e.localProxies = set
}

func (e *Engine) isLocalProxy(ip net.IP, port int) bool {
	if ip == nil || port < 1 || port > 65535 {
		return false
	}
	if v4 := ip.To4(); v4 != nil {
		ip = v4
	}
	key := net.JoinHostPort(ip.String(), strconv.Itoa(port))
	e.mu.Lock()
	_, ok := e.localProxies[key]
	e.mu.Unlock()
	return ok
}

type prefixConn struct {
	net.Conn
	r io.Reader
}

func (c *prefixConn) Read(b []byte) (int, error) { return c.r.Read(b) }

func (c *prefixConn) CloseWrite() error {
	if cw, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return cw.CloseWrite()
	}
	return nil
}

func closeWrite(c net.Conn) {
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		_ = cw.CloseWrite()
	}
}

func hasHeaderControlChars(s string) bool {
	return strings.ContainsAny(s, "\r\n\x00")
}

// dialViaHTTPProxy opens a TCP tunnel through an upstream HTTP proxy using CONNECT.
func dialViaHTTPProxy(ctx context.Context, proxyAddr, targetAddr, proxyAuth string, timeout time.Duration) (net.Conn, error) {
	if proxyAddr == "" || targetAddr == "" || hasHeaderControlChars(targetAddr) || hasHeaderControlChars(proxyAuth) {
		return nil, errors.New("无效的上游代理目标")
	}
	d := net.Dialer{Timeout: timeout}
	conn, err := d.DialContext(ctx, "tcp", proxyAddr)
	if err != nil {
		return nil, err
	}
	deadline := time.Now().Add(timeout)
	if dl, ok := ctx.Deadline(); ok && dl.Before(deadline) {
		deadline = dl
	}
	_ = conn.SetDeadline(deadline)
	stopCancel := context.AfterFunc(ctx, func() { _ = conn.SetDeadline(time.Now()) })

	var reqBuf bytes.Buffer
	reqBuf.WriteString("CONNECT ")
	reqBuf.WriteString(targetAddr)
	reqBuf.WriteString(" HTTP/1.1\r\nHost: ")
	reqBuf.WriteString(targetAddr)
	reqBuf.WriteString("\r\n")
	if proxyAuth != "" {
		reqBuf.WriteString("Proxy-Authorization: ")
		reqBuf.WriteString(proxyAuth)
		reqBuf.WriteString("\r\n")
	}
	reqBuf.WriteString("\r\n")

	if _, err := conn.Write(reqBuf.Bytes()); err != nil {
		stopCancel()
		_ = conn.Close()
		return nil, err
	}

	br := bufio.NewReader(conn)
	head, err := readHTTPHead(br, maxProxyHeaderBytes)
	if err != nil {
		stopCancel()
		_ = conn.Close()
		return nil, fmt.Errorf("读取上游代理响应失败 · %w", err)
	}
	resp, err := http.ReadResponse(bufio.NewReader(bytes.NewReader(head)), &http.Request{Method: http.MethodConnect})
	if err != nil {
		stopCancel()
		_ = conn.Close()
		return nil, fmt.Errorf("解析上游代理响应失败 · %w", err)
	}
	_ = resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode > 299 {
		stopCancel()
		_ = conn.Close()
		return nil, fmt.Errorf("上游代理拒绝隧道 (%s)", resp.Status)
	}
	if !stopCancel() && ctx.Err() != nil {
		_ = conn.Close()
		return nil, ctx.Err()
	}
	_ = conn.SetDeadline(time.Time{})
	if br.Buffered() > 0 {
		return &prefixConn{Conn: conn, r: br}, nil
	}
	return conn, nil
}

// readHTTPHead reads an HTTP request/response header block up to the blank line
// without reading past the header boundary and with a hard byte limit.
func readHTTPHead(r *bufio.Reader, limit int) ([]byte, error) {
	var out bytes.Buffer
	lineLen := 0
	for {
		chunk, err := r.ReadSlice('\n')
		if out.Len()+len(chunk) > limit {
			return nil, errors.New("HTTP 头部过大")
		}
		out.Write(chunk)
		lineLen += len(chunk)
		if errors.Is(err, bufio.ErrBufferFull) {
			continue
		}
		if err != nil {
			return nil, err
		}
		if lineLen == 2 && bytes.Equal(chunk, []byte("\r\n")) || lineLen == 1 && bytes.Equal(chunk, []byte("\n")) {
			return out.Bytes(), nil
		}
		lineLen = 0
	}
}

type connectRequest struct {
	host       string // domain (lowercased) or empty if ip != ""
	ip         string // canonical IP literal or empty if host != ""
	port       int
	targetAddr string // canonical host:port
	auth       string // optional Proxy-Authorization header
}

func parseConnectAuthority(raw string) (host, ip string, port int, targetAddr string, err error) {
	h, pStr, err := net.SplitHostPort(strings.TrimSpace(raw))
	if err != nil || h == "" || hasHeaderControlChars(h) {
		return "", "", 0, "", errors.New("无效的 CONNECT 目标")
	}
	p, err := strconv.Atoi(pStr)
	if err != nil || p < 1 || p > 65535 {
		return "", "", 0, "", errors.New("无效的 CONNECT 端口")
	}
	if parsed := net.ParseIP(h); parsed != nil {
		if v4 := parsed.To4(); v4 != nil {
			parsed = v4
		}
		ipStr := parsed.String()
		return "", ipStr, p, net.JoinHostPort(ipStr, strconv.Itoa(p)), nil
	}
	d := domain(h)
	if d == "" || strings.ContainsAny(d, " \t/") {
		return "", "", 0, "", errors.New("无效的 CONNECT 主机名")
	}
	return d, "", p, net.JoinHostPort(d, strconv.Itoa(p)), nil
}

func readConnectRequest(r *bufio.Reader) (connectRequest, error) {
	head, err := readHTTPHead(r, maxProxyHeaderBytes)
	if err != nil {
		return connectRequest{}, err
	}
	req, err := http.ReadRequest(bufio.NewReader(bytes.NewReader(head)))
	if err != nil {
		return connectRequest{}, err
	}
	_ = req.Body.Close()
	if req.Method != http.MethodConnect {
		return connectRequest{}, errors.New("非 CONNECT 请求")
	}
	authority := req.Host
	if authority == "" && req.URL != nil {
		authority = req.URL.Host
	}
	host, ip, port, targetAddr, err := parseConnectAuthority(authority)
	if err != nil {
		return connectRequest{}, err
	}
	return connectRequest{
		host:       host,
		ip:         ip,
		port:       port,
		targetAddr: targetAddr,
		auth:       strings.TrimSpace(req.Header.Get("Proxy-Authorization")),
	}, nil
}

func parseAuthorityHostPort(authority string, defaultPort int) (host, ip string, port int) {
	port = defaultPort
	h := strings.TrimSpace(authority)
	if splitHost, pStr, err := net.SplitHostPort(h); err == nil {
		h = splitHost
		if p, err := strconv.Atoi(pStr); err == nil && p >= 1 && p <= 65535 {
			port = p
		}
	} else {
		h = strings.Trim(h, "[]")
	}
	if parsed := net.ParseIP(h); parsed != nil {
		if v4 := parsed.To4(); v4 != nil {
			parsed = v4
		}
		return "", parsed.String(), port
	}
	return domain(h), "", port
}

func (e *Engine) dialUpstreamTCP(ctx context.Context, f flow, timeout time.Duration) (net.Conn, error) {
	if f.upstream != nil && f.upstream.addr != "" {
		target := f.upstream.target
		if target == "" {
			target = f.addr()
		}
		return dialViaHTTPProxy(ctx, f.upstream.addr, target, f.upstream.auth, timeout)
	}
	d := net.Dialer{Timeout: timeout}
	return d.DialContext(ctx, "tcp", f.addr())
}

// httpProxyTransport creates an HTTP/1 transport that sends proxy-form requests
// to an explicit upstream HTTP proxy (e.g. FlClash's 127.0.0.1:7890).
func (e *Engine) httpProxyTransport(proxyAddr string) *http.Transport {
	protos := new(http.Protocols)
	protos.SetHTTP1(true)
	proxyURL := &url.URL{Scheme: "http", Host: proxyAddr}
	return &http.Transport{
		Proxy:                  http.ProxyURL(proxyURL),
		Protocols:              protos,
		DisableCompression:     true,
		DisableKeepAlives:      true,
		IdleConnTimeout:        90 * time.Second,
		TLSHandshakeTimeout:    15 * time.Second,
		ResponseHeaderTimeout:  60 * time.Second,
		MaxResponseHeaderBytes: 128 << 10,
		DialContext:            (&net.Dialer{Timeout: 12 * time.Second}).DialContext,
	}
}

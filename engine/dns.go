package main

import (
	"context"
	"encoding/base64"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/url"
	"strings"
	"sync"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

type DNSInfo struct {
	Name, Type string
	Code       string   `json:",omitempty"`
	Answers    []string `json:",omitempty"`
	Truncated  bool     `json:",omitempty"`
}

type dnsKey struct {
	id    uint16
	name  string
	qtype dnsmessage.Type
	class dnsmessage.Class
}

// Service records advertise possible endpoints. These hints are shown only
// on the DNS exchange and never treated as a live negotiated connection.
func serviceBinding(s *dnsmessage.SVCBResource) string {
	if s.Priority == 0 {
		return s.Target.String()
	}
	fields := []string{fmt.Sprint(s.Priority), s.Target.String()}
	b, _ := s.GetParam(dnsmessage.SVCParamALPN)
	var protocols []string
	for len(b) > 0 && len(protocols) < 8 {
		n := int(b[0])
		if n == 0 || n >= len(b) {
			protocols = nil
			break
		}
		protocols = append(protocols, string(b[1:1+n]))
		b = b[1+n:]
	}
	if names := visibleALPN(protocols); names != "" {
		fields = append(fields, "alpn="+names)
	}
	if port, ok := s.GetParam(dnsmessage.SVCParamPort); ok && len(port) == 2 {
		fields = append(fields, fmt.Sprintf("port=%d", binary.BigEndian.Uint16(port)))
	}
	if _, ok := s.GetParam(dnsmessage.SVCParamECH); ok {
		fields = append(fields, "ech")
	}
	return strings.Join(fields, " ")
}

func parseDNS(b []byte, response bool) (dnsKey, *DNSInfo) {
	var p dnsmessage.Parser
	h, err := p.Start(b)
	if err != nil || h.Response != response || h.OpCode != 0 {
		return dnsKey{}, nil
	}
	q, err := p.Question()
	if err != nil || q.Type == 0 || q.Class == 0 {
		return dnsKey{}, nil
	}
	key := dnsKey{h.ID, domain(q.Name.String()), q.Type, q.Class}
	info := &DNSInfo{Name: key.name, Type: strings.TrimPrefix(q.Type.String(), "Type")}
	if !response {
		return key, info
	}
	info.Truncated = h.Truncated
	codes := []string{"NOERROR", "FORMERR", "SERVFAIL", "NXDOMAIN", "NOTIMP", "REFUSED"}
	if int(h.RCode) < len(codes) {
		info.Code = codes[h.RCode]
	} else {
		info.Code = h.RCode.String()
	}
	if p.SkipAllQuestions() != nil {
		return dnsKey{}, nil
	}
	for i := 0; i < 16; i++ {
		a, err := p.Answer()
		if err == dnsmessage.ErrSectionDone {
			break
		}
		if err != nil {
			info.Truncated = true
			break
		}
		var value string
		switch rr := a.Body.(type) {
		case *dnsmessage.AResource:
			value = net.IP(rr.A[:]).String()
		case *dnsmessage.AAAAResource:
			value = net.IP(rr.AAAA[:]).String()
		case *dnsmessage.CNAMEResource:
			value = rr.CNAME.String()
		case *dnsmessage.PTRResource:
			value = rr.PTR.String()
		case *dnsmessage.NSResource:
			value = rr.NS.String()
		case *dnsmessage.MXResource:
			value = rr.MX.String()
		case *dnsmessage.SRVResource:
			value = fmt.Sprintf("%s:%d", rr.Target.String(), rr.Port)
		case *dnsmessage.SVCBResource:
			value = serviceBinding(rr)
		case *dnsmessage.HTTPSResource:
			value = serviceBinding(&rr.SVCBResource)
		default:
			continue
		}
		info.Answers = append(info.Answers, fmt.Sprintf("%s  %s  ·  TTL %d", strings.TrimPrefix(a.Header.Type.String(), "Type"), value, a.Header.TTL))
	}
	if binary.BigEndian.Uint16(b[6:]) > 16 {
		info.Truncated = true
	}
	return key, info
}

// Correlation is local to one transport endpoint. A reused DNS transaction
// ID alone is insufficient, especially for parallel A and AAAA lookups.
type dnsTracker struct {
	mu      sync.Mutex
	pending map[dnsKey]string
}

func (d *dnsTracker) query(e *Engine, c Config, session string, f flow, b []byte) bool {
	key, info := parseDNS(b, false)
	if info != nil {
		f.Host = info.Name
	}
	r := c.match(f, nil, 0, "block", "allow")
	blocked := r != nil && r.Action == "block"
	if !c.capturePaused && (c.Mode == "debug" || r != nil) {
		x := e.record(f, session)
		x.DNS = info
		x.State, x.Size = "DNS 查询", int64(len(b))
		if info == nil {
			x.State = "数据报"
			x.Note = "未识别 DNS 问题"
		}
		x.hit(r)
		e.put(x)
		if info != nil && !blocked && c.Mode == "debug" {
			d.mu.Lock()
			if d.pending == nil {
				d.pending = make(map[dnsKey]string)
			}
			if len(d.pending) >= 128 {
				for k := range d.pending {
					delete(d.pending, k)
					break
				}
			}
			d.pending[key] = x.ID
			d.mu.Unlock()
		}
	}
	return blocked
}

func (d *dnsTracker) response(e *Engine, b []byte) {
	d.mu.Lock()
	empty := len(d.pending) == 0
	d.mu.Unlock()
	if empty {
		return
	}
	key, info := parseDNS(b, true)
	if info == nil {
		return
	}
	d.mu.Lock()
	id := d.pending[key]
	delete(d.pending, key)
	d.mu.Unlock()
	if id == "" {
		return
	}
	e.mu.Lock()
	defer e.mu.Unlock()
	x, ok := e.rows[id]
	if !ok || x.Session != e.session {
		return
	}
	x.DNS, x.State = info, "已完成"
	x.Duration = time.Now().UnixMilli() - x.At
	e.putLocked(x)
}

// DoH keeps the HTTP authority as the rule target. Never map DNS answers
// back onto unrelated connections to a potentially shared address.
func (x *Exchange) describeDNS() {
	if x.Application != "DoH" || x.Request == nil || x.Request.Partial {
		return
	}
	q := x.Request.Body
	if x.Request.Method == "GET" {
		u, err := url.Parse(x.Request.URL)
		if err != nil {
			return
		}
		q, err = base64.RawURLEncoding.DecodeString(u.Query().Get("dns"))
		if err != nil || len(q) > 65535 {
			return
		}
	}
	key, info := parseDNS(q, false)
	if info == nil {
		return
	}
	x.DNS = info
	if x.Response != nil && !x.Response.Partial {
		if answer, resp := parseDNS(x.Response.Body, true); resp != nil && key == answer {
			x.DNS = resp
		}
	}
}

func dnsPacket(data io.Reader) ([]byte, error) {
	var prefix [2]byte
	if _, err := io.ReadFull(data, prefix[:]); err != nil {
		return nil, err
	}
	packet := make([]byte, 2+int(binary.BigEndian.Uint16(prefix[:])))
	copy(packet, prefix[:])
	_, err := io.ReadFull(data, packet[2:])
	return packet, err
}

// DNS over TCP is length-prefixed and permits pipelining. Evaluate each
// question separately, before opening or writing to the upstream socket.
func (e *Engine) dnsTCP(ctx context.Context, f flow, conn net.Conn, data io.Reader, session string) {
	f.Protocol = "DNS"
	var remote net.Conn
	var tracker dnsTracker
	for {
		_ = conn.SetReadDeadline(time.Now().Add(90 * time.Second))
		packet, err := dnsPacket(data)
		if err != nil {
			return
		}
		c, s, active := e.config()
		if s != session || active != ctx || ctx.Err() != nil {
			return
		}
		if tracker.query(e, c, s, f, packet[2:]) {
			// REFUSED lets other, unrelated queries on the same TCP connection complete.
			if _, q := parseDNS(packet[2:], false); q == nil {
				return
			}
			var p dnsmessage.Parser
			h, _ := p.Start(packet[2:])
			question, _ := p.Question()
			h.Response, h.RCode = true, dnsmessage.RCodeRefused
			msg := dnsmessage.Message{Header: h, Questions: []dnsmessage.Question{question}}
			reply, err := msg.AppendPack([]byte{0, 0})
			if err != nil {
				return
			}
			binary.BigEndian.PutUint16(reply, uint16(len(reply)-2))
			if _, err := conn.Write(reply); err != nil {
				return
			}
			continue
		}
		if remote == nil {
			d := net.Dialer{Timeout: 12 * time.Second}
			remote, err = d.DialContext(ctx, "tcp", f.addr())
			if err != nil {
				return
			}
			defer remote.Close()
			stop := context.AfterFunc(ctx, func() { _ = remote.Close() })
			defer stop()
			go func() {
				defer conn.Close()
				for {
					resp, err := dnsPacket(remote)
					if err != nil {
						return
					}
					tracker.response(e, resp[2:])
					if _, err = conn.Write(resp); err != nil {
						return
					}
				}
			}()
		}
		if _, err := remote.Write(packet); err != nil {
			return
		}
	}
}

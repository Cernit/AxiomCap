package main

import (
	"bufio"
	"bytes"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"testing"
	"testing/iotest"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

func dnsExample(t *testing.T, name string, ty dnsmessage.Type, answer bool) []byte {
	t.Helper()
	n := dnsmessage.MustNewName(name + ".")
	m := dnsmessage.Message{Header: dnsmessage.Header{ID: 42, Response: answer}, Questions: []dnsmessage.Question{{Name: n, Type: ty, Class: dnsmessage.ClassINET}}}
	if answer {
		var value dnsmessage.ResourceBody = &dnsmessage.AResource{A: [4]byte{192, 0, 2, 1}}
		if ty == dnsmessage.TypeAAAA {
			value = &dnsmessage.AAAAResource{AAAA: [16]byte{0x20, 1, 0xd, 0xb8, 15: 1}}
		}
		if ty == dnsmessage.TypeHTTPS {
			svc := &dnsmessage.HTTPSResource{SVCBResource: dnsmessage.SVCBResource{Priority: 1, Target: dnsmessage.MustNewName(".")}}
			svc.SetParam(dnsmessage.SVCParamALPN, []byte("\x02h3\x02h2"))
			svc.SetParam(dnsmessage.SVCParamPort, binary.BigEndian.AppendUint16(nil, 8443))
			svc.SetParam(dnsmessage.SVCParamECH, []byte("not-for-display"))
			value = svc
		}
		m.Answers = []dnsmessage.Resource{{Header: dnsmessage.ResourceHeader{Name: n, Type: ty, Class: dnsmessage.ClassINET, TTL: 300}, Body: value}}
	}
	b, err := m.Pack()
	if err != nil {
		t.Fatal(err)
	}
	return b
}

func TestDNSTrackerAndDoH(t *testing.T) {
	_, info := parseDNS(dnsExample(t, "sample.test", dnsmessage.TypeHTTPS, true), true)
	if info == nil || len(info.Answers) != 1 || !strings.Contains(info.Answers[0], "alpn=h3, h2 port=8443 ech") || strings.Contains(info.Answers[0], "not-for-display") {
		t.Fatal(info)
	}
	e := newEngine()
	e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	c, s, _ := e.config()
	var tracker dnsTracker
	f := flow{App: "probe", IP: "192.0.2.53", Protocol: "DNS", Transport: "UDP"}
	a, aaaa := dnsmessage.TypeA, dnsmessage.TypeAAAA
	for _, q := range []dnsmessage.Type{a, aaaa} {
		tracker.query(e, c, s, f, dnsExample(t, "sample.test", q, false))
	}
	tracker.response(e, dnsExample(t, "other.test", a, true))
	if len(tracker.pending) != 2 {
		t.Fatal("paired unrelated DNS answer")
	}
	for _, q := range []dnsmessage.Type{aaaa, a} {
		ans := dnsExample(t, "sample.test", q, true)
		tracker.response(e, ans)
		want := "192.0.2.1"
		if q == aaaa {
			want = "2001:db8::1"
		}
		x := waitFor(t, e, func(x Exchange) bool { return x.DNS.Type == "A" && q == a || x.DNS.Type == "AAAA" && q == aaaa })
		if x.State != "已完成" || x.DNS.Code != "NOERROR" || len(x.DNS.Answers) != 1 || !strings.Contains(x.DNS.Answers[0], want) {
			t.Fatal(x, x.DNS)
		}
	}
	for _, method := range []string{"GET", "POST"} {
		r := multiplex(t, "HTTPS/3", http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Content-Type", "application/dns-message")
			w.Write(dnsExample(t, "sample.test", a, true))
		}))
		query := dnsExample(t, "sample.test", a, false)
		target := r.url + "/dns-query"
		if method == "GET" {
			target += "?dns=" + base64.RawURLEncoding.EncodeToString(query)
			query = nil
		}
		req, _ := http.NewRequestWithContext(t.Context(), method, target, bytes.NewReader(query))
		if method == "POST" {
			req.Header.Set("Content-Type", "application/dns-message")
		}
		resp, err := r.client.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		_, _ = io.Copy(io.Discard, resp.Body)
		resp.Body.Close()
		x := waitFor(t, r.Engine, func(x Exchange) bool { return x.State == "已完成" })
		if x.Host != "api.test" || x.Application != "DoH" || x.DNS == nil || x.DNS.Name != "sample.test" || len(x.DNS.Answers) != 1 {
			t.Fatal(x, x.DNS)
		}
	}
}

func TestDNSPipeline(t *testing.T) {
	e := newEngine()
	ctx := e.switchMode(Config{Mode: "debug", Rules: []Rule{rule("block", "")}})
	defer e.switchMode(Config{Mode: "off"})
	origin, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer origin.Close()
	seen := make(chan string, 1)
	ans := dnsExample(t, "good.test", dnsmessage.TypeA, true)
	frame := func(b []byte) []byte { return append(binary.BigEndian.AppendUint16(nil, uint16(len(b))), b...) }
	go func() {
		up, err := origin.Accept()
		if err != nil {
			return
		}
		defer up.Close()
		body, err := dnsPacket(up)
		if err != nil {
			return
		}
		key, _ := parseDNS(body[2:], false)
		seen <- key.name
		_, _ = up.Write(frame(ans))
	}()
	a, b := net.Pipe()
	defer a.Close()
	a.SetDeadline(time.Now().Add(3 * time.Second))
	go func() {
		defer b.Close()
		e.dnsTCP(ctx, flow{App: "probe", IP: "127.0.0.1", Port: origin.Addr().(*net.TCPAddr).Port}, b, b, e.session)
	}()
	for i, host := range []string{"api.test", "good.test"} {
		if _, err = a.Write(frame(dnsExample(t, host, dnsmessage.TypeA, false))); err != nil {
			t.Fatal(err)
		}
		reply, err := dnsPacket(a)
		if err != nil {
			t.Fatal(err)
		}
		_, info := parseDNS(reply[2:], true)
		if info == nil || info.Code != []string{"REFUSED", "NOERROR"}[i] {
			t.Fatal(info)
		}
	}
	if <-seen != "good.test" {
		t.Fatal("blocked question reached upstream")
	}
}

func TestMQTTCapture(t *testing.T) {
	server, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	go func() {
		up, err := server.Accept()
		if err != nil {
			return
		}
		defer up.Close()
		_, _ = io.Copy(up, up)
	}()
	e := newEngine()
	ctx := e.switchMode(Config{Mode: "debug"})
	defer e.switchMode(Config{Mode: "off"})
	a, b := net.Pipe()
	defer a.Close()
	a.SetDeadline(time.Now().Add(3 * time.Second))
	go e.tcp(ctx, flow{IP: "127.0.0.1", Port: server.Addr().(*net.TCPAddr).Port}, b, nil)
	hello := "\x00\x04MQTT\x05\x82\x00\x30\x00\x00\x01a\x00\x06hidden"
	publish := "\x00\x04room\x00\x01\x00payload"
	all := []byte(fmt.Sprintf("\x10%c%s\x32%c%s", len(hello), hello, len(publish), publish))
	if _, err = a.Write(all); err != nil {
		t.Fatal(err)
	}
	got := make([]byte, len(all))
	if _, err = io.ReadFull(a, got); err != nil || !bytes.Equal(all, got) {
		t.Fatal("MQTT relay", got, err)
	}
	x := waitFor(t, e, func(x Exchange) bool { return x.MessageCount == 4 })
	if x.Protocol != "MQTT/5.0" || x.CanReplay {
		t.Fatal(x)
	}
	for _, m := range x.Messages {
		if m.Kind == "PUBLISH" && (m.Topic != "room" || string(m.Body) != "payload") {
			t.Fatal(m)
		}
	}
	data, _ := json.Marshal(x)
	if strings.Contains(string(data), "hidden") || strings.Contains(string(data), base64.StdEncoding.EncodeToString([]byte("hidden"))) {
		t.Fatal("CONNECT payload persisted")
	}
}

func TestProtocolSignatures(t *testing.T) {
	for _, tc := range []struct {
		line string
		http bool
	}{
		{"GET / HTTP/1.0\r\n", true},
		{"PROPFIND /share HTTP/1.1\r\n", true},
		{"OPTIONS * HTTP/1.1\r\n", true},
		{"OPTIONS * RTSP/1.0\r\n", false},
		{"GET /file RTSP/2.0\r\n", false},
		{"OPTIONS * SIP/2.0\r\n", false},
		{"GET /", false},
	} {
		r := bufio.NewReader(iotest.OneByteReader(strings.NewReader(tc.line)))
		if got := isHTTP1(r); got != tc.http {
			t.Fatalf("%q: HTTP = %v", tc.line, got)
		}
		if data, err := io.ReadAll(r); err != nil || string(data) != tc.line {
			t.Fatal("sniff changed payload", err)
		}
	}
	for _, tc := range []struct {
		line    string
		connect bool
		proxy   bool
	}{
		{"CONNECT api.example.test:443 HTTP/1.1\r\n", true, false},
		{"CONNECT [2001:db8::1]:443 HTTP/1.0\r\n", true, false},
		{"CONNECT api.example.test HTTP/1.1\r\n", false, false},
		{"CONNECT\naccept-version:1.2\n", false, false},
		{"GET http://example.test/a?b=1 HTTP/1.1\r\n", false, true},
		{"POST HTTP://example.test:8080/b HTTP/1.0\r\n", false, true},
		{"GET /origin HTTP/1.1\r\n", false, false},
		{"OPTIONS * HTTP/1.1\r\n", false, false},
	} {
		r := bufio.NewReader(iotest.OneByteReader(strings.NewReader(tc.line)))
		if got := isHTTPConnect(r); got != tc.connect {
			t.Fatalf("%q: connect = %v, want %v", tc.line, got, tc.connect)
		}
		if got := isHTTPProxyForm(r); got != tc.proxy {
			t.Fatalf("%q: proxyForm = %v, want %v", tc.line, got, tc.proxy)
		}
		if data, err := io.ReadAll(r); err != nil || string(data) != tc.line {
			t.Fatal("proxy sniff changed payload", err)
		}
	}
	for _, tc := range []struct {
		port           int
		payload, proto string
	}{
		{443, "hello", ""}, {3000, "\x00\x01\x00\x00\x21\x12\xa4\x42abcdefghijkl", "STUN"},
		{3478, "\x00\x03\x00\x00\x21\x12\xa4\x42abcdefghijkl", "TURN"},
		{443, "\x16\xfe\xfd" + strings.Repeat("\x00", 10), "DTLS"},
		{123, "\x23" + strings.Repeat("\x00", 47), "NTP"}, {1900, "M-SEARCH * HTTP/1.1\r\n", "SSDP"},
		{5683, "\x40\x01\x02\x03", "CoAP"}, {5060, "REGISTER sip:example.test SIP/2.0\r\n", "SIP"},
	} {
		if got := datagramProtocol([]byte(tc.payload), tc.port); got != tc.proto {
			t.Fatalf("UDP %d got %q want %q", tc.port, got, tc.proto)
		}
	}
	for _, tc := range []struct {
		port           int
		payload, proto string
	}{
		{4040, "SSH-2.0-test", "SSH"}, {25, "220 hi", "SMTP"}, {21, "220 hi", "FTP"}, {110, "+OK hi", "POP3"},
		{143, "* OK hi", "IMAP"}, {6379, "*1\r\n$4\r\nPING\r\n", "Redis"}, {80, "OPTIONS * RTSP/1.0\r\n", "RTSP"},
		{9999, "AMQP\x00\x00\x09\x01", "AMQP"}, {443, "GETTING...", ""}, {22, "opaque", ""},
	} {
		if got := tcpProtocol([]byte(tc.payload), tc.port); got != tc.proto {
			t.Fatalf("TCP %d got %q want %q", tc.port, got, tc.proto)
		}
	}
}

func FuzzProtocolParsers(f *testing.F) {
	for _, s := range []string{"x", "\x10\x09\x00\x04MQTT\x04\x00\x00", "\x82\x05hello", "\x00\x01\x00\x00\x21\x12\xa4\x42abcdefghijkl", strings.Repeat("x", 1200)} {
		f.Add([]byte(s))
	}
	f.Fuzz(func(t *testing.T, data []byte) {
		if len(data) > 65535 {
			return
		}
		initialVersion(data)
		_, _ = parseDNS(data, true)
		_, _ = parseDNS(data, false)
		datagramProtocol(data, 443)
		tcpProtocol(data, 123)
		protobufFields(data)
		isHTTP1(bufio.NewReader(bytes.NewReader(data)))
		webStatus(&Message{Headers: http.Header{"Content-Type": {"application/grpc-web-text"}}, Body: data})
		framePreview(http.Header{"Content-Type": {"application/grpc-web"}}, data)
		_, _ = (&wsDecoder{}).next(bytes.NewReader(data))
		r := bufio.NewReader(bytes.NewReader(data))
		mqttProtocol(r)
		_, _ = mqttMessage(r, true)
	})
}

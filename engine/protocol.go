package main

import (
	"bufio"
	"bytes"
	"encoding/binary"
	"net/http"
	"strconv"
	"strings"
)

func peekFirstLine(r *bufio.Reader) ([]byte, bool) {
	for {
		buf, _ := r.Peek(r.Buffered())
		if line, _, ok := bytes.Cut(buf, []byte{'\n'}); ok {
			return bytes.TrimSuffix(line, []byte{'\r'}), true
		}
		if len(buf) == r.Size() {
			return nil, false
		}
		if _, err := r.Peek(len(buf) + 1); err != nil {
			return nil, false
		}
	}
}

func isHTTPConnect(r *bufio.Reader) bool {
	p, err := r.Peek(8)
	if err != nil || !bytes.Equal(p, []byte("CONNECT ")) {
		return false
	}
	line, ok := peekFirstLine(r)
	if !ok {
		return false
	}
	var rest []byte
	switch {
	case bytes.HasSuffix(line, []byte(" HTTP/1.1")):
		rest = line[8 : len(line)-9]
	case bytes.HasSuffix(line, []byte(" HTTP/1.0")):
		rest = line[8 : len(line)-9]
	default:
		return false
	}
	if len(rest) == 0 || bytes.IndexByte(rest, ' ') >= 0 {
		return false
	}
	_, _, _, _, err = parseConnectAuthority(string(rest))
	return err == nil
}

func isHTTPProxyForm(r *bufio.Reader) bool {
	if !isHTTP1(r) {
		return false
	}
	line, ok := peekFirstLine(r)
	if !ok {
		return false
	}
	sp := bytes.IndexByte(line, ' ')
	if sp < 0 || sp+1 >= len(line) {
		return false
	}
	rest := line[sp+1:]
	return len(rest) >= 7 && strings.EqualFold(string(rest[:7]), "http://")
}

// Require the method delimiter and a plausible request target. For instance
// "POST" can also start a non-HTTP command on a custom port.
func isHTTP1(r *bufio.Reader) bool {
	for n := 2; n <= 16; n++ {
		p, err := r.Peek(n)
		if err != nil {
			return false
		}
		if p[n-1] == ' ' {
			switch string(p[:n-1]) {
			case "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "TRACE", "OPTIONS",
				"PROPFIND", "PROPPATCH", "COPY", "MOVE", "LOCK", "UNLOCK", "MKCOL",
				"REPORT", "SEARCH", "ACL", "PURGE", "LINK", "UNLINK", "MKCALENDAR":
				target, err := r.Peek(n + 1)
				if err != nil || target[n] != '/' && target[n] != '*' && target[n] != 'h' && target[n] != 'H' {
					return false
				}
				// SIP and RTSP also have OPTIONS. Check the actual version
				// without consuming the request line, even when fragmented.
				for {
					buf, _ := r.Peek(r.Buffered())
					if line, _, ok := bytes.Cut(buf, []byte{'\n'}); ok {
						line = bytes.TrimSuffix(line, []byte{'\r'})
						return bytes.HasSuffix(line, []byte(" HTTP/1.1")) || bytes.HasSuffix(line, []byte(" HTTP/1.0"))
					}
					if len(buf) == r.Size() {
						return true // permit long URLs beyond the sniff buffer
					}
					if _, err := r.Peek(len(buf) + 1); err != nil {
						return false
					}
				}
			}
			return false
		}
		if p[n-1] < 'A' || p[n-1] > 'Z' {
			return false
		}
	}
	return false
}

func tlsApplication(ch clientHello) string {
	switch {
	case ch.offers("dot"):
		return "DoT"
	case ch.offers("doq"):
		return "DoQ"
	case ch.offers("mqtt"):
		return "MQTT"
	case ch.offers("imap"):
		return "IMAP"
	case ch.offers("pop3"):
		return "POP3"
	case ch.offers("smtp"):
		return "SMTP"
	}
	return ""
}

func httpVersion(secure bool, major, minor int) string {
	scheme := "HTTP/"
	if secure {
		scheme = "HTTPS/"
	}
	if major == 1 {
		return scheme + "1." + strconv.Itoa(minor)
	}
	return scheme + strconv.Itoa(major)
}

func mediaTypeOf(h http.Header) string {
	mediaType, _, _ := strings.Cut(h.Get("Content-Type"), ";")
	return strings.ToLower(strings.TrimSpace(mediaType))
}

func httpApplication(h http.Header) string {
	mediaType := mediaTypeOf(h)
	switch {
	case strings.EqualFold(h.Get("Upgrade"), "websocket"):
		return "WebSocket"
	case mediaType == "application/grpc" || strings.HasPrefix(mediaType, "application/grpc+"):
		return "gRPC"
	case mediaType == "application/grpc-web", mediaType == "application/grpc-web-text",
		strings.HasPrefix(mediaType, "application/grpc-web+"), strings.HasPrefix(mediaType, "application/grpc-web-text+"):
		return "gRPC-Web"
	case strings.HasPrefix(mediaType, "application/connect+") || h.Get("Connect-Protocol-Version") == "1":
		return "Connect"
	case mediaType == "text/event-stream":
		return "SSE"
	case mediaType == "application/dns-message":
		return "DoH"
	case mediaType == "application/protobuf", mediaType == "application/x-protobuf", mediaType == "application/proto":
		return "Protobuf"
	}
	return ""
}

// Only label protocols with recognizable framing. A UDP port (notably 443)
// by itself is not proof of a particular application protocol.
func datagramProtocol(b []byte, port int) string {
	if len(b) < 4 {
		return ""
	}
	switch {
	case len(b) >= 20 && b[0]&0xc0 == 0 && binary.BigEndian.Uint32(b[4:]) == 0x2112a442 &&
		int(binary.BigEndian.Uint16(b[2:])) == len(b)-20 && len(b)%4 == 0:
		method := int(b[1]&15) | int(b[1]&0xe0)>>1 | int(b[0]&0x3e)<<6
		switch method {
		case 3, 4, 6, 7, 8, 9, 10, 11, 12:
			return "TURN"
		}
		return "STUN"
	case len(b) >= 13 && b[0] >= 20 && b[0] <= 25 && b[1] == 0xfe && (b[2] == 0xfd || b[2] == 0xff) && int(binary.BigEndian.Uint16(b[11:])) <= len(b)-13:
		return "DTLS"
	case (port == 123 && len(b) >= 48 && (b[0]>>3&7 == 3 || b[0]>>3&7 == 4) && (b[0]&7 == 3 || b[0]&7 == 1)):
		return "NTP"
	case (port == 67 || port == 68) && len(b) >= 240 && (b[0] == 1 || b[0] == 2) && binary.BigEndian.Uint32(b[236:]) == 0x63825363:
		return "DHCP"
	case port == 1900 && (bytes.HasPrefix(b, []byte("M-SEARCH * HTTP/1.1")) || bytes.HasPrefix(b, []byte("NOTIFY * HTTP/1.1"))):
		return "SSDP"
	case port == 5683 && b[0]>>6 == 1 && b[0]&15 <= 8 && len(b) >= 4+int(b[0]&15) && b[1] > 0 && b[1] <= 7:
		return "CoAP"
	case port == 5060 && bytes.Contains(b[:min(len(b), 1024)], []byte("SIP/2.0\r\n")):
		return "SIP"
	}
	return ""
}

// These signatures only annotate an otherwise untouched byte stream.
func tcpProtocol(b []byte, port int) string {
	switch {
	case bytes.HasPrefix(b, []byte("SSH-2.0-")), bytes.HasPrefix(b, []byte("SSH-1.99-")):
		return "SSH"
	case bytes.HasPrefix(b, []byte("\x13BitTorrent protocol")):
		return "BitTorrent"
	case bytes.HasPrefix(b, []byte("AMQP\x00\x00\x09\x01")), bytes.HasPrefix(b, []byte("AMQP\x00\x01\x00\x00")):
		return "AMQP"
	case bytes.HasPrefix(b, []byte("RFB 003.")):
		return "VNC"
	case bytes.HasPrefix(b, []byte("STOMP\n")), bytes.HasPrefix(b, []byte("CONNECT\naccept-version:")):
		return "STOMP"
	case port == 6379 && len(b) > 6 && b[0] == '*' && bytes.Contains(b, []byte("\r\n$")):
		return "Redis"
	case port == 143 && bytes.HasPrefix(b, []byte("* OK")):
		return "IMAP"
	case port == 110 && bytes.HasPrefix(b, []byte("+OK")):
		return "POP3"
	case port == 21 && bytes.HasPrefix(b, []byte("220")):
		return "FTP"
	case (port == 25 || port == 587) && bytes.HasPrefix(b, []byte("220")):
		return "SMTP"
	case port == 3306 && len(b) >= 6 && b[3] == 0 && b[4] == 10:
		return "MySQL"
	case port == 1080 && len(b) >= 3 && b[0] == 5 && b[1] > 0 && int(b[1])+2 <= len(b):
		return "SOCKS5"
	}
	line, _, _ := bytes.Cut(b, []byte{'\n'})
	line = bytes.TrimSuffix(line, []byte{'\r'})
	switch {
	case bytes.HasSuffix(line, []byte(" RTSP/1.0")), bytes.HasSuffix(line, []byte(" RTSP/2.0")):
		return "RTSP"
	case bytes.HasSuffix(line, []byte(" SIP/2.0")):
		return "SIP"
	}
	return ""
}

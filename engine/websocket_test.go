package main

import (
	"bytes"
	"encoding/binary"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

func TestWebSocketRoundTrip(t *testing.T) {
	for _, compress := range []bool{false, true} {
		u := websocket.Upgrader{EnableCompression: compress, WriteBufferSize: 256}
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			c, err := u.Upgrade(w, r, nil)
			if err != nil {
				t.Error(err)
				return
			}
			defer c.Close()
			for {
				kind, b, err := c.ReadMessage()
				if err != nil {
					return
				}
				if err := c.WriteMessage(kind, b); err != nil {
					return
				}
			}
		}))
		e := newEngine()
		e.switchMode(Config{Mode: "debug"})
		proxy := httptest.NewServer(e.handler(flow{App: "probe", Connection: uid()}, server.Listener.Addr().String(), false, e.session))
		d := websocket.Dialer{EnableCompression: compress, WriteBufferSize: 128, HandshakeTimeout: time.Second}
		c, _, err := d.Dial("ws"+strings.TrimPrefix(proxy.URL, "http")+"/socket", nil)
		if err != nil {
			t.Fatal(err)
		}
		c.SetReadDeadline(time.Now().Add(3 * time.Second))
		for i, data := range [][]byte{bytes.Repeat([]byte("hello 世界"), 800), {0, 255, 128, 0, 1}} {
			if err := c.WriteMessage(i+1, data); err != nil {
				t.Fatal(err)
			}
			kind, got, err := c.ReadMessage()
			if err != nil || kind != i+1 || !bytes.Equal(got, data) {
				t.Fatal(kind, len(got), err)
			}
			x := waitFor(t, e, func(x Exchange) bool { return x.MessageCount >= 2*(i+1) })
			if x.CanReplay || x.Application != "WebSocket" || x.Code != 101 || x.Response == nil || x.State != "协议升级" {
				t.Fatal(x.Summary)
			}
			var sent, received bool
			for _, m := range x.Messages {
				if bytes.Equal(m.Body, data) && m.Encoding == "" && !m.Partial {
					if m.Outgoing {
						sent = true
					} else {
						received = true
					}
				}
			}
			if !sent || !received {
				t.Fatalf("missing WS message (%t,%t) with compression=%t", sent, received, compress)
			}
		}
		c.Close()
		waitFor(t, e, func(x Exchange) bool { return x.State == "连接结束" && x.MessageCount == 4 })
		e.switchMode(Config{Mode: "off"})
		proxy.Close()
		server.Close()
	}
}

func TestWebSocketFragmentControlAndLimit(t *testing.T) {
	var buf bytes.Buffer
	for _, f := range []struct {
		flags byte
		data  string
	}{{1, "hel"}, {0x89, "ping"}, {0x80, "lo"}} {
		buf.WriteByte(f.flags)
		buf.WriteByte(0x80 + byte(len(f.data)))
		mask := []byte{1, 2, 3, 4}
		buf.Write(mask)
		for i, v := range []byte(f.data) {
			buf.WriteByte(v ^ mask[i%4])
		}
	}
	dec := wsDecoder{outgoing: true}
	if m, err := dec.next(&buf); err != nil || m.Kind != "Ping" || string(m.Body) != "ping" {
		t.Fatal(m, err)
	}
	if m, err := dec.next(&buf); err != nil || m.Kind != "文本" || string(m.Body) != "hello" {
		t.Fatal(m, err)
	}
	dec = wsDecoder{}
	buf.Write([]byte{0x82, 127})
	binary.Write(&buf, binary.BigEndian, int64(bodyLimit+1))
	buf.Write(make([]byte, bodyLimit+1))
	buf.Write([]byte{0x81, 1, 'x'})
	if m, err := dec.next(&buf); err != nil || !m.Partial || len(m.Body) != bodyLimit || m.Size != bodyLimit+1 {
		t.Fatal(m.Size, err)
	}
	if m, err := dec.next(&buf); err != nil || string(m.Body) != "x" {
		t.Fatal(m, err)
	}
	if _, err := dec.next(&buf); err != io.EOF {
		t.Fatal(err)
	}
}

func TestMessageBudget(t *testing.T) {
	e := newEngine()
	e.switchMode(Config{Mode: "debug"})
	x := e.record(flow{}, e.session)
	e.put(x)
	for i := 0; i < 100; i++ {
		e.addMessage(x.ID, StreamMessage{Body: []byte{byte(i)}})
	}
	prev, _ := e.lookup(x.ID)
	if !prev.Partial || prev.MessageCount != 100 || len(prev.Messages) != 64 || prev.Messages[0].Body[0] != 36 {
		t.Fatal(prev)
	}
	e.addMessage(x.ID, StreamMessage{Body: make([]byte, bodyLimit)})
	now, _ := e.lookup(x.ID)
	if len(now.Messages) != 1 || now.MessageCount != 101 || prev.Messages[0].Body[0] != 36 || e.used != now.weight() {
		t.Fatal("retention")
	}
	e.switchMode(Config{Mode: "off"})
	e.addMessage(x.ID, StreamMessage{Body: []byte("late")})
	after, _ := e.lookup(x.ID)
	if after.MessageCount != 101 {
		t.Fatal("late message resurrected row")
	}
}

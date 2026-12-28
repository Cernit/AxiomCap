package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"io"
	"net"
	"os"
	"path/filepath"
	"syscall"
	"testing"
	"time"

	"dev.axiomcap/engine/internal/packets"
)

func readPayloadCommand[T any](t *testing.T, e *Engine, cmd command) T {
	t.Helper()
	got, err := e.execute(cmd, nil)
	result, ok := got.(T)
	if err != nil || !ok {
		t.Fatalf("%s: %T %v", cmd.Op, got, err)
	}
	return result
}

// Exercise both app-facing forwarding entry points with packet recording off.
// The test origin only speaks a length-prefixed binary protocol over loopback.
func TestTCPContentWithoutIPRecording(t *testing.T) {
	for _, backend := range []string{"vpn", "tproxy"} {
		t.Run(backend, func(t *testing.T) {
			origin, err := net.Listen("tcp4", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer origin.Close()
			addr := origin.Addr().(*net.TCPAddr)
			o := diskTestOptions(t)
			o.BodyKiB = 64
			e := newEngine()
			cfg := Config{Mode: "debug", Backend: backend, Target: "dev.test", Recording: o}
			var client net.Conn
			if backend == "tproxy" {
				e.originalDst = func(*net.TCPConn) (net.IP, int, error) { return addr.IP, addr.Port, nil }
				out, err := e.execute(command{Op: "switch", Config: cfg}, func(int, string, int, string, int) string { return cfg.Target })
				if err != nil {
					t.Fatal(err)
				}
				port := out.(map[string]any)["Port4"].(int)
				client, err = net.DialTCP("tcp4", nil, &net.TCPAddr{IP: addr.IP, Port: port})
				if err != nil {
					t.Fatal(err)
				}
			} else {
				ctx := e.switchMode(cfg)
				var peer net.Conn
				client, peer = net.Pipe()
				go e.tcp(ctx, flow{Connection: uid(), IP: addr.IP.String(), Port: addr.Port, App: cfg.Target, Source: "本地 VPN"}, peer, nil)
			}
			defer client.Close()
			defer e.switchMode(Config{Mode: "off"})
			_ = client.SetDeadline(time.Now().Add(10 * time.Second))
			_ = origin.(*net.TCPListener).SetDeadline(time.Now().Add(5 * time.Second))
			up := append([]byte("\x00\x03abc\x00\x02de"), bytes.Repeat([]byte("private-stream-up\xff\x00"), 8200)...)
			down := bytes.Repeat([]byte("reply\x00test"), 17000)
			// The protocol probe reads from the same socket before relay starts.
			if _, err = client.Write(up[:9]); err != nil {
				t.Fatal(err)
			}
			server, err := origin.Accept()
			if err != nil {
				t.Fatal(err)
			}
			defer server.Close()
			server.SetDeadline(time.Now().Add(10 * time.Second))
			copyAndCheck := func(dst, src net.Conn, body []byte) {
				t.Helper()
				done := make(chan error, 1)
				go func() { _, err := src.Write(body); done <- err }()
				got := make([]byte, len(body))
				if _, err := io.ReadFull(dst, got); err != nil || !bytes.Equal(got, body) {
					t.Fatal("traffic changed", err)
				}
				if err := <-done; err != nil {
					t.Fatal(err)
				}
			}
			first := make([]byte, 9)
			if _, err := io.ReadFull(server, first); err != nil || !bytes.Equal(up[:9], first) {
				t.Fatal(err)
			}
			copyAndCheck(server, client, up[9:])
			copyAndCheck(client, server, down)
			x := waitFor(t, e, func(x Exchange) bool { return x.State == "已连接" })
			if x.Request != nil || x.Response != nil || x.Messages != nil || x.Connection == "" {
				t.Fatal(x)
			}
			cmd := command{Op: "payloadPage", Session: x.Session, Path: o.Dir, ID: x.Connection, Offset: 1}
			// Verify that live data become visible without a connection close.
			deadline := time.Now().Add(4 * time.Second)
			for {
				if m := e.lastRecorder.state(); m.Payloads != nil && m.Payloads.Count > 0 {
					p := readPayloadCommand[packets.PayloadPage](t, e, cmd)
					if p.UpBytes == int64(len(up)) && p.DownBytes == int64(len(down)) {
						break
					}
				}
				if time.Now().After(deadline) {
					t.Fatal("missing live transport data")
				}
				time.Sleep(10 * time.Millisecond)
			}
			server.Close()
			waitFor(t, e, func(x Exchange) bool { return x.State == "连接结束" })
			m := stopDisk(t, e)
			if m.Packets != nil || m.Payloads == nil || m.Payloads.Issue != "" || m.Payloads.QueueDrops != 0 || m.Payloads.StorageDrops != 0 || m.Count != 1 {
				t.Fatal(m)
			}
			// Read after a restart. No ordinary JSON or HTTP record contains a copy of the binary payload.
			e2 := newEngine()
			traffic, err := os.ReadFile(filepath.Join(o.Dir, m.ID, "traffic"))
			if err != nil || bytes.Contains(traffic, []byte("private-stream-up")) || bytes.Contains(traffic, []byte(base64.StdEncoding.EncodeToString(up[:120]))) {
				t.Fatal(err)
			}
			for side, body := range map[string][]byte{"up": up, "down": down} {
				cmd.Op, cmd.Action, cmd.Rev = "payloadStream", side, 0
				var got []byte
				for len(got) < len(body) {
					s := readPayloadCommand[packets.StreamSlice](t, e2, cmd)
					if s.Gap || s.Interrupted || s.Offset != cmd.Rev || s.Size != int64(len(body)) || len(s.Data) == 0 {
						t.Fatal(side, len(s.Data))
					}
					got = append(got, s.Data...)
					cmd.Rev += int64(len(s.Data))
				}
				if !bytes.Equal(got, body) {
					t.Fatal(side, "stored bytes differ")
				}
				if side == "up" {
					cmd.Op, cmd.Rev, cmd.Read = "payloadFrames", 0, json.RawMessage(`{"Width":2,"Header":2}`)
					frames := readPayloadCommand[packets.Messages](t, e2, cmd)
					if len(frames.Frames) < 2 || string(frames.Frames[0]) != "abc" || string(frames.Frames[1]) != "de" {
						t.Fatal("frame prefix")
					}
				}
				f, err := os.CreateTemp(t.TempDir(), "tcp")
				if err != nil {
					t.Fatal(err)
				}
				fd, err := syscall.Dup(int(f.Fd()))
				if err != nil {
					t.Fatal(err)
				}
				cmd.Op, cmd.FD = "payloadExport", fd
				exported := readPayloadCommand[map[string]int64](t, e2, cmd)
				if exported["Bytes"] != int64(len(body)) || syscall.Close(fd) != syscall.EBADF {
					t.Fatal(exported)
				}
				f.Close()
				exportBytes, err := os.ReadFile(f.Name())
				if err != nil || !bytes.Equal(exportBytes, body) {
					t.Fatal(side, err)
				}
			}
			deleteRecording(t, e2, o.Dir, m.ID)
			if _, err := os.Stat(filepath.Join(o.Dir, m.ID)); !os.IsNotExist(err) {
				t.Fatal("session deletion left connection data")
			}
		})
	}
}

func TestUDPContentWithoutIPRecording(t *testing.T) {
	for _, backend := range []string{"vpn", "tproxy"} {
		t.Run(backend, func(t *testing.T) {
			e := newEngine()
			o := diskTestOptions(t)
			ctx := e.switchMode(Config{Mode: "debug", Backend: backend, Recording: o})
			defer e.switchMode(Config{Mode: "off"})
			dst, front, app := listenUDP(t), listenUDP(t), listenUDP(t)
			for _, c := range []*net.UDPConn{dst, app} {
				c.SetDeadline(time.Now().Add(5 * time.Second))
			}
			f := flow{App: "dev.sample", IP: "127.0.0.1", Port: dst.LocalAddr().(*net.UDPAddr).Port, Connection: uid()}
			go e.udp(ctx, f, &udpPeer{UDPConn: front}, nil)
			payloads := [][]byte{{0, 255, 0, 7}, []byte("reply"), {}, []byte("other"), bytes.Repeat([]byte{13, 127, 0}, 2000), {0}}
			for i := 0; i < len(payloads); i += 2 {
				if i == 2 {
					setPause(t, e, true)
				}
				if i == 4 {
					setPause(t, e, false)
				}
				if _, err := app.WriteToUDP(payloads[i], front.LocalAddr().(*net.UDPAddr)); err != nil {
					t.Fatal(err)
				}
				buf := make([]byte, 65535)
				n, peer, err := dst.ReadFromUDP(buf)
				if err != nil || !bytes.Equal(payloads[i], buf[:n]) {
					t.Fatal(n, err)
				}
				if _, err = dst.WriteToUDP(payloads[i+1], peer); err != nil {
					t.Fatal(err)
				}
				if n, err = app.Read(buf); err != nil || !bytes.Equal(payloads[i+1], buf[:n]) {
					t.Fatal(n, err)
				}
			}
			x := waitFor(t, e, func(x Exchange) bool { return x.Protocol == "UDP" })
			if x.Connection != f.Connection {
				t.Fatal(x)
			}
			m := stopDisk(t, e)
			if m.Packets != nil || m.Payloads.Count != 4 || m.Count != 1 {
				t.Fatal(m, m.Payloads)
			}
			cmd := command{Op: "payloadItem", Session: m.ID, Path: o.Dir, ID: x.Connection}
			for i, k := range []int{0, 1, 4, 5} {
				cmd.Offset = i + 1
				page := readPayloadCommand[packets.PayloadPage](t, e, cmd)
				item := page.Items[0]
				if !page.Datagram || item.Up != (i%2 == 0) || item.Gap != (i >= 2) || !bytes.Equal(item.Data, payloads[k]) {
					t.Fatal(i, page.Count)
				}
			}
		})
	}
}

func TestTCPContentFromConnectionOpenedWhilePaused(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	ctx := e.switchMode(Config{Mode: "debug", Backend: "vpn", Recording: o})
	defer e.switchMode(Config{Mode: "off"})
	setPause(t, e, true)
	server, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		t.Fatal(err)
	}
	defer server.Close()
	deadline := time.Now().Add(4 * time.Second)
	server.SetDeadline(deadline)
	app, client := net.Pipe()
	defer app.Close()
	app.SetDeadline(deadline)
	f := flow{Connection: uid(), IP: "127.0.0.1", Port: server.Addr().(*net.TCPAddr).Port}
	go e.tcp(ctx, f, client, nil)
	if _, err := io.WriteString(app, "omit"); err != nil {
		t.Fatal(err)
	}
	origin, err := server.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer origin.Close()
	origin.SetDeadline(deadline)
	var b [4]byte
	if _, err = io.ReadFull(origin, b[:]); err != nil || string(b[:]) != "omit" {
		t.Fatal(err)
	}
	setPause(t, e, false)
	if _, err := io.WriteString(origin, "pong"); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(app, b[:]); err != nil || string(b[:]) != "pong" {
		t.Fatal(err)
	}
	waitFor(t, e, func(x Exchange) bool { return x.Connection == f.Connection })
	if _, err := io.WriteString(app, "keep"); err != nil {
		t.Fatal(err)
	}
	if _, err := io.ReadFull(origin, b[:]); err != nil || string(b[:]) != "keep" {
		t.Fatal(err)
	}
	m := stopDisk(t, e)
	if m.Count != 1 || m.Payloads.Count != 2 {
		t.Fatal(m)
	}
	cmd := command{Op: "payloadStream", Path: o.Dir, Session: m.ID, ID: f.Connection, Action: "up"}
	s := readPayloadCommand[packets.StreamSlice](t, e, cmd)
	if string(s.Data) != "keep" || !s.Gap {
		t.Fatal(s)
	}
	cmd.Action = "down"
	if s = readPayloadCommand[packets.StreamSlice](t, e, cmd); string(s.Data) != "pong" || s.Gap {
		t.Fatal(s)
	}
}

type partialContentConn struct{ net.Conn }

func (partialContentConn) Read(p []byte) (int, error) { return copy(p, "end"), io.EOF }
func (partialContentConn) Write([]byte) (int, error)  { return 2, io.ErrShortWrite }

func TestContentScopeAndPartialIO(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	ctx := e.switchMode(Config{Mode: "debug", Backend: "tproxy", Recording: o,
		Apps: &captureApps{Mode: "include", Packages: []string{"dev.first", "dev.second"}}})
	defer e.switchMode(Config{Mode: "off"})
	client := partialContentConn{}
	for _, app := range []string{"", "dev.other", "dev.axiomcap"} {
		if e.transportContent(ctx, &flow{App: app}, client, false) != client {
			t.Fatal("unexpected recording", app)
		}
	}
	f := flow{App: "dev.first"}
	c := e.transportContent(ctx, &f, client, false)
	if n, err := c.Read(make([]byte, 200)); n != 3 || err != io.EOF {
		t.Fatal(n, err)
	}
	if n, err := c.Write([]byte("okunsent")); n != 2 || err != io.ErrShortWrite {
		t.Fatal(n, err)
	}
	m := stopDisk(t, e)
	p := readPayloadCommand[packets.PayloadPage](t, e, command{Op: "payloadPage", Path: o.Dir, Session: m.ID, ID: f.Connection})
	if p.Count != 2 || string(p.Items[0].Data) != "end" || string(p.Items[1].Data) != "ok" {
		t.Fatal(p)
	}
}

func TestUDPContentResumesOnReply(t *testing.T) {
	e := newEngine()
	o := diskTestOptions(t)
	ctx := e.switchMode(Config{Mode: "debug", Backend: "tproxy", Recording: o})
	defer e.switchMode(Config{Mode: "off"})
	setPause(t, e, true)
	dst, front, app := listenUDP(t), listenUDP(t), listenUDP(t)
	dst.SetDeadline(time.Now().Add(3 * time.Second))
	app.SetDeadline(time.Now().Add(3 * time.Second))
	f := flow{IP: "127.0.0.1", Port: dst.LocalAddr().(*net.UDPAddr).Port, Connection: uid()}
	go e.udp(ctx, f, &udpPeer{UDPConn: front}, nil)
	send := func(msg string) *net.UDPAddr {
		t.Helper()
		_, err := app.WriteToUDP([]byte(msg), front.LocalAddr().(*net.UDPAddr))
		if err != nil {
			t.Fatal(err)
		}
		var b [128]byte
		n, peer, err := dst.ReadFromUDP(b[:])
		if err != nil || string(b[:n]) != msg {
			t.Fatal("not forwarded", err)
		}
		return peer
	}
	peer := send("omitted")
	setPause(t, e, false)
	if _, err := dst.WriteToUDP([]byte("later"), peer); err != nil {
		t.Fatal(err)
	}
	x := waitFor(t, e, func(x Exchange) bool { return x.Connection == f.Connection })
	if x.Size != 5 || x.Transport != "UDP" {
		t.Fatal(x)
	}
	send("next")
	m := stopDisk(t, e)
	p := readPayloadCommand[packets.PayloadPage](t, e, command{Op: "payloadPage", Path: o.Dir, Session: m.ID, ID: f.Connection})
	if m.Count != 1 || p.Count != 2 || string(p.Items[0].Data) != "later" || string(p.Items[1].Data) != "next" || !p.UpGap || p.DownGap {
		t.Fatal(p)
	}
}

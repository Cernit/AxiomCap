package main

import (
	"bytes"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"time"

	"github.com/gorilla/websocket"
	"google.golang.org/protobuf/encoding/protowire"
)

// Only the documented v2 subscription is consumed. No eCapture collector or
// decoder SDK is linked into the app. See gojue/ecapture v2.12 protobuf/PROTOCOLS.md.
const observerProtocol = "ecapture.v2"

var (
	errObserverWire = errors.New("eCapture 数据格式不符，请使用 v2 的二进制订阅")
	errObserverMode = errors.New("请让 eCapture 输出已还原的 HTTP 消息（text 模式、pcapng 来源）")
)

// A bounded view of the scalar fields we consume. Unknown fields (including
// repeated TLS metadata) are skipped without allocating a model for them.
type wireFields struct {
	num  [20]uint64
	data [20][]byte
}

func readFields(b []byte, integers, blobs uint32) (wireFields, error) {
	var f wireFields
	var seen uint32
	for len(b) > 0 {
		n, typ, k := protowire.ConsumeTag(b)
		if k < 0 || !n.IsValid() {
			return f, errObserverWire
		}
		b = b[k:]
		bit := uint32(1) << n
		switch {
		case bit&(integers|blobs) == 0:
			k = protowire.ConsumeFieldValue(n, typ, b)
		case seen&bit != 0:
			return f, errObserverWire
		case typ == protowire.VarintType && integers&bit != 0:
			f.num[n], k = protowire.ConsumeVarint(b)
		case typ == protowire.BytesType && blobs&bit != 0:
			f.data[n], k = protowire.ConsumeBytes(b)
		default:
			return f, errObserverWire
		}
		if k < 0 {
			return f, errObserverWire
		}
		seen |= bit
		b = b[k:]
	}
	return f, nil
}

type observerText struct {
	connection, stream, direction, process string
	dst                                    string
	port                                   int
	payload                                []byte
	original                               int
}

func readObserverEntry(frame []byte) (text *observerText, heartbeat bool, err error) {
	// LogEntry.log_type must agree with its oneof payload.
	entry, err := readFields(frame, 1<<1, 1<<2|1<<3|1<<4)
	if err != nil {
		return nil, false, err
	}
	event, beat, log := entry.data[2], entry.data[3], entry.data[4]
	switch {
	case entry.num[1] == 0 && beat != nil && event == nil && log == nil:
		_, err = readFields(beat, 1<<1|1<<2, 1<<3)
		return nil, true, err
	case entry.num[1] == 1 && log != nil && beat == nil && event == nil:
		// Do not retain operational logs or collector command lines.
		var info struct {
			Event     string
			Collector struct{ Mode, TextSource string }
		}
		if json.Unmarshal(log, &info) == nil && info.Event == "collector_info" {
			c := info.Collector
			if c.Mode != "" && c.Mode != "text" || c.TextSource != "" && c.TextSource != "pcapng" {
				return nil, false, errObserverMode
			}
		}
		return nil, false, nil
	case entry.num[1] != 2 || event == nil || beat != nil || log != nil:
		return nil, false, errObserverWire
	}
	ev, err := readFields(event, 1<<1, 1<<2|1<<3|1<<4)
	if err != nil {
		return nil, false, err
	}
	if ev.num[1] != 1 || ev.data[2] == nil || ev.data[3] != nil || ev.data[4] != nil {
		return nil, false, errObserverMode
	}
	// TextEvent. Only argv[0] is relevant for Android's process name.
	f, err := readFields(ev.data[2], 1<<6|1<<10|1<<13|1<<15|1<<19,
		1<<2|1<<5|1<<8|1<<11|1<<14|1<<16|1<<18)
	if err != nil || f.num[10] != uint64(len(f.data[11])) || f.num[13] > 1 || f.num[6] > 65535 ||
		f.num[15] > 1<<32-1 || len(f.data[2]) > 512 || len(f.data[16]) > 32 || len(f.data[5]) > 64 ||
		len(f.data[8]) > 256 || len(f.data[18]) > 256 || len(f.data[14]) > 32 {
		return nil, false, errObserverWire
	}
	if len(f.data[11]) == 0 {
		return nil, false, nil
	}
	name := f.data[8]
	if arg, _, ok := bytes.Cut(f.data[18], []byte{0}); ok && len(arg) > 0 {
		name = arg
	}
	return &observerText{
		connection: string(f.data[2]), stream: string(f.data[16]), direction: string(f.data[14]),
		process: string(name), dst: string(f.data[5]), port: int(f.num[6]),
		payload: f.data[11], original: int(f.num[15]),
	}, false, nil
}

func nextObservation(ws *websocket.Conn) (*observerText, bool, error) {
	kind, frame, err := ws.ReadMessage()
	if err != nil {
		if errors.Is(err, websocket.ErrReadLimit) {
			return nil, false, errors.New("eCapture 单条事件超过 4 MiB，已断开")
		}
		return nil, false, errors.New("eCapture 订阅已断开，请检查本机采集器")
	}
	if kind != websocket.BinaryMessage {
		return nil, false, errObserverWire
	}
	return readObserverEntry(frame)
}

func connectObserver(port int, token string) (*websocket.Conn, error) {
	if port < 1 || port > 65535 {
		return nil, errors.New("eCapture 端口无效")
	}
	if token != "" {
		if _, err := hex.DecodeString(token); len(token) != 32 || err != nil {
			return nil, errors.New("eCapture 会话路径无效")
		}
	}
	// No proxy, DNS, remote hosts or redirects. Only subscribe to the local
	// read-only event feed, never to the collector configuration endpoint.
	addr := fmt.Sprintf("127.0.0.1:%d", port)
	dialer := websocket.Dialer{HandshakeTimeout: 3 * time.Second, Subprotocols: []string{observerProtocol}}
	ws, _, err := dialer.Dial("ws://"+addr+"/"+token, http.Header{"Origin": {"http://localhost"}})
	if err != nil {
		return nil, fmt.Errorf("无法连接本机 eCapture（%s），请检查订阅端口", addr)
	}
	ws.SetReadLimit(4 << 20)
	// The v2 server always sends a heartbeat before the first event.
	ws.SetReadDeadline(time.Now().Add(3 * time.Second))
	if ws.Subprotocol() != observerProtocol {
		ws.Close()
		return nil, errObserverWire
	}
	if _, heartbeat, err := nextObservation(ws); err != nil || !heartbeat {
		ws.Close()
		return nil, errors.New("未收到 eCapture v2 初始心跳，请检查订阅服务")
	}
	return ws, nil
}

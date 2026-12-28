package main

import (
	"encoding/hex"
	"errors"
	"os"
	"strconv"

	"dev.axiomcap/engine/internal/packets"
)

// Local JNI only. Raw bytes stay out of ordinary exports, remote readers and
// automatic plugin callbacks. A document export owns its detached FD even
// if the session has disappeared while the system picker was open.
func packetCommand(cmd command) (any, error) {
	var out *os.File
	if cmd.Op == "packetExport" {
		if cmd.FD <= 0 {
			return nil, errors.New("请选择导出文件")
		}
		out = os.NewFile(uintptr(cmd.FD), "pcapng")
		if out == nil {
			return nil, errRecording
		}
		defer out.Close()
	}
	s, err := openStore(cmd.Path, cmd.Session)
	if err != nil {
		return nil, err
	}
	m, err := s.metadata()
	if err != nil || m.Packets == nil {
		return nil, errors.New("本次会话没有原始包记录")
	}
	if m.Packets.Count == 0 && cmd.Op == "packetFlows" {
		return packets.Overview{}, nil
	}
	id := 0
	if cmd.ID != "" {
		id, err = strconv.Atoi(cmd.ID)
		if err != nil || id <= 0 {
			return nil, errReadInvalid
		}
	}
	r, err := packets.Open(s.dir)
	if err != nil {
		return nil, err
	}
	defer r.Close()
	switch cmd.Op {
	case "packetFlows":
		return r.List(cmd.Offset, cmd.Action)
	case "packetPage":
		return r.PageNumber(id, cmd.Offset, cmd.Action == "rates")
	case "packetDetail":
		return r.Page(id, cmd.Rev, true)
	case "packetFrames":
		var q packets.Framing
		if !decodeRead(cmd.Read, &q) {
			return nil, errReadInvalid
		}
		return r.Frames(id, cmd.Rev, q)
	case "packetExport":
		n, err := r.Export(out, id)
		if err != nil {
			return nil, err
		}
		return map[string]int64{"Bytes": n}, nil
	}
	return nil, errReadInvalid
}

// Socket bytes stay outside Exchange, including its JSON exports, remote
// readers and plugin views. Only this local reader opens a content archive.
func payloadCommand(cmd command) (any, error) {
	var out *os.File
	if cmd.Op == "payloadExport" {
		if cmd.FD <= 0 {
			return nil, errors.New("请选择导出文件")
		}
		out = os.NewFile(uintptr(cmd.FD), "tcp-stream")
		if out == nil {
			return nil, errRecording
		}
		defer out.Close()
	}
	s, err := openStore(cmd.Path, cmd.Session)
	if err != nil || !recordID.MatchString(cmd.ID) {
		return nil, errReadInvalid
	}
	var id packets.ConnectionID
	if _, err := hex.Decode(id[:], []byte(cmd.ID)); err != nil {
		return nil, errReadInvalid
	}
	m, err := s.metadata()
	if err != nil || m.Payloads == nil || !packetBackend(m.Backend) {
		return nil, errors.New("本次会话没有录制连接内容")
	}
	r, err := packets.OpenPayload(s.dir, id)
	if err != nil {
		if cmd.Op == "payloadPage" && errors.Is(err, packets.ErrNoPayload) {
			return packets.PayloadPage{}, nil
		}
		return nil, err
	}
	defer r.Close()
	if cmd.Op == "payloadPage" || cmd.Op == "payloadItem" {
		return r.Page(cmd.Offset, cmd.Op == "payloadItem")
	}
	if cmd.Action != "up" && cmd.Action != "down" {
		return nil, errReadInvalid
	}
	up := cmd.Action == "up"
	switch cmd.Op {
	case "payloadStream":
		return r.Stream(up, cmd.Rev)
	case "payloadFrames":
		var rule packets.Framing
		if !decodeRead(cmd.Read, &rule) {
			return nil, errReadInvalid
		}
		return r.Frames(up, cmd.Rev, rule)
	case "payloadExport":
		n, err := r.ExportStream(out, up)
		if err != nil {
			return nil, err
		}
		return map[string]int64{"Bytes": n}, nil
	}
	return nil, errReadInvalid
}

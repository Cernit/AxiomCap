package main

import (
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

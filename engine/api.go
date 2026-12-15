package main

import (
	"crypto/tls"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"sync"
)

var runtimeEngine = newEngine()
var lifecycle sync.Mutex

type command struct {
	Data                                      []byte
	Op, ID, Session, Token, Action, Path, Dir string
	FD                                        int
	Rev                                       int64
	Config                                    Config
	Edit                                      *Message
	Original                                  *Exchange
}

func handle(input []byte, owner ownerLookup) []byte {
	var cmd command
	err := json.Unmarshal(input, &cmd)
	var value any
	if err == nil {
		value, err = runtimeEngine.execute(cmd, owner)
	}
	if err != nil {
		value = map[string]string{"Error": err.Error()}
	}
	if value == nil {
		return nil
	}
	b, _ := json.Marshal(value)
	return b
}
func (e *Engine) execute(cmd command, owner ownerLookup) (any, error) {
	switch cmd.Op {
	case "switch":
		lifecycle.Lock()
		defer lifecycle.Unlock()
		c := cmd.Config
		if c.Mode == "off" {
			e.switchMode(c)
			return nil, nil
		}
		if c.Backend == "lab" {
			if err := e.startLab(); err != nil {
				return nil, err
			}
			e.switchMode(c)
			return nil, nil
		}
		if cmd.FD < 0 || c.Backend != "vpn" {
			return nil, fmt.Errorf("VPN 未建立")
		}
		file := os.NewFile(uintptr(cmd.FD), "tun")
		var cert *tls.Certificate
		if c.TLSHost != "" && c.Mode == "debug" {
			if c.Target == "" {
				file.Close()
				return nil, fmt.Errorf("需指定测试应用")
			}
			var err error
			cert, _, err = certificate(cmd.Dir, c.TLSHost, false)
			if err != nil {
				file.Close()
				return nil, err
			}
		}
		ctx := e.switchMode(c)
		err := e.connectTun(ctx, file, owner, cert)
		if err != nil {
			e.switchMode(Config{Mode: "off"})
		}
		return nil, err
	case "cert":
		lifecycle.Lock()
		defer lifecycle.Unlock()
		_, pub, err := certificate(cmd.Dir, cmd.Config.TLSHost, true)
		return map[string]string{"PEM": pub}, err
	case "rules":
		e.rules(cmd.Config.Rules)
	case "traffic":
		if t := e.counters(); t != nil {
			return map[string]int64{"Up": t.up.Load(), "Down": t.down.Load()}, nil
		}
		return nil, nil
	case "health":
		e.mu.Lock()
		defer e.mu.Unlock()
		return map[string]any{"Healthy": e.current != nil && e.current.Err() == nil, "Pending": len(e.pending)}, nil
	case "import":
		return e.importHTTP(cmd.Data, cmd.Action)
	case "open":
		data, err := os.ReadFile(cmd.Path)
		if err != nil {
			return nil, err
		}
		var saved struct{ Rows []Exchange }
		if err := json.Unmarshal(data, &saved); err != nil {
			return nil, err
		}
		e.mu.Lock()
		defer e.mu.Unlock()
		for _, x := range saved.Rows {
			if _, found := e.rows[x.ID]; !found {
				e.putLocked(x)
			}
		}
		return nil, nil
	case "snapshot":
		return e.snapshot(cmd.Rev), nil
	case "detail":
		if x, ok := e.lookup(cmd.ID); ok {
			return x, nil
		}
		return nil, errors.New("记录已移出内存")
	case "resolve":
		if cmd.Action != pass && cmd.Action != edit && cmd.Action != abort || (cmd.Action == edit) != (cmd.Edit != nil) {
			return nil, errors.New("无效处置")
		}
		return nil, e.resolve(cmd.Token, decision{cmd.Action, cmd.Edit})
	case "replay":
		if cmd.Original == nil {
			return nil, errors.New("缺少原始记录")
		}
		if cmd.Original.Source == "本机实验" || cmd.Original.Host == "lab.axiom.test" {
			lifecycle.Lock()
			err := e.startLab()
			lifecycle.Unlock()
			if err != nil {
				return nil, err
			}
		}
		id, err := e.replay(*cmd.Original, cmd.Edit)
		return map[string]string{"ID": id}, err
	case "sample":
		s, err := e.sample(cmd.Path)
		return map[string]string{"Result": s}, err
	case "archive", "delete":
		e.mu.Lock()
		defer e.mu.Unlock()
		rows := []Exchange{}
		for _, id := range e.order {
			x := e.rows[id]
			if x.Session != cmd.Session {
				continue
			}
			if x.Ticket != "" || x.State == "发送中" || x.State == "等待上游" {
				return nil, fmt.Errorf("请先处理等待中的请求")
			}
			rows = append(rows, x)
		}
		if cmd.Op == "archive" {
			return map[string]any{"Version": 1, "Rows": rows}, nil
		}
		keep := make([]string, 0, len(e.order))
		for _, id := range e.order {
			if x := e.rows[id]; x.Session == cmd.Session {
				e.used -= x.weight()
				delete(e.rows, id)
			} else {
				keep = append(keep, id)
			}
		}
		e.order = keep
		e.rev++
	default:
		return nil, errors.New("未知操作")
	}
	return nil, nil
}

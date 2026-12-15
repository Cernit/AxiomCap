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
	Data                                           []byte
	Op, ID, Session, Token, Action, Path, Out, Dir string
	FD                                             int
	Rev                                            int64
	Config                                         Config
	Edit                                           *Message
	Original                                       *Exchange
}

type archiveMeta struct {
	Count        int
	StartAt      int64
	EndAt        int64
	App          string
	Source       string
	OfflineTitle string
	Apps         []string
	PrimaryApps  []string
	Hosts        []string
	IPs          []string
	Replays      int
	Modified     int
	Blocked      int
	Hits         int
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
	case "meta":
		data, err := os.ReadFile(cmd.Path)
		if err != nil {
			return nil, err
		}
		var saved struct{ Rows []Exchange }
		if err := json.Unmarshal(data, &saved); err != nil {
			return nil, err
		}
		return summarizeArchive(saved.Rows), nil
	case "archive":
		var prev struct{ Rows []Exchange }
		if cmd.Path != "" {
			data, err := os.ReadFile(cmd.Path)
			if err != nil {
				return nil, fmt.Errorf("读取已有存档失败：%w", err)
			}
			if err := json.Unmarshal(data, &prev); err != nil {
				return nil, fmt.Errorf("已有存档无法读取，已保留原文件：%w", err)
			}
		}
		e.mu.Lock()
		live := []Exchange{}
		for _, id := range e.order {
			x := e.rows[id]
			if x.Session != cmd.Session {
				continue
			}
			if x.Ticket != "" || x.State == "发送中" || x.State == "等待上游" {
				e.mu.Unlock()
				return nil, fmt.Errorf("请先处理等待中的请求")
			}
			live = append(live, x)
		}
		e.mu.Unlock()
		if len(live) == 0 {
			return nil, fmt.Errorf("没有可保存的记录")
		}
		rows := mergeExchanges(prev.Rows, live)
		if cmd.Out != "" {
			if err := writeArchiveFile(cmd.Out, rows); err != nil {
				return nil, err
			}
			return summarizeArchive(rows), nil
		}
		return map[string]any{"Version": 1, "Rows": rows}, nil
	case "delete":
		e.mu.Lock()
		defer e.mu.Unlock()
		for _, id := range e.order {
			x := e.rows[id]
			if x.Session != cmd.Session {
				continue
			}
			if x.Ticket != "" || x.State == "发送中" || x.State == "等待上游" {
				return nil, fmt.Errorf("请先处理等待中的请求")
			}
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

func mergeExchanges(prev, live []Exchange) []Exchange {
	if len(prev) == 0 {
		return live
	}
	merged := make([]Exchange, 0, len(prev)+len(live))
	index := make(map[string]int, len(prev)+len(live))
	for _, x := range prev {
		if x.ID == "" {
			continue
		}
		if _, exists := index[x.ID]; exists {
			continue
		}
		index[x.ID] = len(merged)
		merged = append(merged, x)
	}
	for _, x := range live {
		if i, exists := index[x.ID]; exists {
			merged[i] = x
		} else {
			index[x.ID] = len(merged)
			merged = append(merged, x)
		}
	}
	return merged
}

func writeArchiveFile(path string, rows []Exchange) error {
	f, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	enc := json.NewEncoder(f)
	enc.SetEscapeHTML(false)
	err = enc.Encode(map[string]any{"Version": 1, "Rows": rows})
	if err == nil {
		err = f.Sync()
	}
	if cerr := f.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		_ = os.Remove(path)
	}
	return err
}

func summarizeArchive(rows []Exchange) archiveMeta {
	meta := archiveMeta{
		Count:       len(rows),
		Apps:        []string{},
		PrimaryApps: []string{},
		Hosts:       []string{},
		IPs:         []string{},
	}
	if len(rows) == 0 {
		return meta
	}
	earliest := rows[0]
	meta.StartAt = earliest.At
	seenApps := map[string]struct{}{}
	seenPrimary := map[string]struct{}{}
	seenHosts := map[string]struct{}{}
	seenIPs := map[string]struct{}{}
	for _, x := range rows {
		if x.At < meta.StartAt {
			meta.StartAt = x.At
			earliest = x
		}
		if end := x.At + x.Duration + x.WaitMs; end > meta.EndAt {
			meta.EndAt = end
		}
		if x.App != "" {
			if _, ok := seenApps[x.App]; !ok {
				seenApps[x.App] = struct{}{}
				meta.Apps = append(meta.Apps, x.App)
			}
		}
		if x.Parent == "" {
			if _, ok := seenPrimary[x.App]; !ok {
				seenPrimary[x.App] = struct{}{}
				meta.PrimaryApps = append(meta.PrimaryApps, x.App)
			}
		} else {
			meta.Replays++
		}
		if x.Host != "" {
			if _, ok := seenHosts[x.Host]; !ok {
				seenHosts[x.Host] = struct{}{}
				meta.Hosts = append(meta.Hosts, x.Host)
			}
		}
		if x.IP != "" {
			if _, ok := seenIPs[x.IP]; !ok {
				seenIPs[x.IP] = struct{}{}
				meta.IPs = append(meta.IPs, x.IP)
			}
		}
		if x.RequestAction == "修改放行" || x.ResponseAction == "修改放行" {
			meta.Modified++
		}
		if x.State == "已阻断" {
			meta.Blocked++
		}
		if len(x.Hits) > 0 {
			meta.Hits++
		}
	}
	if len(meta.PrimaryApps) == 1 {
		meta.App = meta.PrimaryApps[0]
	}
	if earliest.Source != "" {
		meta.Source = earliest.Source
	} else {
		meta.Source = "本地存档"
	}
	if meta.Source == "离线明文" {
		switch {
		case earliest.Host != "":
			meta.OfflineTitle = earliest.Host
		case earliest.IP != "":
			meta.OfflineTitle = earliest.IP
		default:
			meta.OfflineTitle = "未知目标"
		}
	}
	return meta
}

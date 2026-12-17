package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"runtime"
	"slices"
	"sync"
)

var runtimeEngine = newEngine()
var lifecycle sync.Mutex

type command struct {
	IDs                                              []string
	HAR                                              harOptions
	Messages                                         messageQuery
	MaxSteps                                         int
	Plugin                                           pluginOptions
	Script                                           Script
	Changes                                          []rewrite
	Highlight, Comment                               string
	Search                                           searchOptions
	Data                                             []byte
	Op, ID, Session, Token, Action, Path, Out, Proxy string
	FD                                               int
	Rev                                              int64
	Config                                           Config
	Edit                                             *Message
	Original                                         *Exchange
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
	Annotations  int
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
	if raw, ok := value.(json.RawMessage); ok {
		return raw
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
		switch c.Backend {
		case "ecapture":
			return e.startObserver(c)
		case "vpn":
			if cmd.FD <= 0 {
				return nil, fmt.Errorf("VPN 未建立")
			}
			file := os.NewFile(uintptr(cmd.FD), "tun")
			ca, err := e.captureCA(c, cmd.Data)
			if err != nil {
				file.Close()
				return nil, err
			}
			ctx := e.switchMode(c)
			err = e.connectTun(ctx, file, owner, ca)
			if err != nil {
				e.switchMode(Config{Mode: "off"})
				return nil, err
			}
			_, session, _ := e.config()
			return map[string]string{"Session": session}, nil
		case "tproxy":
			// The optional descriptor belongs to the engine even if the CA
			// or TCP setup fails. Never route UDP until its reader is ready.
			var tun *os.File
			if cmd.FD > 0 {
				tun = os.NewFile(uintptr(cmd.FD), "root-udp")
				defer func() {
					if tun != nil {
						tun.Close()
					}
				}()
			}
			ca, err := e.captureCA(c, cmd.Data)
			if err != nil {
				return nil, err
			}
			ln4, ln6, err := e.listenTProxy()
			if err != nil {
				return nil, err
			}
			ctx := e.switchMode(c)
			port4, port6 := e.connectTProxy(ctx, ln4, ln6, owner, ca)
			udp := false
			if tun != nil {
				udp = e.connectTun(ctx, tun, owner, ca) == nil
				tun = nil // connectTun owns it, including on error
			}
			_, session, _ := e.config()
			return map[string]any{"Session": session, "Port4": port4, "Port6": port6, "UDP": udp}, nil
		default:
			return nil, fmt.Errorf("不支持的抓包方式")
		}
	case "observerPackage", "observerInstall", "observerImport":
		p, err := androidObserver(runtime.GOARCH)
		if err != nil {
			return nil, err
		}
		switch cmd.Op {
		case "observerInstall":
			return nil, p.install(cmd.Path, cmd.Proxy)
		case "observerImport":
			if cmd.FD <= 0 {
				return nil, errors.New("无法读取压缩包")
			}
			file := os.NewFile(uintptr(cmd.FD), "release")
			defer file.Close()
			return nil, p.unpack(cmd.Path, file)
		}
		return p, nil
	case "cert":
		der, err := e.issueCA(cmd.Data)
		return map[string][]byte{"DER": der}, err
	case "rules":
		e.updateRules(cmd.Config)
	case "plugin":
		return e.pluginCommand(cmd)
	case "checkScript":
		return nil, checkScript(cmd.Script)
	case "packageScript":
		data, err := packageScript(cmd.Script)
		return map[string][]byte{"Data": data}, err
	case "generateScript":
		source, err := generateScript(cmd.Action, cmd.Changes)
		return map[string]string{"Source": source}, err
	case "testScript":
		return e.testScript(cmd.Script, cmd.ID)
	case "scriptSample":
		return e.scriptSample(cmd.ID)
	case "traffic":
		if t := e.counters(); t != nil {
			return map[string]int64{"Up": t.up.Load(), "Down": t.down.Load()}, nil
		}
		return nil, nil
	case "health":
		e.mu.Lock()
		defer e.mu.Unlock()
		return map[string]any{
			"Healthy": e.current != nil && e.current.Err() == nil, "Pending": len(e.pending),
			"Issue": e.backendIssue, "Skipped": e.skipped,
		}, nil
	case "import":
		return e.importHTTP(cmd.Data, cmd.Action)
	case "inspectHAR", "importHAR":
		return e.importHAR(cmd)
	case "previewHAR", "exportHAR":
		return e.exportHAR(cmd)
	case "preview":
		return bodyPreview(cmd.Edit), nil
	case "annotate":
		return nil, e.annotate(cmd.Session, cmd.ID, cmd.Highlight, cmd.Comment)
	case "markRecords":
		changed, err := e.markRecords(cmd.Session, cmd.IDs, cmd.Highlight)
		return map[string]int{"Changed": changed}, err
	case "search":
		return e.search(cmd.Session, cmd.Search)
	case "messages":
		return e.messageHistory(cmd.Session, cmd.Messages)
	case "transform":
		data, err := transform(cmd.Action, cmd.Data)
		return map[string][]byte{"Data": data}, err
	case "smartDecode":
		steps, err := smartDecode(cmd.Data, cmd.MaxSteps)
		return map[string]any{"Steps": steps}, err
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
	case "guardHits":
		return e.guardSnapshot(cmd.Rev), nil
	case "detail":
		if x, ok := e.lookup(cmd.ID); ok {
			if x.Application == "WebSocket" {
				x.Messages = slices.Clone(x.Messages)
				for i := range x.Messages {
					x.Messages[i].CloseInfo = x.Messages[i].closeInfo()
				}
			}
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
		id, err := e.replay(*cmd.Original, cmd.Edit)
		return map[string]string{"ID": id}, err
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
		if x.Highlight != "" || x.Comment != "" {
			meta.Annotations++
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
	if meta.Source == "离线明文" || meta.Source == harSource {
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

package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"runtime"
	"slices"
	"sync"
	"time"
)

var runtimeEngine = newEngine()
var lifecycle sync.Mutex

type command struct {
	LAN                                              string
	ExpectedRevision                                 string
	importPeer                                       *remotePeer
	exportSink                                       io.Writer
	Mutations                                        []string
	AnalysisTools                                    []string
	ConfigDomains                                    []string
	ConfigAccess                                     string
	Device                                           captureDevice
	Controls                                         []string
	Profile                                          string
	Confirmed                                        bool
	QueryFields, DetailFields                        []string
	Read                                             json.RawMessage
	Since, Until                                     int64
	Offset                                           int
	IDs                                              []string
	HAR, JSON                                        fileOptions
	Messages                                         messageQuery
	Files                                            []schemaFile
	ProtoType                                        string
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

// Check the same conditions when a saved configuration is loaded and when
// it is edited. A malformed exclusion must not turn into implicit opt-in.
func (c Config) validateCapture() error {
	if err := c.validateApps(); err != nil {
		return err
	}
	if err := c.TLS.validate(); err != nil {
		return err
	}
	if c.Recording != nil && (c.Mode != "debug" || !c.Recording.valid()) {
		return errors.New("抓包存储设置无效")
	}
	if len(c.UnpinMacKey) != 0 && len(c.UnpinMacKey) != 32 {
		return errors.New("Unpin 会话密钥长度无效")
	}
	return nil
}

const maxReadInput = 4096

// A local query can also contain the 500-row tag snapshot and up to 64
// target rules. This limit never applies to network requests.
const maxLocalQuery = 8 << 20

func decodeRead(raw []byte, q any) bool {
	return decodeRequest(raw, q, maxReadInput)
}

func decodeRequest(raw []byte, q any, limit int) bool {
	return len(raw) <= limit && scanJSON(raw, 4096, true) == nil && decodeBounded(raw, q, limit)
}

func decodeBounded(raw []byte, q any, limit int) bool {
	if len(raw) > limit {
		return false
	}
	raw = bytes.TrimSpace(raw)
	if len(raw) == 0 || raw[0] != '{' || !json.Valid(raw) {
		return false
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	d.DisallowUnknownFields()
	return d.Decode(q) == nil
}

func callRead[Q, R any](ctx context.Context, raw []byte, call func(context.Context, Q) (R, error)) (any, error) {
	var q Q
	if !decodeRead(raw, &q) {
		return nil, errReadInvalid
	}
	return call(ctx, q)
}

// Only the Android bridge gets a local reader.
func localRead[Q, R any](raw json.RawMessage, limit int, call func(context.Context, Q) (R, error)) (any, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var q Q
	if !decodeBounded(raw, &q, limit) {
		return nil, errReadInvalid
	}
	result, err := call(ctx, q)
	if errors.Is(err, context.DeadlineExceeded) {
		return nil, errors.New("timeout")
	}
	return result, err
}

func (e *Engine) execute(cmd command, owner ownerLookup) (any, error) {
	switch cmd.Op {
	case "operations_get":
		var q struct {
			ID string `json:"operationId"`
		}
		if !decodeRead(cmd.Read, &q) {
			return nil, errReadInvalid
		}
		return e.localOperation(q.ID)
	case "sessionImportPreview", "sessionImport":
		return e.localImport(cmd)
	case "sessionExportPreview", "sessionExport":
		return e.localExport(cmd)
	case "sessionDeletePreview", "sessionDelete":
		return e.localDelete(cmd)
	case "schemaChangePreview", "schemaChange":
		return e.localSchema(cmd)
	case "mutationDecide":
		return e.decideMutation(cmd)
	case "records_annotate":
		var q annotationRequest
		if !decodeRequest(cmd.Read, &q, maxMutationInput) {
			return nil, errReadInvalid
		}
		return e.localReader(cmd.Path).annotateRecords(nil, q)
	case "workspaceLoad", "workspaceDecode", "workspacePrepare", "workspaceDecide", "workspaceFinish", "workspaceRuntime", "workspaceRulePreview":
		return e.workspaceCommand(cmd)
	case "controlHost", "controlPreview", "controlSubmit", "controlTake", "controlBegin", "controlFinish", "controlReset":
		return e.controlCommand(cmd)
	case "remoteStart", "remoteStartLAN", "remotePairing", "remoteStop", "remoteStatus", "remoteApprove", "remoteRevoke", "remoteStandby":
		return e.remoteCommand(cmd)
	case "capabilities":
		return e.localReader(cmd.Path).capabilities(), nil
	case "capture_status":
		return e.localReader(cmd.Path).captureStatus()
	case "sessions_list":
		return localRead(cmd.Read, maxReadInput, e.localReader(cmd.Path).listSessions)
	case "records_list":
		return localRead(cmd.Read, maxLocalQuery, e.localReader(cmd.Path).listRecords)
	case "records_messages":
		return localRead(cmd.Read, maxLocalQuery, e.localReader(cmd.Path).readMessages)
	case "records_tags":
		return localRead(cmd.Read, maxLocalQuery, e.localReader(cmd.Path).readTags)
	case "records_checks":
		return localRead(cmd.Read, maxLocalQuery, e.localReader(cmd.Path).readChecks)
	case "records_analyze":
		return localRead(cmd.Read, maxLocalQuery, e.localReader(cmd.Path).analyzeRecords)
	case "records_inspect":
		return localRead(cmd.Read, maxReadInput, e.localReader(cmd.Path).inspectRecord)
	case "records_compare":
		return localRead(cmd.Read, maxReadInput, e.localReader(cmd.Path).compareRecords)
	case "bytes_transform", "bytes_smart_decode", "protobuf_types", "records_protobuf",
		"rules_preview", "scripts_check", "scripts_test", "plugin_actions", "plugin_tool",
		"plugin_transform", "plugin_inspect", "plugin_session":
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		return e.localReader(cmd.Path).analysisTool(ctx, cmd.Op, cmd.Read)
	case "snapshot_inspect":
		return localRead(cmd.Read, maxLocalQuery, inspectSnapshot)
	case "snapshot_compare":
		return localRead(cmd.Read, maxLocalQuery, compareSnapshot)
	case "cancel_tags":
		e.tagJobs.cancel(cmd.Token)
		return nil, nil
	case "snapshot_tags":
		var q snapshotTagQuery
		if cmd.Token == "" || !decodeBounded(cmd.Read, &q, maxLocalQuery) {
			return nil, errReadInvalid
		}
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
		defer cancel()
		var result snapshotTagResult
		err := e.tagJobs.run(ctx, cmd.Token, func(ctx context.Context) error {
			var err error
			result, err = e.snapshotTags(ctx, q)
			return err
		})
		return result, err
	case "snapshot_analyze":
		return localRead(cmd.Read, maxLocalQuery, e.analyzeSnapshot)
	case "query_presets":
		return queryPresets(cmd.Read)
	case "query_scope":
		return validateQueryScope(cmd.Read)
	case "snapshot_select":
		return e.selectSnapshot(cmd.Read)
	case "records_get":
		return localRead(cmd.Read, maxReadInput, e.localReader(cmd.Path).getRecord)
	case "pauseCapture", "resumeCapture", "markMoment":
		// Keep the old private JNI result shapes without a second write path.
		action := map[string]string{"pauseCapture": "capture_pause", "resumeCapture": "capture_resume", "markMoment": "capture_mark"}[cmd.Op]
		e.mu.Lock()
		defer e.mu.Unlock()
		job, err := e.reserveLocked(nil, action, controlRequest{Session: cmd.Session, Label: cmd.Comment}, false)
		if err != nil {
			return nil, err
		}
		result := e.beginControlLocked(job, captureDevice{})
		if result.Error != "" {
			return nil, errors.New(result.Error)
		}
		if result.Moment != nil {
			return *result.Moment, nil
		}
		return map[string]bool{"CapturePaused": result.Status.Paused}, nil
	case "captureView":
		e.mu.Lock()
		defer e.mu.Unlock()
		if e.cfg.Mode != "debug" || e.session != cmd.Session {
			return nil, errors.New("本次抓包已结束")
		}
		var ids []string
		for id, row := range e.rows {
			if row.Session == cmd.Session {
				ids = append(ids, id)
			}
		}
		return map[string]any{"IDs": ids}, nil
	case "recordList", "recordOpen", "recordMatch", "recordPage", "recordDetail", "recordBodyInfo", "recordSlice", "recordExport", "recordDelete", "recordStatus":
		return e.recordCommand(cmd)
	case "rootPorts":
		// Exercise the same binds as a real start without switching sessions.
		v4, v6 := listenTProxy()
		if v4 != nil {
			defer v4.Close()
		}
		if v6 != nil {
			defer v6.Close()
		}
		return map[string]int{"Port4": listenerPort(v4), "Port6": listenerPort(v6)}, nil
	case "switch":
		lifecycle.Lock()
		defer lifecycle.Unlock()
		c := cmd.Config
		if c.Mode == "off" {
			e.switchMode(c)
			return nil, nil
		}
		if err := c.validateCapture(); err != nil {
			if cmd.FD > 0 && (c.Backend == "vpn" || c.Backend == "tproxy") {
				os.NewFile(uintptr(cmd.FD), "tun").Close()
			}
			return nil, err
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
			e.setCA(ctx, ca)
			err = e.connectTun(ctx, file, owner, ca)
			if err != nil {
				e.switchMode(Config{Mode: "off"})
				return nil, err
			}
			_, session, _ := e.config()
			return map[string]string{"Session": session}, nil
		case "tproxy":
			// The optional descriptor belongs to the engine even if the CA
			// or TCP setup fails. Never route packets until its reader is ready.
			var tun *os.File
			if cmd.FD > 0 {
				tun = os.NewFile(uintptr(cmd.FD), "root-tun")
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
			ln4, ln6 := listenTProxy()
			if ln4 == nil && ln6 == nil && tun == nil {
				return nil, errors.New("Root 透明代理的 TCP 监听和 TUN 均不可用")
			}
			ctx := e.switchMode(c)
			e.setCA(ctx, ca)
			port4, port6 := e.connectTProxy(ctx, ln4, ln6, owner, ca)
			tunReady := false
			if tun != nil {
				err = e.connectTun(ctx, tun, owner, ca)
				tun = nil // connectTun owns it, including on error
				if err != nil && ln4 == nil && ln6 == nil {
					e.switchMode(Config{Mode: "off"})
					return nil, err
				}
				tunReady = err == nil
			}
			_, session, _ := e.config()
			return map[string]any{"Session": session, "Port4": port4, "Port6": port6, "TUN": tunReady, "UDP": tunReady}, nil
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
	case "validateTLS":
		return nil, cmd.Config.TLS.validate()
	case "rules":
		if err := cmd.Config.validateCapture(); err != nil {
			return nil, err
		}
		e.updateRules(cmd.Config)
	case "unpinMac":
		if len(cmd.Config.UnpinMacKey) != 0 && len(cmd.Config.UnpinMacKey) != 32 {
			return nil, errors.New("Unpin 会话密钥长度无效")
		}
		e.updateUnpinMac(cmd.Config.UnpinMacKey, cmd.Config.UnpinMacGen)
	case "plugin":
		return e.pluginCommand(cmd)
	case "recheck":
		return e.recheck(cmd.Session)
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
		flagged, high, visible := 0, 0, 0
		if e.cfg.Mode == "debug" {
			for _, x := range e.rows {
				if x.Session != e.session {
					continue
				}
				if x.Parent == "" {
					visible++
				}
				if len(x.Findings) > 0 {
					flagged++
					if x.Findings[0].Severity == "high" {
						high++
					}
				}
			}
		}
		var recording any
		if e.cfg.Mode == "debug" && e.lastRecorder != nil {
			recording = e.lastRecorder.state()
		}
		return map[string]any{
			"CapturePaused": e.cfg.capturePaused,
			"Recording":     recording, "Count": visible + e.captureDropped,
			"Healthy": e.current != nil && e.current.Err() == nil, "Pending": len(e.pending),
			"Issue": e.backendIssue, "Skipped": e.skipped, "Flagged": flagged, "High": high,
		}, nil
	case "import":
		return e.importHTTP(cmd.Data, cmd.Action, cmd.Path)
	case "inspectHAR", "importHAR":
		return e.importHAR(cmd)
	case "inspectJSON", "importJSON":
		return e.importJSON(cmd)
	case "previewJSON", "exportJSON":
		return e.exportJSON(cmd)
	case "previewHAR", "exportHAR":
		return e.exportHAR(cmd)
	case "preview":
		return bodyPreview(cmd.Edit), nil
	case "protoSchema", "schemaPreview":
		return e.schemas.command(cmd)
	case "protoDecode":
		decodeMu.Lock()
		defer decodeMu.Unlock()
		return e.schemas.active.Load().decode(cmd.Data, cmd.Path, cmd.Action == "response", cmd.ProtoType), nil
	case "annotate":
		if err := e.annotate(cmd.Session, cmd.ID, cmd.Highlight, cmd.Comment); err != nil {
			return nil, err
		}
		return nil, e.waitChanges(cmd.Session)
	case "markRecords":
		changed, err := e.markRecords(cmd.Session, cmd.IDs, cmd.Highlight)
		if err == nil {
			err = e.waitChanges(cmd.Session)
		}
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
		var saved archiveData
		if err := json.Unmarshal(data, &saved); err != nil {
			return nil, err
		}
		if err := e.importRows(cmd.Out, saved.Rows, saved.Moments, nil); err != nil {
			return nil, err
		}
		return map[string]any{"Moments": saved.Moments}, nil
	case "snapshot":
		result := e.snapshotFor(cmd.Rev, cmd.Action == "query")
		if cmd.Action == "query" {
			if v := e.plugins.currentTags(); int64(v) != cmd.Since {
				if result == nil {
					result = map[string]any{}
				}
				result.(map[string]any)["TagVersion"] = v
			}
		}
		return result, nil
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
			return x.localDetail(cmd.Action), nil
		}
		return nil, errors.New("记录已移出内存")
	case "editorBuild":
		return e.buildEdit(cmd)
	case "resolve":
		return nil, e.resolveLocal(cmd)
	case "replayPreview":
		return e.previewReplay(cmd)
	case "replay":
		id, err := e.replayLocal(cmd)
		return map[string]string{"ID": id}, err
	case "meta":
		data, err := os.ReadFile(cmd.Path)
		if err != nil {
			return nil, err
		}
		var saved archiveData
		if err := json.Unmarshal(data, &saved); err != nil {
			return nil, err
		}
		return summarizeArchive(saved.Rows), nil
	case "archive":
		var prev archiveData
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
			if x.Scan == "pending" {
				e.mu.Unlock()
				return nil, errors.New("插件正在检查，完成后即可导出")
			}
			if x.Ticket != "" || x.State == "发送中" || x.State == "等待上游" {
				e.mu.Unlock()
				return nil, fmt.Errorf("请先处理等待中的请求")
			}
			live = append(live, x)
		}
		marks := e.moments[cmd.Session]
		if len(marks) == 0 {
			marks = prev.Moments
		}
		e.mu.Unlock()
		if len(live) == 0 {
			return nil, fmt.Errorf("没有可导出的记录")
		}
		rows := mergeExchanges(prev.Rows, live)
		if cmd.Out != "" {
			if err := writeArchiveFile(cmd.Out, rows, marks...); err != nil {
				return nil, err
			}
			return summarizeArchive(rows), nil
		}
		result := map[string]any{"Version": 1, "Rows": rows}
		if len(marks) > 0 {
			result["Moments"] = marks
		}
		return result, nil
	case "delete":
		e.mu.Lock()
		defer e.mu.Unlock()
		return nil, e.removeRowsLocked(cmd.Session)
	default:
		return nil, errors.New("未知操作")
	}
	return nil, nil
}

func (e *Engine) removeRowsLocked(session string) error {
	for _, id := range e.order {
		x := e.rows[id]
		if x.Session != session {
			continue
		}
		if x.Ticket != "" || x.State == "发送中" || x.State == "等待上游" {
			return errors.New("请先处理等待中的请求")
		}
	}
	keep := make([]string, 0, len(e.order))
	for _, id := range e.order {
		if x := e.rows[id]; x.Session == session {
			// Removing the in-memory session must not discard an in-flight
			// check that the independent recording is still draining.
			if x.Scan == "pending" {
				e.detachLocked(x)
			}
			e.used -= x.weight()
			delete(e.rows, id)
			e.plugins.dropTags(id)
		} else {
			keep = append(keep, id)
		}
	}
	e.order = keep
	e.pruneMomentsLocked(session)
	e.rev++
	return nil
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

func writeArchiveFile(path string, rows []Exchange, marks ...moment) error {
	f, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	enc := json.NewEncoder(f)
	enc.SetEscapeHTML(false)
	err = enc.Encode(archiveData{Version: 1, Rows: rows, Moments: marks})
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
	if meta.Source == "离线明文" || meta.Source == harSource || meta.Source == jsonSource {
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

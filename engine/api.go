package main

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"runtime"
	"slices"
	"time"
)

var runtimeEngine = newEngine()

type command struct {
	RepeaterID       string
	Practice         string
	LAN              string
	APK              string
	ExpectedRevision string
	Device           captureDevice
	Confirmed        bool
	Read             json.RawMessage
	Since, Until     int64
	Offset           int

	Messages                                         messageQuery
	Files                                            []schemaFile
	ProtoType                                        string
	MaxSteps                                         int
	Plugin                                           pluginOptions
	Script                                           Script
	Changes                                          []rewrite
	Comment                                          string
	Search                                           searchOptions
	Data                                             []byte
	Op, ID, Session, Token, Action, Path, Out, Proxy string
	FD                                               int
	Rev                                              int64
	Config                                           Config
	Edit                                             *Message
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
	if cmd.Practice != "" {
		return e.practiceCommand(cmd)
	}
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
	case "practiceOpen":
		return e.openPractice(cmd.Read)
	case "sessionExportPreview", "sessionExport":
		return e.localExport(cmd)
	case "sessionDeletePreview", "sessionDelete":
		return e.localDelete(cmd)
	case "schemaChangePreview", "schemaChange":
		return e.localSchema(cmd)
	case "mutationRun":
		return e.runMutation(cmd)
	case "records_annotate":
		var q annotationRequest
		if !decodeRequest(cmd.Read, &q, maxMutationInput) {
			return nil, errReadInvalid
		}
		return e.localReader(cmd.Path).annotateRecords(nil, q)
	case "workspaceLoad", "workspaceDecode", "workspacePrepare", "workspaceTake", "workspaceFinish", "workspaceRuntime", "workspaceRulePreview":
		return e.workspaceCommand(cmd)
	case "controlHost", "controlPreview", "controlSubmit", "controlTake", "controlReport", "controlCheck", "controlBegin", "controlFinish", "controlReset":
		return e.controlCommand(cmd)
	case "remoteStart", "remoteStartLAN", "remoteStop", "remoteStatus", "remoteApprove", "remoteRevoke", "remoteStandby":
		return e.remoteCommand(cmd)
	case "capabilities":
		return e.localReader(cmd.Path).capabilities(), nil
	case "capture_status":
		return e.localReader(cmd.Path).captureStatus()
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
	case "snapshot_explore":
		return localRead(cmd.Read, maxLocalQuery, e.localReader(cmd.Path).explore)
	case "query_presets":
		return queryPresets(cmd.Read)
	case "snapshot_select":
		return e.selectSnapshot(cmd.Read)
	case "sessionTags":
		return e.sessionTags(cmd)
	case "sessionPage", "sessionDetail", "sessionIDs", "sessionTargets":
		return e.browseSession(cmd)
	case "captureView":
		return e.captureView(cmd.Session)
	case "packetFlows", "packetPage", "packetDetail", "packetFrames", "packetExport":
		return packetCommand(cmd)
	case "payloadPage", "payloadItem", "payloadStream", "payloadFrames", "payloadExport":
		return payloadCommand(cmd)
	case "recordList", "recordOpen", "recordMatch", "recordPage", "recordDetail", "recordBodyInfo", "recordSlice", "recordExport", "recordStatus":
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
		return e.switchCapture(cmd, owner)
	case "attachRootTun":
		return nil, e.attachRootTun(cmd.Session, cmd.FD, owner)
	case "replaceVpnTun":
		return nil, e.replaceVpnTun(cmd.Session, cmd.FD)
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
		e.updateUnpinMac(cmd.Config.UnpinMacKey, cmd.Config.UnpinMacGen, cmd.Config.BundleTransport, cmd.Config.BundleDir)
	case "localProxies":
		if err := validateLocalProxies(cmd.Config.LocalProxies); err != nil {
			return nil, err
		}
		e.updateLocalProxies(cmd.Config.LocalProxies)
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
	case "rootTraffic":
		if t := e.counters(); t != nil {
			return map[string]any{
				"IPv4": t.tcp4.snapshot(), "IPv6": t.tcp6.snapshot(),
				"UDP4": t.udp4.snapshot(), "UDP6": t.udp6.snapshot(),
			}, nil
		}
		return nil, nil
	case "traffic":
		if t := e.counters(); t != nil {
			return map[string]int64{"Up": t.up.Load(), "Down": t.down.Load()}, nil
		}
		return nil, nil
	case "health":
		return e.captureHealth(), nil
	case "preview":
		return bodyPreview(cmd.Edit), nil
	case "protoSchema":
		if cmd.Action != "list" {
			return nil, errReadInvalid
		}
		return e.schemas.change(cmd, false, nil)
	case "protoDecode":
		decodeMu.Lock()
		defer decodeMu.Unlock()
		return e.schemas.active.Load().decode(cmd.Data, cmd.Path, cmd.Action == "response", cmd.ProtoType), nil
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
	case "replayCancel":
		return nil, e.cancelLocalReplay(cmd.Token)
	case "archive":
		if cmd.Out != "" || cmd.Path != "" {
			return nil, errReadInvalid
		}
		snapshot := e.workingArchive(cmd.Session)
		if len(snapshot.Rows) == 0 {
			return nil, errors.New("没有可导出的记录")
		}
		for _, x := range snapshot.Rows {
			if x.Scan == "pending" || x.busy() {
				return nil, errReadBusy
			}
		}
		return snapshot, nil
	case "delete":
		e.mu.Lock()
		defer e.mu.Unlock()
		return nil, e.removeRowsLocked(cmd.Session)
	default:
		return e.localReader(cmd.Path).readOperation(context.Background(), cmd.Op, cmd.Read)
	}
	return nil, nil
}

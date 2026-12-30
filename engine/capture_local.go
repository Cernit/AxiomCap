package main

import (
	"errors"
	"net"
	"os"
	"sync"

	"dev.axiomcap/engine/internal/workspace"
)

var lifecycle sync.Mutex

// Both backends can supply a per-application TUN. Android verifies the UID
// and, for Root, checks the actual routes before committing the rules.
func packetBackend(backend string) bool { return backend == "vpn" || backend == "tproxy" }

func (c Config) packetScope() bool {
	return c.Mode == "debug" && packetBackend(c.Backend) && c.Apps == nil && workspace.ValidPackage(c.Target)
}

// Check the same conditions when a saved configuration is loaded and when
// it is edited. A malformed exclusion must not turn into implicit opt-in.
func (c Config) validateCapture() error {
	if c.Mode != "debug" {
		return errors.New("无效的抓包模式")
	}
	if err := c.validateApps(); err != nil {
		return err
	}
	if err := c.TLS.validate(); err != nil {
		return err
	}
	if c.Recording != nil && !c.Recording.valid() {
		return errors.New("抓包存储设置无效")
	}
	if c.Recording != nil && c.Recording.Packets && !c.packetScope() {
		return errors.New("录制原始包需要选择本地 VPN 或 Root 透明代理，并指定单个应用")
	}
	if len(c.UnpinMacKey) != 0 && len(c.UnpinMacKey) != 32 {
		return errors.New("Unpin 会话密钥长度无效")
	}
	if err := validateLocalProxies(c.LocalProxies); err != nil {
		return err
	}
	return nil
}

func (e *Engine) switchCapture(cmd command, owner ownerLookup) (any, error) {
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
			return nil, errors.New("VPN 未建立")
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
		raw := c.Recording != nil && c.Recording.Packets
		if raw && tun == nil {
			return nil, errors.New("Root 原始包录制需要可用的 TUN 接口")
		}
		ca, err := e.captureCA(c, cmd.Data)
		if err != nil {
			return nil, err
		}
		// A REDIRECT socket has already lost the TCP segment boundaries.
		// Zero ports make the Root helper try only TUN for both families.
		var ln4, ln6 net.Listener
		if !raw {
			ln4, ln6 = listenTProxy()
		}
		ctx := e.switchMode(c)
		e.setCA(ctx, ca)
		port4, port6 := e.connectTProxy(ctx, ln4, ln6, owner, ca)
		relay := ""
		if !raw {
			relay = e.listenRelay(ctx, owner, ca)
		}
		if ln4 == nil && ln6 == nil && relay == "" && tun == nil {
			e.switchMode(Config{Mode: "off"})
			return nil, errors.New("Root 透明代理的 TCP 监听和 TUN 均不可用")
		}
		tunReady := false
		if tun != nil {
			err = e.connectTun(ctx, tun, owner, ca)
			tun = nil // connectTun owns it, including on error
			if err != nil && (raw || (ln4 == nil && ln6 == nil && relay == "")) {
				e.switchMode(Config{Mode: "off"})
				return nil, err
			}
			tunReady = err == nil
		}
		_, session, _ := e.config()
		return map[string]any{"Session": session, "Port4": port4, "Port6": port6, "Relay": relay, "TUN": tunReady, "UDP": tunReady}, nil
	default:
		return nil, errors.New("不支持的抓包方式")
	}
}

// Lazily attach a Root TUN descriptor to an already-started tproxy session
// when one or more paths fall back from REDIRECT/TPROXY before COMMIT.
func (e *Engine) attachRootTun(session string, fd int, owner ownerLookup) error {
	if fd <= 0 {
		return errors.New("Root TUN 接口无效")
	}
	file := os.NewFile(uintptr(fd), "root-tun")
	lifecycle.Lock()
	defer lifecycle.Unlock()
	e.mu.Lock()
	if e.cfg.Mode != "debug" || e.cfg.Backend != "tproxy" || e.session != session || e.current == nil || e.current.Err() != nil {
		e.mu.Unlock()
		file.Close()
		return errors.New("Root 透明代理会话已结束")
	}
	ctx, ca := e.current, e.ca
	e.mu.Unlock()
	return e.connectTun(ctx, file, owner, ca)
}

func (e *Engine) captureView(session string) (map[string]any, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.cfg.Mode != "debug" || e.session != session {
		return nil, errors.New("本次抓包已结束")
	}
	var ids []string
	for id, row := range e.rows {
		if row.Session == session {
			ids = append(ids, id)
		}
	}
	return map[string]any{"IDs": ids, "Through": e.rev, "Count": len(ids) + e.captureDropped}, nil
}

func (e *Engine) captureHealth() map[string]any {
	e.mu.Lock()
	defer e.mu.Unlock()
	flagged, high, visible := 0, 0, 0
	if e.cfg.Mode == "debug" {
		for _, x := range e.rows {
			if x.Session != e.session {
				continue
			}
			if !x.isReplay() {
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
		"Recording":     recording, "Count": visible + e.captureDropped - e.replayDropped,
		"Healthy": e.current != nil && e.current.Err() == nil, "Pending": len(e.pending),
		"Issue": e.backendIssue, "Skipped": e.skipped, "Flagged": flagged, "High": high,
	}
}

package main

import (
	"context"
	_ "embed"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/signal"
	"strings"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

const executableName = "axiomcap-mcp"

//go:embed VERSION
var versionFile string

var executableVersion = strings.TrimSpace(versionFile)

const usage = `axiomcap-mcp · AxiomCap 电脑连接程序

  connect [IP[:端口] | 设备 ID]   首次配对、更新地址或重连
  devices                         检查已保存手机的连接和授权状态，* 表示当前选择
  disconnect                      断开当前选择，保留配对
  forget [设备 ID]                通知手机解除配对并删除本机记录
  forget --local 设备ID           只清理已无法联系的手机在本机的记录
  web [--no-open]                 启动本机网页
  serve [--profile full|capture]  启动 MCP stdio，默认全部工具，capture 仅抓包和基础分析
  --version                       显示本次执行的电脑程序版本
  call 操作名 [JSON | -]          调用手机 API 或电脑端工具，- 从标准输入读取
  call records_body_export JSON   将单条请求或响应正文保存到电脑临时文件

默认端口 9527。示例
  axiomcap-mcp connect 192.168.1.103
  axiomcap-mcp call capture_apps '{"query":"NetLab"}'
  axiomcap-mcp call config_get
  axiomcap-mcp call capture_preflight
  axiomcap-mcp call capture_start
  axiomcap-mcp call capture_status
  axiomcap-mcp call records_list '{"sessionId":"替换为本次的 status.sessionId","source":"liveHistory","includeContext":true}'
  axiomcap-mcp call capture_stop '{"sessionId":"替换为本次的 status.sessionId"}'
  axiomcap-mcp call sessions_list

本次抓包录制原始包（本地 VPN 或 Root 透明代理，指定独占 UID 的单个应用）
  axiomcap-mcp call capture_preflight '{"packets":true}'
  axiomcap-mcp call capture_start '{"packets":true}'`

func main() {
	args := os.Args[1:]
	if len(args) == 1 && (args[0] == "--version" || args[0] == "version") {
		fmt.Println(executableName, executableVersion)
		return
	}
	if len(args) == 0 || args[0] == "help" || args[0] == "--help" || args[0] == "-h" {
		fmt.Println(usage)
		return
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt)
	defer stop()
	d, err := openDesktop()
	if err == nil {
		err = d.run(ctx, args, os.Stdin, os.Stdout)
	}
	if err != nil {
		if detail, ok := describeError(err, false); ok {
			fmt.Fprintln(os.Stderr, detail)
		} else {
			fmt.Fprintln(os.Stderr, err)
		}
		os.Exit(1)
	}
}

func parseServeProfile(args []string) (toolProfile, error) {
	if len(args) == 0 {
		return fullProfile, nil
	}
	if len(args) == 2 && args[0] == "--profile" {
		switch profile := toolProfile(args[1]); profile {
		case fullProfile, captureProfile:
			return profile, nil
		}
	}
	return "", errors.New(usage)
}

func (d *desktop) run(ctx context.Context, args []string, in io.Reader, out io.Writer) error {
	argument := ""
	if len(args) > 1 {
		argument = args[1]
	}
	switch {
	case args[0] == "serve":
		profile, err := parseServeProfile(args[1:])
		if err != nil {
			return err
		}
		return server(d.phone(""), profile).Run(ctx, &mcp.StdioTransport{})
	case args[0] == "devices" && len(args) == 1:
		state, err := d.load()
		if err != nil {
			return err
		}
		if len(state.Phones) == 0 {
			fmt.Fprintln(out, "尚未配对，请运行 axiomcap-mcp connect 手机IP")
			return nil
		}
		status := d.deviceStatuses(ctx, state.Phones)
		if err := ctx.Err(); err != nil {
			return err
		}
		for i, dev := range state.Phones {
			mark, selection := " ", ""
			if dev.ID == state.Active {
				mark, selection = "*", "  [已选中]"
			}
			fmt.Fprintf(out, "%s %s  %s  %s%s\n", mark, dev.ID[:12], dev.Address, status[i], selection)
		}
		return nil
	case args[0] == "connect" && len(args) <= 2:
		dev, err := d.connect(ctx, argument, out)
		if err != nil {
			return err
		}
		fmt.Fprintf(out, "已连接 %s  %s\n", dev.ID[:12], dev.Address)
		return nil
	case args[0] == "disconnect" && len(args) == 1:
		if err := d.update(func(s *devices) error { s.Active = ""; return nil }); err != nil {
			return err
		}
		fmt.Fprintln(out, "已断开，配对已保留。")
		return nil
	case args[0] == "forget" && len(args) == 3 && argument == "--local" && args[2] != "":
		if err := d.forget(ctx, args[2], true); err != nil {
			return err
		}
		fmt.Fprintln(out, "仅移除了本机记录。原手机仍可能信任本机，请在手机上解除配对。")
		return nil
	case args[0] == "forget" && len(args) <= 2 && argument != "--local":
		if err := d.forget(ctx, argument, false); err != nil {
			return err
		}
		fmt.Fprintln(out, "已解除配对。")
		return nil
	case args[0] == "web" && (len(args) == 1 || len(args) == 2 && argument == "--no-open"):
		dev, err := d.selected("")
		if err != nil {
			return err
		}
		return serveBrowser(ctx, d.phone(dev.ID), argument == "")
	case args[0] == "call" && len(args) >= 2 && len(args) <= 3 && operationName(argument):
		data := []byte("{}")
		if len(args) == 3 {
			if args[2] == "-" {
				var err error
				data, err = io.ReadAll(io.LimitReader(in, int64(inputLimit(argument)+1)))
				if err != nil {
					return err
				}
			} else {
				data = []byte(args[2])
			}
		}
		if len(data) > inputLimit(argument) || !json.Valid(data) {
			return errors.New("invalid_argument")
		}
		if argument == "server_info" {
			var fields map[string]json.RawMessage
			if json.Unmarshal(data, &fields) != nil || fields == nil || len(fields) != 0 {
				return errors.New("invalid_argument")
			}
			return json.NewEncoder(out).Encode(running.info())
		}
		if argument == "records_body_export" {
			return d.phone("").exportBodyCLI(ctx, data, out)
		}
		if argument == "capabilities" {
			caps, err := d.phone("").capabilities(ctx, json.RawMessage(data))
			if err != nil {
				return err
			}
			return json.NewEncoder(out).Encode(caps)
		}
		var raw json.RawMessage
		if err := d.phone("").post(ctx, argument, json.RawMessage(data), &raw); err != nil {
			return err
		}
		_, err := fmt.Fprintln(out, string(raw))
		return err
	default:
		return errors.New(usage)
	}
}

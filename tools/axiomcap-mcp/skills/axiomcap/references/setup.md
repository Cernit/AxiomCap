# 电脑连接与更新

## 安装到固定位置

从手机安装或更新时，在可信局域网内或经已授权的 ADB 转发访问手机显示的下载地址。按清单自动核对 ZIP、程序和 Skill 文件的大小与摘要，发现不一致就停止。始终保留许可和用户修改过的文件。

| 平台 | 可执行文件 |
|---|---|
| macOS Apple Silicon、Linux x86_64 | `~/.local/bin/axiomcap-mcp` |
| Windows x86_64 | `%LOCALAPPDATA%\AxiomCap\bin\axiomcap-mcp.exe` |

- 创建当前用户专用的目录，将路径展开成绝对路径。下文的 `axiomcap-mcp` 均指这个文件。macOS 和 Linux 给当前用户添加执行权限。Windows PowerShell 用调用运算符 `&` 运行带引号的路径。
- 只更新已确认由本安装管理的文件。遇到不明同名文件或用户自定义路径，先核对用途，避免覆盖。CLI 和 MCP 使用同一个系统账户，保留原配对目录，已设置 `AXIOMCAP_MCP_HOME` 时保持一致。
- 更新时将新程序放在同目录的临时文件中，核对 `--version`，保留上一版以便回退。先退出自己管理的旧版 `serve` 和 `web`，再替换固定路径的程序并更新 Skill，重启原服务。文件被占用时提示用户关闭对应服务，保留原安装。
- 旧配置如指向版本目录，验证固定位置的程序后只迁移一次启动命令。后续升级沿用该命令，无需重新配对。

## 核对升级结果

- 更新后重启当前宿主管理的 MCP 服务并刷新工具列表。每个宿主可有独立的 `serve` 进程，不要批量结束其他会话。仅替换文件或软链接，已运行的进程仍会使用启动时的程序。
- 在当前宿主调用 MCP `server_info`，无需连接手机。把运行中的 `serverVersion` 与下载清单、固定路径执行的 `--version` 比较。`installedVersion` 是启动路径当前指向的版本，无法识别时为 `null`。`restartRequired=true` 时检查启动路径、重启并复查。若宿主写死了旧版目录，即使返回 `false` 也要核对版本号。
- 若缺少 `server_info`、`capabilities.serverVersion` 或工具拒绝文档中的参数，先检查旧进程和宿主缓存。CLI 的 `call server_info` 只检查新启动的 CLI。无法重载宿主时明确说明 MCP 尚未验证。
- 读取失败时核对 `code` 和 `suggestion`。`pair_required` 先检查设备选择，`unauthorized` 核对手机信任并按需重新配对，`device_unavailable` 检查远程开关和网络，`version_mismatch` 核对手机 API 与桌面端兼容性。身份不匹配时停止操作并核对手机。不要仅凭连接失败就删除配对。

## 使用 ADB 转发

- 手机选择「ADB 转发」时，在电脑用 `adb devices` 确认目标已授权。多台设备时先向用户确认目标，在每条转发命令中用 `adb -s 序列号` 指定同一台设备。不要代替用户授权。
- 先转发手机指令中网址的端口，访问引导页，再从页内控制地址读取并转发实际控制端口。两次转发都使用同一台设备，电脑端和手机端端口号保持一致。每次都先检查 `adb forward --list`，仅复用目标设备和两端端口都匹配的转发。缺少时执行 `adb forward --no-rebind tcp:端口 tcp:端口`，有冲突就停止，不访问冲突地址或覆盖原转发。
- 下载和校验结束后，可用 `adb forward --remove tcp:下载端口` 移除本次创建的下载转发。连接期间保留控制转发。已有安装且无需更新时，只需控制转发。ADB 断线后重新检查转发，使用 `axiomcap-mcp connect 127.0.0.1:控制端口` 重连，沿用原配对。

## 选择手机

- 使用手机显示的控制地址执行 `axiomcap-mcp connect IP:端口`。下载页的 HTTP 端口不能用于配对。已配对的电脑可用 `axiomcap-mcp devices` 查看当前选择和连接状态。
- 首次配对要实时读取命令输出，看到六位码后立即展示，保持进程运行。请用户在手机显示的五分钟倒计时内核对并点「确认配对」。数字不同就拒绝。超时后再次运行同一条连接命令即可。不要代替用户确认。
- 成功后执行 `axiomcap-mcp call capabilities` 验证。换网后可用 `connect` 重连。发现失败时用新控制地址。遇到身份不匹配先与用户核对设备，保留原配对。

## 接入当前 AI 客户端

MCP 服务名为 `axiomcap-mcp`，命令为上方展开后的固定绝对路径，参数为 `["serve"]`，传输为 stdio。不要把 `~` 或环境变量原样写进配置。检查已有条目，保留其他工具和用户自定义设置。

- Codex 可先用 `codex mcp list` 检查。尚未配置时使用 `codex mcp add axiomcap-mcp -- "/absolute/path/to/axiomcap-mcp" serve`。将整个 `skills/axiomcap` 目录安装到用户的 `~/.agents/skills/axiomcap`，保留相对路径。如存在用户改动，先确认如何合并。
- 对支持 `mcpServers` 的宿主，在该对象中合并 `"axiomcap-mcp": {"command": "/absolute/path/to/axiomcap-mcp", "args": ["serve"]}`，替换示例路径。按宿主支持的位置安装 Skill。宿主不支持时保留本地说明供直接阅读。
- 可用时通过 MCP 再调用一次 `capabilities`，核对 `serverVersion` 和手机的 `apiVersion`。若需重新加载宿主，说明当前仅验证了 CLI。可先执行 `axiomcap-mcp call 操作名 'JSON'`，也可用 `call 操作名 -` 从标准输入提供 JSON。

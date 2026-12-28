# 电脑连接与更新

下文的 `axiomcap-mcp` 代表校验通过的程序绝对路径，Windows 使用 `axiomcap-mcp.exe`。从手机安装或更新时，先与手机「AI 自动配置 → 校验值」核对引导页原始字节的 SHA-256，再按页内清单校验 ZIP、程序和 Skill 文件。用当前用户专用的持久目录保存程序，保留随附许可。不要执行来源不明的同名文件。

## 选择手机

- 使用手机显示的控制地址执行 `axiomcap-mcp connect IP:端口`。下载页使用独立的 HTTP 端口，不能用于配对。已配对的电脑可用 `axiomcap-mcp devices` 查看当前选择和连接状态。
- 首次配对要让用户看到电脑输出的六位码。在命令仍运行时展示数字，请用户在两分钟内核对并在手机点「确认配对」。数字不同就拒绝，程序退出后再重试。不要代替用户确认。
- 成功后执行 `axiomcap-mcp call capabilities` 验证。手机换网后可用 `connect` 重连。若局域网发现失败，用手机显示的新控制地址。遇到身份不匹配先与用户核对设备，保留原配对。
- CLI 和 MCP 使用同一个系统账户和配置目录。已设置 `AXIOMCAP_MCP_HOME` 时保持一致。更新只替换自己管理的程序和说明，保留配对配置。正在使用的程序可以安装到新版本目录，再更新启动路径。

## 接入当前 AI 客户端

将 MCP 服务名设为 `axiomcap-mcp`，命令为程序绝对路径，参数为 `["serve"]`，传输为 stdio。由宿主按需启动。检查已有条目，同一份配置无需重复添加。保留其他工具和用户自定义设置。

- Codex 可先用 `codex mcp list` 检查。尚未配置时使用 `codex mcp add axiomcap-mcp -- "/absolute/path/to/axiomcap-mcp" serve`。将已校验的整个 `skills/axiomcap` 目录安装到用户的 `~/.agents/skills/axiomcap`，保留相对路径。如存在用户改动，先确认如何合并。
- 对支持 `mcpServers` 的宿主，在该对象中合并 `"axiomcap-mcp": {"command": "/absolute/path/to/axiomcap-mcp", "args": ["serve"]}`。按宿主支持的位置安装 Skill。宿主不支持时保留本地说明供直接阅读。
- 可用时通过 MCP 再调用一次 `capabilities`。若需重新加载宿主，说明当前仅验证了 CLI。可先执行 `axiomcap-mcp call 操作名 'JSON'`，也可用 `call 操作名 -` 从标准输入提供 JSON。Windows PowerShell 使用调用运算符 `&` 运行带引号的路径。

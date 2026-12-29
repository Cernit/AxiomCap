# 将这台手机连接到 AxiomCap

在与手机处于同一可信局域网的电脑上操作。可以直接使用用户输入的手机网址。仅从该网址的协议、IP 和端口下载清单列出的文件，不跟随重定向。引导和下载使用 HTTP，配对与后续连接使用 HTTPS。下载清单用于检查文件完整性，无法单独证明来源。

1. 根据电脑系统和处理器选择下方 `packages`。macOS Apple Silicon 用 `darwin-arm64`，Windows x86_64 用 `windows-amd64`，Linux x86_64 用 `linux-amd64`。其他平台没有预编译包。
2. 检查已有安装。macOS 和 Linux 使用 `~/.local/bin/axiomcap-mcp`，Windows 使用 `%LOCALAPPDATA%\AxiomCap\bin\axiomcap-mcp.exe`。把用户目录和环境变量展开成绝对路径，不在启动路径中写版本号。程序与 `executableSha256` 一致时直接复用，按 `skills` 只补齐缺失或变动的说明。
3. 需要安装或更新时，下载对应 ZIP，核对 `size` 和 `sha256` 后解压到用户临时目录。按清单核对程序和 `skills/axiomcap` 文件，文件不一致时停止。保留随附许可、配对文件和用户改动。阅读 `skills/axiomcap/SKILL.md` 和 `skills/axiomcap/references/setup.md`，按说明安装，运行 `--version` 核对版本。
4. 用程序的绝对路径运行 `axiomcap-mcp connect {{address}}`。有六位码时立即展示给用户，保持命令运行，让用户在手机倒计时结束前核对并确认。已配对时直接重连。
5. 为当前 AI 客户端配置 stdio MCP 和 Skill。升级后重启该宿主的 MCP 服务并刷新工具，调用 MCP `server_info` 核对 `serverVersion` 与清单版本，再用 `capabilities` 验证手机连接。若仅能运行 `axiomcap-mcp call capabilities`，说明只验证了 CLI。说明安装位置、配对和验证结果。仅请求连接时到此结束。

## 此版本的下载清单

以下 JSON 也可从同一地址的 `/manifest.json` 获取。

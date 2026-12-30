# 将这台手机连接到 AxiomCap

在可信电脑上操作。手机控制地址为 `{{address}}`。根据引导页网址选择连接方式。

- 网址为 `127.0.0.1` 时，使用 ADB。用 `adb devices` 和 `adb forward --list` 核对引导页转发对应的已授权设备，多台设备时确认目标。使用同一台设备的序列号执行 `adb -s 序列号 forward --no-rebind tcp:{{controlPort}} tcp:{{controlPort}}`，再核对转发列表。已有转发仅在设备和两端端口都匹配时直接复用。端口冲突或设备不明确时停止，不覆盖已有转发。
- 网址为局域网 IP 时，直接使用同一可信局域网，无需 ADB。

仅从手机显示的网址按原协议、IP 和端口下载清单列出的文件，不跟随重定向。引导和下载使用 HTTP，配对与后续连接使用 HTTPS。下载清单用于检查文件完整性，无法单独证明来源。

1. 根据电脑系统和处理器选择下方 `packages`。macOS Apple Silicon 用 `darwin-arm64`，Windows x86_64 用 `windows-amd64`，Linux x86_64 用 `linux-amd64`。其他平台没有预编译包。
2. 检查已有安装。macOS 和 Linux 使用 `~/.local/bin/axiomcap-mcp`，Windows 使用 `%LOCALAPPDATA%\AxiomCap\bin\axiomcap-mcp.exe`。把用户目录和环境变量展开成绝对路径，不在启动路径中写版本号。程序与 `executableSha256` 一致时直接复用，按 `skills` 只补齐缺失或变动的说明。
3. 需要安装或更新时，下载对应 ZIP，核对 `size` 和 `sha256` 后解压到用户临时目录。按清单核对程序和 `skills/axiomcap` 文件，文件不一致时停止。保留随附许可、配对文件和用户改动。阅读 `skills/axiomcap/SKILL.md` 和 `skills/axiomcap/references/setup.md`，按说明安装，运行 `--version` 核对版本。
4. 用程序的绝对路径运行 `axiomcap-mcp connect {{address}}`。有六位码时立即展示给用户，保持命令运行，让用户在手机倒计时结束前核对并确认。已配对时直接重连。
5. 为当前 AI 客户端配置 stdio MCP 和 Skill。升级后重启该宿主的 MCP 服务并刷新工具，调用 MCP `server_info` 核对 `serverVersion` 与清单版本，再用 `capabilities` 验证手机连接。若仅能运行 `axiomcap-mcp call capabilities`，说明只验证了 CLI。使用 ADB 时保留控制转发，下载完成后仅移除本次创建的下载转发。说明安装位置、配对和验证结果，并按下方「配对后指引」告知用户下一步用法。

## 配对后指引

连接验证成功后，如果用户还没指定任务，在回复中先明确告诉用户：现在可以抓取并分析手机上任意想抓的、有权调试的应用，只要说明应用名或包名以及想分析的问题即可。然后给出下面两条可直接替换使用的边抓边分析指令模板，保留占位符，不要虚构具体应用名：

- **用户操作应用**　「请只抓【你想抓的应用】的流量。开始后告诉我，我来操作它，你边抓边分析，看看哪些请求最慢或失败。」
- **AI 操作应用**　「手机已通过 ADB 连接电脑。请用 AxiomCap 只抓【你想抓的应用】的流量，开始后用 ADB 打开它并【要执行的操作】，边抓边分析，看看哪些请求最慢或失败。」

第二种方式需要电脑上的 AI 能调用 ADB，且用户明确授权操作同一台手机上的目标应用。仅请求连接时，给出指引后结束，不启动抓包、读取记录、修改设置或操作应用。

## 此版本的下载清单

以下 JSON 也可从同一地址的 `/manifest.json` 获取。

# 将这台手机连接到 AxiomCap

在能访问手机局域网的电脑上操作。「复制给 AI」只提供连接指令和网址。已有可信程序和 Skill 时可直接复用。

首次安装或更新前，从本机直接保存该网址的原始响应，不跟随重定向。计算本页原始字节的 SHA-256，与手机「AI 自动配置 → 校验值」中的值核对。若用户尚未提供该值，展示计算结果让用户在手机上比对。确认一致后再使用下方清单安装文件，校验失败就停止。

1. 根据电脑系统和处理器选择下方 `packages` 中的一项。macOS Apple Silicon 用 `darwin-arm64`，Windows x86_64 用 `windows-amd64`，Linux x86_64 用 `linux-amd64`。其他平台不提供预编译包。
2. 检查已配置的程序和 Skill。程序的 SHA-256 与 `executableSha256` 一致时直接复用，按 `skills` 只下载缺失或变动的说明。所有下载均使用本页的协议、IP、端口和清单中的 `path`，不跟随重定向。
3. 需要安装程序时先下载对应 ZIP。核对字节数 `size` 和 `sha256` 后解压到当前用户的独立目录。ZIP 已包含 `skills/axiomcap`。使用前逐一核对程序和说明文件的 SHA-256，校验失败就停止。保留用户改动和配对文件。macOS 和 Linux 如有需要仅给当前用户加执行权限。用 `--version` 核对版本。
4. 阅读 `skills/axiomcap/SKILL.md` 和 `skills/axiomcap/references/setup.md`，使用程序的绝对路径执行 `axiomcap-mcp connect {{address}}`。及时展示电脑输出的六位码，保持进程运行，由用户在手机上核对并确认。已配对时可以直接连接。
5. 为当前 AI 客户端配置 stdio MCP 和 Skill，调用 `capabilities` 验证。当前会话无法加载 MCP 时用 `axiomcap-mcp call capabilities`。说明安装位置、配对和验证结果。仅请求连接时到此结束。

## 此版本的下载清单

以下 JSON 也可从同一地址的 `/manifest.json` 获取。校验时以本页内的值为准。

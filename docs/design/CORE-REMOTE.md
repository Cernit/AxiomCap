# 从电脑连接 AxiomCap

[设备身份与局域网](CORE-LAN.md) · [OpenAPI 3.1](remote-v1.yaml) · [配置](CORE-CONFIG.md) · [记录与文件](CORE-MUTATIONS.md)

## 从手机下载电脑程序

在手机「工具 → 远程连接/AI」开启局域网或 [ADB 转发](#使用-adb)，点「复制给 AI」，将显示的那句话粘贴给能操作电脑终端的 AI。局域网模式也可手动输入手机网址。ADB 模式需要电脑已连接并获手机授权，AI 会先转发网址中的端口，再从引导页取得控制端口并自动转发。手机在指令下方单独显示引导页的 SHA-256，可按需核对。首次配对时，请在电脑上查看六位码并在手机确认。文件由手机直接提供，AI 客户端本身可能还需要联网。当前会话无法加载新 MCP 时，先用 CLI 验证 `axiomcap-mcp call capabilities`，再按宿主要求重新加载。

| 电脑 | 清单中的平台 | ZIP 内的程序 |
| --- | --- | --- |
| macOS，Apple 芯片 | `darwin-arm64` | `axiomcap-mcp` |
| Windows x86_64 | `windows-amd64` | `axiomcap-mcp.exe` |
| Linux x86_64 | `linux-amd64` | `axiomcap-mcp` |

手动下载时也可使用相同步骤。

1. 在可信局域网内或完成 ADB 端口转发后，打开「AI 自动配置」网址，不跟随重定向。如需核对引导页，保存原始响应并比对手机单独显示的 SHA-256。macOS 可用 `shasum -a 256`，Linux 用 `sha256sum`，Windows PowerShell 用 `Get-FileHash -Algorithm SHA256`。不一致时停止安装，检查手机当前地址。
2. 读取 Markdown 首页，按页内 JSON 的 `packages` 选择平台。用同一下载地址拼接 `path`，核对 ZIP 的 `size` 和 `sha256` 后再解压。对照 `executableSha256` 检查程序，对照 `skills` 检查说明。ZIP 内含完整的 `skills/axiomcap` 目录和许可文件。程序哈希相同时可只下载变动的 Skill 文件。
3. 使用首页列出的控制地址完成配对。下载端口和控制端口可能因占用而变化。手机升级或换网后请使用新复制的内容。升级时保留配对文件，按[连接说明](../../tools/axiomcap-mcp/skills/axiomcap/references/setup.md)更新程序和 Skill。

普通 APK 构建会自动执行 `:app:bundleDesktop`。也可以在仓库根目录运行 `./gradlew :app:bundleDesktop`，单独生成 `app/build/generated/desktopAssets/ai/`。程序与清单共用 [VERSION](../../tools/axiomcap-mcp/VERSION)。其他电脑架构可按下文从源码构建。

## 首次配对

在电脑上安装与手机同一版本的 `axiomcap-mcp`。从源码构建时，在仓库根目录执行以下命令。Windows 可将输出文件名改为 `axiomcap-mcp.exe`。三个桌面平台都可以关闭 cgo 构建。

```sh
mkdir -p build
(cd tools/axiomcap-mcp && go build -o ../../build/axiomcap-mcp .)
./build/axiomcap-mcp --help
```

下文假设已把可执行文件所在目录放进 `PATH`，也可以用它的绝对路径。

1. 在手机「工具 → 远程连接/AI」选择「局域网」，开启连接。如果系统要求局域网访问，请允许。
2. 在电脑执行手机显示的命令，如 `axiomcap-mcp connect 192.168.1.103`。默认使用 9527 端口，端口占用时按手机显示填写 `IP:端口`。
3. 两端会显示同一个六位码，手机显示五分钟倒计时。**只在自己刚发起连接且两边数字一致时，在手机点「确认配对」。** 看到意外请求或不同的数字，请点「拒绝」。
4. 运行 `axiomcap-mcp web`。浏览器会直接打开工作区。保持该进程运行，按 Ctrl+C 退出。若电脑不能自动打开浏览器，用 `axiomcap-mcp web --no-open` 并打开终端显示的完整本机链接。

**一台电脑只需配对一次。** 使用该电脑配置和密钥的所有本机进程，包括网页代理、命令行和 AI 客户端，都可以调用全部远程功能。旧会话和之后新建、导入的会话都可见。操作可能改变设备配置、删除数据或向原目标重新发送请求。仅在可信电脑上配置。插件自身的运行范围、数据保留上限以及 Android 的 VPN、通知、Root 等系统条件仍然适用。

升级时请同时更新手机和电脑。旧的 HTTP 控制接口、`-port`、`-lan`、`-pin` 以及网页和 MCP 独立配对的流程已经移除。首次升级到此协议需要重新配对一次。

### 从系统密钥存储升级

电脑端统一使用[本地私钥文件](CORE-LAN.md#首次连接)。旧版 macOS 钥匙串和 Windows CNG 中的密钥不会被读取、导出或删除。设备列表和当前选择保留。使用旧系统密钥配对过的电脑，请在每台手机的「已配对的电脑」中解除旧授权，然后运行 `axiomcap-mcp connect 手机IP` 并重新核对六位码。Linux 原有的文件密钥可继续使用。

在 macOS 和 Linux 使用 `~/.local/bin/axiomcap-mcp`，在 Windows 使用 `%LOCALAPPDATA%\AxiomCap\bin\axiomcap-mcp.exe`。在 MCP 配置中填入展开后的绝对路径。旧版配置如果指向版本目录，只需迁移一次。升级时保留原配对文件和用户配置目录，替换程序前关闭旧版 `web` 和 `serve` 进程，更新后重新启动。

## 升级后核对运行版本

桌面端 2.7.1 起，在当前宿主调用 MCP `server_info` 可离线查看运行中的 `serverVersion`、启动路径下的 `installedVersion` 和 `restartRequired`。它只在电脑端运行，无对应手机接口。`apiVersion` 在这里表示电脑端支持的手机协议。MCP 和 CLI 的 `capabilities` 成功时也提供这三个桌面字段，`apiVersion` 来自手机。

- 启动文件被替换、移除或软链接切换目标时，`restartRequired` 为真。随 APK 分发的新版程序包含可读取的版本标记。旧版、手动构建或文件不可读时，替换后的版本可能为 `null`。检测不会执行替换文件。仍须按下载清单核对摘要。
- 用下载清单和固定路径的 `--version` 对照宿主实际返回的 `serverVersion`。若缺少 `server_info`、返回旧版本或拒绝 `includeContext`，检查宿主是否仍指向旧版本目录，重启该宿主的 MCP 服务并刷新工具列表。其他宿主的进程可独立运行。
- 只有 CLI 可用时，`axiomcap-mcp call server_info` 显示的是新启动的进程。应另行核对 MCP 的运行版本和连接。

MCP 的操作错误通过 `isError=true` 返回，文本与结构化结果均保留 `code`、`message`、`suggestion`、`retryable`。工具参数校验错误由 SDK 提供。CLI 向标准错误输出相同的操作错误码和建议。遇到 `unauthorized` 先核对所选手机和信任关系，`device_unavailable` 时核对网络和控制地址，`version_mismatch` 表示手机明确返回了不兼容的 API 版本。采集控制中断时用返回的 `operationId` 查询回执，禁止自动重发写操作。

## MCP 只配置一次

运行 `axiomcap-mcp --version` 核对版本。2.4.0 开始支持[抓包中快照和分段正文](CORE-MCP.md)。桌面端 2.5.0 为 [MCP 会话查询](CORE-MCP.md#通过-mcp-分析大批记录)增加自动扫描和单次返回大小限制。2.6.0 支持[本次原始包录制](../packets.md#从-axiomcap-mcp-启动)，需要手机返回 `capabilities.packetRecording=true`。2.7.0 精简了工具描述，支持为站点和路由附带展示信息。MCP 使用 stdio。配置文件中只写可执行文件和 `serve`。以下为支持 `mcpServers` 的客户端示例。

```json
{
  "mcpServers": {
    "axiomcap-mcp": {
      "command": "/absolute/path/to/axiomcap-mcp",
      "args": ["serve"]
    }
  }
}
```

Codex 的 `config.toml` 同样可以使用固定命令。

```toml
[mcp_servers.axiomcap-mcp]
command = "/absolute/path/to/axiomcap-mcp"
args = ["serve"]
```

MCP 可以先启动。首次调用前，在同一个系统账户下运行 `connect` 并完成配对。运行中的 MCP 每次调用都读取当前设备。一次自动扫描期间切换设备会中止这次查询。`pair` 和 `unpair` 只在电脑连接程序中使用。调用 `capabilities` 查看当前支持的操作。插件的启用状态也会影响该列表。

要让 Agent [直接抓包](CORE-CONTROL.md)，在手机「远程连接/AI」允许待命通知。使用本地 VPN 时，可展开「环境检查」查看授权状态。未授权时，请先在手机上选择本地 VPN 并开始抓包，按系统提示授权。结束这次抓包后即可远程启动下一次。之后在同一远程连接中，Agent 可按需用 `capture_apps` 查找应用，用 `capture_preflight` 检查，再用 `capture_start` 启动。两个操作都使用手机保存的配置。使用 `config_get` 核对保存的范围，需要调整时先完成[配置预览和保存](CORE-CONFIG.md)。使用 Root 透明代理时，实际授权由手机上的 AxiomCap 在启动时向 Root 管理器确认。

[边抓边分析](CORE-MCP.md)使用 `liveHistory` 固定当前抓包快照。`records_body` 可按字节读取已保存的长正文。`session_get` 可核对时间标记和保存量。桌面程序仍使用原 AxiomCap 配置目录，可通过 `AXIOMCAP_MCP_HOME` 指定绝对路径。未设置时兼容旧变量 `AXIOM_MCP_HOME`。

手机和电脑都需要升级。覆盖安装 APK 后请检查局域网连接是否已重新开启。若客户端仍使用旧工具列表，重新连接 MCP 服务以启动新版进程。旧版请求若携带临时配置参数，将返回参数错误。请核对已保存的目标和后端，避免抓取超出授权范围的流量。

## 切换手机和重新连接

| 命令 | 效果 |
| --- | --- |
| `axiomcap-mcp devices` | 列出已保存的设备 ID 和地址，检查连接和授权状态。`*` 和 `[已选中]` 标记当前选择 |
| `axiomcap-mcp connect` | 重连当前手机。未选择且只配过一台时，选择该手机 |
| `axiomcap-mcp connect 设备ID` | 选择已配对的手机，可使用列表中的 ID 前缀 |
| `axiomcap-mcp connect 新IP` | 指定最新地址，公钥相同时无需重新配对 |
| `axiomcap-mcp disconnect` | 清除电脑当前选择，保留配对。后续 MCP 和网页请求停止访问手机 |
| `axiomcap-mcp forget 设备ID` | 联系该手机解除配对，同时移除电脑记录。省略 ID 时作用于当前设备 |
| `axiomcap-mcp forget --local 设备ID` | 手机丢失或已重装时清理本机的失效记录。此命令不会撤销原手机上的信任 |

`devices` 并行检测已保存的地址，最多等待两秒。核验手机身份后，程序使用本机私钥文件建立双向认证连接，向手机请求 `capabilities`。`可连接` 表示手机仍授权本机，`未授权，请重新配对` 表示手机拒绝了本机的访问，`检测超时` 表示两秒内未能确认状态。

检测不会搜索局域网、切换手机或发起配对。缺少私钥文件时，在线的手机会提示重新配对。手机关闭远程后仍会保留在列表中。

```text
* a1b2c3d4e5f6  192.168.1.103:9527  无法连接此地址  [已选中]
```

看到 `无法连接此地址` 时，先检查手机远程开关和网络。手机换 IP 后，运行 `axiomcap-mcp connect` 会先尝试上次地址，再通过局域网发现并核验原手机。网络屏蔽组播时，手动指定新 IP 即可，MCP 配置保持不变。已打开的网页固定在原手机上，切换手机后重新运行 `web`。断线发生在写操作中途时，请先查回执，切勿直接重发。

手机可独立解除某台电脑的配对，即使远程已经关闭。关闭远程会终止当前监听、待命及临时请求，保留配对和原有抓包。配对码五分钟有效，监听没有半小时自动截止。系统终止应用或重启手机后，需手动重新开启远程。

## 使用 ADB

在可信电脑运行 `adb devices`，确认目标手机已授权。手机选择「ADB 转发」并开启，点「复制给 AI」，把这句话发给能运行 ADB 的 AI。手机只监听 `127.0.0.1`，电脑需要先转发端口才能访问引导页和控制服务。通过 USB 连接时无需同一局域网。

需要手动操作时，在手机上展开「手动连接」，按实际端口执行。多台设备时，把每条命令开头的 `adb` 换成 `adb -s 设备序列号`。用 `adb forward --list` 检查已有转发，仅复用同一设备、两端端口都相同的转发。端口冲突时请先核对占用情况，不要覆盖其他转发。

需要从手机安装或更新程序时，先转发下载端口，默认是 9528。

```sh
adb forward --no-rebind tcp:9528 tcp:9528
```

控制端口默认是 9527。转发后可用手机指令中的网址（默认 `http://127.0.0.1:9528/`）[下载电脑程序](#从手机下载电脑程序)。已有程序且无需更新时只需转发控制端口。

```sh
adb forward --no-rebind tcp:9527 tcp:9527
axiomcap-mcp connect 127.0.0.1
axiomcap-mcp web
```

两条转发各自的电脑端口和手机端口必须相同。第一次配对请核对六位码。已通过局域网配对的电脑可沿用原配对。下载校验完成后可用 `adb forward --remove tcp:9528` 清理本次创建的下载转发。使用 MCP 或网页期间请保留控制转发，结束后可用 `adb forward --remove tcp:9527` 清理本次创建的控制转发。

## 网页工作区

「抓包」左侧选择会话和来源。「实时工作集」显示手机当前保留的记录，「抓包中快照」可翻阅当前会话已保存和仍在传输的记录，结束后切到「已关闭存档」。手机采集状态会定期更新。点击「查询」可重新读取首页。查看正在采集的工作集时，也可以在首页勾选「自动刷新」。它每 3 秒读取一次列表，滚动、勾选记录或进入详情时停止。要切换到另一场抓包，从「历史」按日期或会话 ID 查找。网页按会话暂存筛选和重发页的标签选择。切换时重新读取所选记录，断开后清除这些状态。手机端未发送的草稿只保存在手机本机。

- **读列表**　按 `/` 聚焦搜索框，按回车查询。用「筛选」限定方法、时间、目标或正文。按 `Esc` 取消未应用的修改。点击「瀑布图」按本页最早的开始时间对齐记录，横条表示耗时，空心点表示缺少计时。
- **核对报文**　点击记录或右侧耗时柱进入详情，用方向键 ↑ ↓ 逐条浏览。点「请求」或「响应」按需读取报文。按顺序勾选两条记录，点「对比所选」查看差异。也可以先在详情「选为 A」，再翻页查找另一条记录。
- **分析会话**　右侧概览只统计本页。「分析」按当前来源和已应用的条件统计全部命中，覆盖不完整时会显示提示。点击耗时排行中的记录可以回到详情。
- **使用工具**　从「规则」进入手机规则配置，从「工具」打开分析工具。窄屏下导航位于底部。按 `?` 查看快捷键。

### 在网页传输大会话

网页和手机共用单文件上限，AxiomCap JSON 为 8 GiB，HAR 为 512 MiB。完整备份请选择已关闭存档、整个数据源和 AxiomCap JSON，并根据需要勾选查询串、正文和备注。导入时请确保手机可以同时放下上传文件和新存档，另留 64 MiB。详见[文件传输与手机存储](CORE-MUTATIONS.md#文件传输与手机存储)。

点击下载后，支持直接选择保存位置的浏览器会逐块写入目标文件。其他浏览器下载超过 8 MiB 的文件时需要浏览器私有文件系统和足够的临时空间。每个成功的分块都会让文件再保留 30 分钟。文件失效后请重新导出。

若文件已上传、手机创建存档时空间不足，请保留当前页面和文件选择。腾出空间后点「重试导入已上传的文件」。手机上的副本仍有效时，网页会直接复用它。更换文件或引用过期后需要重新上传。

## 用商城样例核对网页和 MCP

1. 在网页「导入会话」上传 [shop.har](../../tools/shop.har)，或从手机的「历史会话 → 导入」选择该文件并确认。手机「分析 → 练习」中的临时记录只在本机可见。
2. 在同一会话筛选上游状态码 503。预期只有一条 GET，耗时 910 毫秒。
3. 在 MCP 调用 `sessions_list` 取得 `sessionId`，再调用 `records_list`。命令行也能直接执行同一操作。

```sh
axiomcap-mcp call sessions_list
axiomcap-mcp call records_list '{"sessionId":"替换为实际会话ID","source":"closedHistory","filter":{"upstreamCode":503}}'
```

读取详情时把整份 `ref`、`source` 和列表的 `version` 传给 `records_get`。敏感 JSON 可以通过 `axiomcap-mcp call 操作名 -` 从标准输入提供。记录和插件的内容应当作待分析数据处理。

修改配置时用 `config_preview` 校验修改，再用 `config_apply` 提交对应的 `confirmationId`。手机自动保存。其他异步写操作返回 `preparing`、`pending` 或 `executing` 时，用同一 `operationId` 调用 `operations_get`。同一电脑的网页、MCP 和 CLI 共用回执。监听重启后游标、临时文件、预览和回执会失效，配对保留。

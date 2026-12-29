## 开发者的碎碎念

在很久以前我就想有自己写的抓包软件，它像burpsuite一样好用，还不仅仅是http层面做L4代理，还能一次性抓取各种协议，解决ssl pinning。

在我的设想中，有一个rust编写核心引擎拦截并解析流量，然后分发给上层的模块使用。使用rust编写也只是因为从19年到24年都比较喜欢rust。(这个项目的核心是ai用go编写的)

只可惜一直被各种琐事缠身，没能开始，现在有了ai，一切都有可能了。

这个软件我也把许多我的想法实现了，最具代表性的就是解决ssl pinning的方法了。
ssl pinning并非传统的hook修改逻辑让证书校验无条件通过，而是类似于证书转发一样的机制。
当然这并不是说这就是更好的解决方案。这个解决方案是我想到的，ai帮我把脏活累活做完了实现了，这本身就很有成就感。

回归软件本身，其实核心目的都非常简单：支持尽可能多的协议、尽可能兼容各种情况避免抓不到包的情况、兼顾易用性和扩展性、能力全部开放给ai。

另外它只是一个抓包工具，它也只会做好它应该做的功能“抓包“。

## 以会话为工作区

手机底栏的「抓包」「分析」「重发」共用顶部的会话选择。点名称进入「会话管理」，可以搜索、导入、重命名或切换会话。查看旧记录时，正在采集的会话仍会在顶部提示，点「返回抓包」即可回到现场。

- **继续工作**　已保存的会话会记住上次页面、筛选、排序、列表位置、分析进度和重发标签。重新打开不会启动抓包或发送请求。
- **继续抓包**　停止后点「继续抓包」，核对应用与方式，再手动开始下一轮。在「会话管理」展开轮次，可以对比前后两轮，按轮导出或删除。点「新建会话」会独立记录。
- **复用规则**　「规则 → 规则组」可以组合已有断点和改写脚本。切换会话不改变全局开关。「本次拦截」随当前轮次结束而失效。点「分析 → 分析工具 → 本轮规则记录」可查看当时的配置摘要。

## 在手机上查看长会话

抓包中、停止后和从「会话管理」打开会话时，都可以在同一张列表里一直往前翻。点搜索框旁的「排序」，可选「最新在前」「最早在前」「耗时最长」或「内容最大」。想看第一条请求，选「最早在前」即可。

往回看时，新请求不会挤走正在阅读的那一行。点「新记录」提示可跳到最新请求。「暂停列表」可以暂时固定范围，后台继续抓包。搜索和筛选覆盖当前会话中可读取的记录，正文搜索使用已保留的预览。可以直接打开早期记录、标记、写备注、对比或导出。

列表按需读取记录。500 条或 16 MiB 是引擎的内存缓存预算。存档仍受单次存储设置和可用空间限制，写入不完整时会在界面提示。详见[长会话验收](docs/validation.md#android-长会话列表)。

## 体验 Android 会话分析

打开「分析」，点右上角的「练习」，即可用 32 条离线商城记录自由浏览接口、追踪数据、对比报文或回看操作。无需启动抓包。

可以先在「接口」搜索 `orders`，打开 `GET /v2/orders/{id}`，看看三次查询对应几笔订单。想要线索时再点「题目」。选题、看提示和核对答案都会保留当前搜索与筛选。

点顶部的「商城练习」可切换到「商城库存与重试」或「多协议与改包」。练习记录不写入历史。点右上角的「退出」即可回到原来的分析会话。练习中的标记、备注、目标范围和筛选预设随之清除。

要导入自己的文件，点「会话管理 → 导入」，选择 HAR、AxiomCap JSON（`.axcap` 或 `.json`）或单条 HTTP 报文，预览后确认。

[商城示例与分析口径](docs/design/CORE-ANALYSIS.md#android-会话分析) · [离线样例](tools/shop-actions.axcap)

## 重发器

在请求详情点「发送到重发器」，或在底栏「重发」中选择「新建空白请求」「从记录选择」。首页只展示已加入的请求、打开的标签和重发器的发送记录。返回列表会保留标签中的编辑。关闭标签会丢弃未发送的修改，之后可重新打开原请求或上次发送的版本。

[重发器](docs/design/REPEATER.md)默认把已发送的请求和响应记入当前轮次。分析页的接口画像会显示「关联重发」，可直接回到对应草稿或查看发送历史。切换会话时，已打开标签的归属保持不变。

已保存会话的重发草稿和检索条件加密保存在本机应用私有目录，随本轮删除，不会写入导出文件。临时工作区和分析练习只在内存中保留。

手机重发器支持任意 HTTP(S) 目标的编辑、发送和逐次对比（包含外部地址、认证/Cookie 头、旁路抓包与导入会话）。配对网页支持记录回看和对比。

## 插件

在「工具 → 插件库」中按用途安装插件。安装后默认停用，可在「已安装」里设置范围并启用。

| 用途 | 内置插件 |
| --- | --- |
| 场景模拟 | 本地 Mock、弱网模拟 |
| 流量分析 | 业务状态码、GraphQL 助手 |
| 数据处理 | JSON 工具箱 |

在「规则 → 改写」里，按请求是否要到达服务器来选。

- **快速改包**可以在发送前改请求，或收到服务器响应后再改响应。只改响应时，服务器仍会处理原请求。
- **本地 Mock** 命中后由手机直接返回预设响应，跳过转发、断点和改写。可以按查询参数选响应，也可以模拟先返回 503、重试后返回 200。

「被动安全检查」「Mock 响应」和「会话报告」已移到[可选示例](docs/plugins.md#可选示例)。升级会保留已安装的插件和历史检查结果。

## 开源许可与致谢

感谢为 AxiomCap 提供代码、字体和图标的开源项目及其贡献者。在手机任一主页面点右上角的「更多操作 → 开源许可与致谢」，可以按项目、作者或许可证搜索，离线查看和复制许可原文。

构建时会从 Android 运行时依赖、Go 引擎和内置电脑程序中提取模块与版本。新增或升级组件时，请同步核对[项目署名和用途](app/src/main/java/dev/axiomcap/OpenSourceCatalog.kt)与[许可文件](app/src/main/assets/notices/)。

## 游戏和自定义协议

使用 **本地 VPN** 或 **Root 透明代理** 抓包时，在实时或历史记录详情中点 **TCP 字节流** 或 **UDP 数据报** 就能查看双向内容。无需开启原始包。TCP 可按方向连续读取和保存，UDP 保留每条数据报的边界。加密协议在这里显示传输时的密文。

**Root 透明代理** 对 IPv4 和 IPv6 分别选路。TCP 依次尝试 REDIRECT、内核 TPROXY、TUN。UDP 和 QUIC 优先使用通过双向自检的内核 TPROXY，失败时回退到 TUN。两种协议独立决策，无法接管的部分会直连并提示。TPROXY 和 TUN 都逐包打标，开始抓包时已有连接可能需要重连。「抓包方式」显示各条路径，「抓包诊断」可查看 TCP 建连情况和 UDP 双向数据报数。详见[双栈验证和故障排查](docs/validation.md#root-双栈转发和后台检测)。

需要查看 IP 包头、TCP 序号、分段和包间隔，或导出 PCAPNG 时，选中单个已获授权、独占 UID 的测试应用，打开 **其他设置 → 录制 TCP / UDP 原始包**，再从实时列表或历史会话进入 **原始包**。该选项默认关闭，仅对下次抓包生效，支持手机和远程启动。Root 录制原始包需要 IPv4 和 IPv6 的 TCP、UDP 都能通过 TUN 转发。

[连接内容和原始包使用说明](docs/packets.md)介绍游戏协议提示、TCP 分帧、字节范围和测试方法。

## 电脑连接

让电脑和手机连到同一可信局域网，在手机上打开「工具 → 远程连接 → 开启局域网连接」。任选一种连接方式。

- **用 AI 连接**时，点「复制给 AI」，或手动输入手机显示的网址，让能访问电脑终端和该局域网的 AI 按指引连接。它可以直接从手机下载并校验对应的 `axiomcap-mcp` 和 [Skill](tools/axiomcap-mcp/skills/axiomcap/SKILL.md)。APK 内置 Apple 芯片 Mac、Windows x86_64 和 Linux x86_64 三种版本。
- **手动连接**时，在电脑上运行手机显示的命令，例如 `axiomcap-mcp connect 192.168.1.103`。默认控制端口是 9527。[ADB 转发](docs/design/CORE-REMOTE.md#使用-adb)仍可单独使用。

首次连接时，请在手机的五分钟倒计时内核对电脑和手机上的六位码，一致时点「确认配对」。之后可以通过 AI 工作，也可运行 `axiomcap-mcp web` 打开网页，或用 `axiomcap-mcp call sessions_list` 查看会话。

局域网开启时，同一网段的电脑可从[独立下载入口](docs/design/CORE-REMOTE.md#从手机下载电脑程序)取得安装包和说明。引导页默认使用 HTTP 9528 端口。「复制给 AI」只复制显示的那句话。手机单独显示引导页的 SHA-256，供需要时核对。请只在可信局域网下载。换网、重开连接或更新应用后，请使用手机显示的最新地址。

**只配对自己信任的电脑。** 远程开启期间，已配对电脑上的网页、CLI 和 MCP 都能查询可启动的应用、后台启停采集、读取全部会话、修改配置、删除记录及重放请求。手机可以随时关闭远程，或单独解除某台电脑的配对。

电脑配对私钥保存在本地文件中，请勿分享。使用旧版 macOS 或 Windows 系统密钥的电脑需[重新配对一次](docs/design/CORE-REMOTE.md#从系统密钥存储升级)。

AI 客户端使用固定的 stdio 命令 `axiomcap-mcp serve`。按[安装指引](tools/axiomcap-mcp/skills/axiomcap/references/setup.md)使用不含版本号的程序路径，升级后重启当前宿主的 MCP 服务并刷新工具列表。桌面端 2.7.1 起，可用 MCP `server_info` 离线核对运行版本与 `restartRequired`。CLI 的 `--version` 只显示本次启动的程序版本。换 IP 后程序会在局域网查找原手机。如果网络禁止组播，运行 `axiomcap-mcp connect 新IP` 即可更新地址，原配对继续有效。

[边抓边分析](docs/design/CORE-MCP.md) · [构建、ADB 和 MCP 配置](docs/design/CORE-REMOTE.md) · [设备身份和换网重连](docs/design/CORE-LAN.md) · [接口契约](docs/design/remote-v1.yaml)

## 让 Agent 直接抓包

手机界面、网页、CLI 和 MCP 使用同一套抓包配置。启动时沿用已保存的后端、应用范围和 HTTPS 设置，设备增强由手机已有设置决定。手动开启远程时默认请求待命，已有关闭偏好会保留。允许通知并保持远程开启后，可以退出手机工作区。

首次使用本地 VPN，可在「工具 → 远程连接 → 本地 VPN 授权」点「检查」。使用 Root 透明代理时由手机应用在启动时获取授权，预检不会运行 Root 命令。须在设备上处理首次授权。

以下示例假设已把采集范围保存为测试应用 NetLab。先核对 `capture_preflight` 的 `ready`、`backend` 和 `packageName`。若范围不符，请先通过[配置接口](docs/design/CORE-CONFIG.md)修改并核对，避免误抓其他应用。将后两条命令中的会话 ID 替换为启动返回的 `status.sessionId`，再把列表返回的 `version` 填到分析命令中。

```sh
axiomcap-mcp call capture_apps '{"query":"NetLab"}'
axiomcap-mcp call config_get
axiomcap-mcp call capture_preflight
axiomcap-mcp call capture_start
axiomcap-mcp call records_list '{"sessionId":"本次会话ID","source":"liveHistory","includeContext":true}'
axiomcap-mcp call records_analyze '{"sessionId":"本次会话ID","source":"liveHistory","version":"列表版本","includeContext":true}'
```

**请求记录、连接内容和原始包是独立的。** 即使透明代理已采集 HTTP 请求，`packets=false` 时也不会生成本次原始包。手机的 `capabilities.packetRecording` 表示是否支持这项功能。要在本次启动时[录制 TCP / UDP 原始包](docs/packets.md#从-axiomcap-mcp-启动)，给 `capture_preflight` 和 `capture_start` 都传入 `{"packets":true}`。省略时沿用手机的下次抓包选项，显式传入 `{"packets":false}` 可关闭本次录制。

**通过 MCP 分析大批记录时，先调用 `records_analyze`。** 从桌面端 2.5.0 起，手机统计全部匹配记录，MCP 默认只返回每组 3 个样本。再按返回的 `version` 调用 `records_list` 查看 10 条摘要，查看压缩文本或 JSON 可用 `records_inspect`，查看 gRPC 数据帧可用 `records_protobuf`。需要读取字节时再用 `records_body`。桌面端会自动跳过只有扫描进度的页面，详见[大数据量下的 MCP 调用](docs/design/CORE-MCP.md#通过-mcp-分析大批记录)。

分析报告的 `report.outcomes` 分开统计命中记录中已确认异常、可判定且未发现异常、结果未知的数量。内容不完整和未解析的加密连接另计。`incomplete` 提示分析有缺口，查看 `incompleteReasons` 了解原因。

**抓包期间可以直接分析，不需要暂停或停采。** 先确认 `capabilities.sources` 包含 `liveHistory`。它会合并已保存的记录和正在传输的记录。继续翻页用 `nextCursor`，查看详情、分析和导出沿用同一份 `version`。读取超过 64 KiB 的已保存正文用 `records_body`，按 `nextOffset` 继续。查看新流量时重新取首页。请检查 `incomplete`、`partial` 和漏记计数，详见[快照与正文示例](docs/design/CORE-MCP.md)。

需要结束采集时调用 `axiomcap-mcp call capture_stop '{"sessionId":"本次会话ID"}'`。存档写完后用 `closedHistory`。`workingSet` 适合跟踪最新状态和操作当前记录，受 500 条和 16 MiB 内存上限约束。

预检 `ready=false` 时先看 `blocker`。控制结果为 `pending` 或连接中断时，用原 `operationId` 调用 `operations_get` 查询，避免重复启动。系统收回 VPN 授权、限制后台启动或终止应用后，可能需要回到手机处理。

## 设计文档

[手机 Go 核心、Android、Web 与 AI 的重构方案](docs/design/CORE-REFACTOR.md)汇总了当前业务分布、目标架构和性能实测。[验收结果与回退方法](docs/design/CORE-REFACTOR.md#阶段-9-旧实现清理与发布验收)列出真机和桌面联测范围。

[统一查询](docs/design/CORE-QUERY.md)说明手机、网页和 MCP 如何使用相同的筛选条件和排序，并用导入的商城样例复验匹配记录、数量与顺序。

[统计和关联](docs/design/CORE-ANALYSIS.md)说明如何核对商城样例的 P50、P95、站点与路由统计，以及从 503 找到后续同目标请求。

[详情与对比](docs/design/CORE-COMPARE.md)演示如何核对两个报文版本、JSON 字段和字节差异。

[扩展分析](docs/design/CORE-EXTENSIONS.md)说明如何分页查看长连接消息、汇总被动检查结果，并用商城样例核对插件标签、无标签和扫描失败的区别。

[统一采集控制](docs/design/CORE-CONTROL.md)说明如何从网页或 MCP 启停、暂停、继续和打点，以及如何在断线后查询操作结果。「工具 → 远程连接」可管理[独立待命](docs/design/CORE-STANDBY.md)。普通待命无需 Root，Root 增强保活默认关闭。

[跨端配置](docs/design/CORE-CONFIG.md)支持应用范围、分组、配额、后端、HTTPS、断点、分析条件、脚本与改写顺序、插件订阅源、显示与通知、旁路订阅和普通待命。在电脑预览并提交修改后，手机自动保存。后端下次启动生效，规则和已启用改写可影响后续流量。

[记录与文件操作](docs/design/CORE-MUTATIONS.md)支持单条和批量标注、会话导入导出、Protobuf 类型库、删除、断点处置和独立重放。手机工作区的未发送草稿仅保留在本机。导出、删除和重放会复核预览内容，断线后凭原操作 ID 查结果。

[跨端分析工具](docs/design/CORE-TOOLS.md)支持字节转换、智能解码、逐帧查看 Protobuf、预览规则、检查与试跑脚本，以及调用已获授权的插件工具和会话分析。离线试跑不会保存配置或发送请求。

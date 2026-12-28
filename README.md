## 开发者的碎碎念

在很久以前我就想有自己写的抓包软件，它像burpsuite一样好用，还不仅仅是http层面做L4代理，还能一次性抓取各种协议，解决ssl pinning。

在我的设想中，有一个rust编写核心引擎拦截并解析流量，然后分发给上层的模块使用。使用rust编写也只是因为从19年到24年都比较喜欢rust。(这个项目的核心是ai用go编写的)

只可惜一直被各种琐事缠身，没能开始，现在有了ai，一切都有可能了。

这个软件我也把许多我的想法实现了，最具代表性的就是解决ssl pinning的方法了。
ssl pinning并非传统的hook修改逻辑让证书校验无条件通过，而是类似于证书转发一样的机制。
当然这并不是说这就是更好的解决方案。这个解决方案是我想到的，ai帮我把脏活累活做完了实现了，这本身就很有成就感。

回归软件本身，其实核心目的都非常简单：支持尽可能多的协议、尽可能兼容各种情况避免抓不到包的情况、兼顾易用性和扩展性、能力全部开放给ai。

另外它只是一个抓包工具，它也只会做好它应该做的功能“抓包“。

## 在手机上查看长会话

抓包中、停止后和从「历史」打开会话时，都可以在同一张列表里一直往前翻。点搜索框旁的「排序」，可选「最新在前」「最早在前」「耗时最长」或「内容最大」。想看第一条请求，选「最早在前」即可。

往回看时，新请求不会挤走正在阅读的那一行。点「新记录」提示可跳到最新请求。「暂停列表」可以暂时固定范围，后台继续抓包。搜索和筛选覆盖当前会话中可读取的记录，正文搜索使用已保留的预览。可以直接打开早期记录、标记、写备注、对比或导出。

列表按需读取记录。500 条或 16 MiB 是引擎的内存缓存预算。存档仍受单次存储设置和可用空间限制，写入不完整时会在界面提示。详见[长会话验收](docs/validation.md#android-长会话列表)。

## 体验 Android 会话分析

打开「分析」，点右上角的「练习」，即可用 32 条离线商城记录自由浏览接口、追踪数据、对比报文或回看操作。无需启动抓包。

可以先在「接口」搜索 `orders`，打开 `GET /v2/orders/{id}`，看看三次查询对应几笔订单。想要线索时再点「题目」。选题、看提示和核对答案都会保留当前搜索与筛选。

点顶部的「商城练习」可切换到「商城库存与重试」或「多协议与改包」。练习记录不写入历史。点右上角的「退出」即可回到原来的分析会话。练习中的标记、备注、目标范围和筛选预设随之清除。

要导入自己的文件，点「历史 → 导入」，选择 HAR、AxiomCap JSON（`.axcap` 或 `.json`）或单条 HTTP 报文，预览后确认。

[商城示例与分析口径](docs/design/CORE-ANALYSIS.md#android-会话分析) · [离线样例](tools/shop-actions.axcap)

## 重发器

在请求详情点「发送到重发器」，或在底栏「重发」中选择「新建空白请求」「从记录选择」。首页只展示已加入的请求、打开的标签和重发器的发送记录。返回列表会保留标签中的编辑。关闭标签会丢弃未发送的修改，之后可重新打开原请求或上次发送的版本。

[重发器](docs/design/REPEATER.md)默认把已发送的请求和响应记入当前会话。在「历史」点开会话后，点右上角的重发图标，或返回后点底栏「重发」，都能看到该会话的原请求和发送历史。点选记录时才打开标签。已移出内存的记录可从存档载入并继续编辑发送，未发送的修改不会写入存档。

点工作区名称可切换到「临时工作区」，内容只保留在内存里。手机重发器支持任意 HTTP(S) 目标的编辑、发送和逐次对比（包含外部地址、认证/Cookie 头、旁路抓包与导入会话）。配对网页支持记录回看和对比。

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

构建时会从 Android 运行时依赖和 Go 引擎中提取模块与版本。新增或升级组件时，请同步核对[项目署名和用途](app/src/main/java/dev/axiomcap/OpenSourceCatalog.kt)与[许可文件](app/src/main/assets/notices/)。

## 游戏和自定义协议

在手机选择 **本地 VPN** 和单个已获授权、独占 UID 的测试应用，打开 **其他设置 → 录制 TCP / UDP 原始包**。该选项默认关闭，仅对下次抓包生效，支持手机和远程启动。点实时列表或历史会话中的 **原始包**，按连接查看双向时间线、包速率、包长与间隔，或导出 PCAPNG。

[原始包使用说明](docs/packets.md)介绍游戏协议提示、TCP 分帧、字节范围和测试方法。

## 电脑连接

1. 手机上打开「工具 → 远程连接 → 开启局域网连接」。让电脑和手机连到同一可信局域网。
2. 在电脑上运行手机显示的命令，例如 `axiomcap-mcp connect 192.168.1.103`。默认端口是 9527。
3. 核对电脑和手机上的六位码，一致时在手机点「确认配对」。运行 `axiomcap-mcp web` 打开网页，或用 `axiomcap-mcp call sessions_list` 查看会话。

**只配对自己信任的电脑。** 远程开启期间，已配对电脑上的网页、CLI 和 MCP 都能查询可启动的应用、后台启停采集、读取全部会话、修改配置、删除记录及重放请求。手机可以随时关闭远程，或单独解除某台电脑的配对。

电脑配对私钥保存在本地文件中，请勿分享。使用旧版 macOS 或 Windows 系统密钥的电脑需[重新配对一次](docs/design/CORE-REMOTE.md#从系统密钥存储升级)。

AI 客户端使用固定的 stdio 命令 `axiomcap-mcp serve`。换 IP 后程序会在局域网查找原手机。如果网络禁止组播，运行 `axiomcap-mcp connect 新IP` 即可更新地址，原配对继续有效。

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
axiomcap-mcp call records_analyze '{"sessionId":"本次会话ID","source":"liveHistory","version":"列表版本"}'
```

要在本次启动时[录制 TCP / UDP 原始包](docs/packets.md#从-axiomcap-mcp-启动)，给 `capture_preflight` 和 `capture_start` 都传入 `{"packets":true}`。省略时沿用手机的下次抓包选项，显式传入 `{"packets":false}` 可关闭本次录制。

**通过 MCP 分析大批记录时，先调用 `records_analyze`。** 从桌面端 2.5.0 起，手机统计全部匹配记录，MCP 默认只返回每组 3 个样本。再按返回的 `version` 调用 `records_list` 查看 10 条摘要，选中记录后用 `records_body` 读取需要的字节。桌面端会自动跳过只有扫描进度的页面，详见[大数据量下的 MCP 调用](docs/design/CORE-MCP.md#通过-mcp-分析大批记录)。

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

[跨端配置](docs/design/CORE-CONFIG.md)支持应用范围、分组、配额、后端、HTTPS、规则、分析条件、脚本与改写顺序、插件订阅源、显示与通知、旁路订阅、日常防护目标和普通待命。在电脑预览并提交修改后，手机自动保存。后端下次启动生效，规则和已启用改写可影响后续流量。

[记录与文件操作](docs/design/CORE-MUTATIONS.md)支持单条和批量标注、会话导入导出、Protobuf 类型库、删除、断点处置和独立重放。未发送的编辑只保留在本机当前编辑器或标签中。导出、删除和重放会复核预览内容，断线后凭原操作 ID 查结果。

[跨端分析工具](docs/design/CORE-TOOLS.md)支持字节转换、智能解码、逐帧查看 Protobuf、预览规则、检查与试跑脚本，以及调用已获授权的插件工具和会话分析。离线试跑不会保存配置或发送请求。

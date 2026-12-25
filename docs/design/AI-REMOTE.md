# 手机远程接入与 AI 接口提案

> 本文保留原方案和分阶段验证记录。当前版本使用[一次配对](CORE-REMOTE.md)和[双向 TLS](CORE-LAN.md)，旧版独立授权、长 PIN 和 30 分钟到期步骤已失效。

[重构总方案](CORE-REFACTOR.md) · [Kotlin 职责清单](KOTLIN-INVENTORY.md) · [性能与模块边界](CORE-PERFORMANCE.md) · [验证记录与验收矩阵](CORE-VALIDATION.md)

**状态**　2026-12-25，设计基线 `b5b8bbe`。以下是目标设计。选型时的临时实验程序已移除。现有 [ADB 测试连接](CORE-REMOTE.md)按 [OpenAPI 契约](remote-v1.yaml)提供配对、受限读取和单独授权的采集控制。阶段 2 已接入[查询与匹配授权](CORE-QUERY.md)、[统计与关联](CORE-ANALYSIS.md)、[报文详情与对比](CORE-COMPARE.md)。阶段 3 已接入[采集控制与操作查询](CORE-CONTROL.md)。阶段 3.1 已接入[可选独立待命](CORE-STANDBY.md)。阶段 4 已接入[跨端配置](CORE-CONFIG.md)。阶段 5 已接入[记录与文件操作](CORE-MUTATIONS.md)。阶段 6 已接入[局域网 HTTPS](CORE-LAN.md)，保留 ADB 回环。阶段 8 已接入[离线分析工具](CORE-TOOLS.md)，输入和输出见[12 组样例](remote-v1-tools.json)。

## 1. 产品边界

用户在手机开启远程模式，指定允许的客户端、会话和操作。手机负责采集、执行、存储和查询。PC 上的浏览器展示工作区，AI 从同一台手机读取授权结果。用户可以在网页核对 AI 引用的具体记录。关闭网页不应结束本机采集。

| 项目 | 已确定方向 | 尚需选择或验证 |
| --- | --- | --- |
| 手机 | 保留 Android、Kotlin / Compose 和现有 Go 引擎，允许关闭工作区 | 未采集和停采后能否可靠待命，哪些场景仍需本机继续 |
| PC | macOS、Windows、Linux 共用一个 Web 前端，本轮只连接手机 | 局域网使用本地连接程序，仍需在多种桌面系统验证兼容性 |
| AI | 直接使用与其他客户端相同的 Go 业务能力，操作可发现、结果可核对 | MCP 客户端兼容、敏感字段授权、云端模型的数据披露 |
| 范围外 | 本轮不做 iOS、桌面独立采集或桌面离线引擎 | 公网中继、桌面壳、CLI 可按后续需求评估 |

### 建议的实现

- **手机端**把一份 Go 引擎嵌入 Android 主进程。Android UI、通知和磁贴经进程内适配器调用 Go。Go 负责业务判断与操作一致性，Kotlin 宿主负责权限、系统设施和必要的界面。远程待命的意思是用户可以关闭工作区，仍保留提供服务所需的 Android 组件。
- **远程入口**建议用 Go 提供版本化的 HTTP/JSON 接口，局域网连接使用 HTTPS。正文与文件走有界流式传输。Web 和 AI 分别取得授权。只开放完成授权检查的业务操作，禁止将内部 [command](../../engine/api.go#L19) 直接映射成网络接口。
- **PC 网页**可以采用 TypeScript、Vite 和虚拟列表。静态资源可由手机或 PC 本地连接程序提供，保持同一个前端。即便 PC 上运行连接程序，采集和业务计算仍在手机。
- **AI 客户端**可直接使用已授权 API，也可由 PC 上的 MCP 适配器将工具调用转成相同请求。首选 [MCP stdio](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports)，用[结构化结果](https://modelcontextprotocol.io/specification/2026-07-28/server/tools)携带记录引用。PC 程序代管设备凭据时，网页和模型都不应接触长期凭据。

## 2. 连接方式与 Android 生命周期

| 路径 | 建议用途 | 交付前必须解决 |
| --- | --- | --- |
| USB 测试连接 | 开发阶段可用 [ADB 端口转发](https://developer.android.com/tools/adb#forwardports)验证关闭工作区、断连及恢复 | 只绑定手机回环端口，仍校验调用者。普通用户不应被要求启用调试 |
| 局域网，PC 本地连接程序 | 已接通。程序校验手机身份，给浏览器提供同源页面及接口，另一个进程承载 MCP | 需要下载程序。验证设备身份、客户端凭据保存、回环接口保护、换网及访客网络隔离 |
| 局域网，浏览器直连 | 当 PC 免安装是优先需求时，手机提供网页和同源 API | 验证浏览器信任的证书、可达地址和更新流程，不能依赖忽略证书警告。若由公网网页访问内网，还要验证[浏览器本地网络权限](https://developer.chrome.com/blog/local-network-access) |

[阶段 6](CORE-LAN.md)使用短时配对窗口，PC 验证手机的独立 TLS 身份，用户在手机核对并批准客户端与权限。远程通信身份和抓包 CA 分开。PC 本地服务仅绑定回环地址，校验 Host、Origin 和会话，保护有副作用的请求。网页地址、日志、前端包和工具参数中均不携带长期凭据。设计审查可参照 [OWASP REST 安全建议](https://cheatsheetseries.owasp.org/cheatsheets/REST_Security_Cheat_Sheet.html)。

### 四项状态分别维护

| 状态 | 建议值 | 谁负责 |
| --- | --- | --- |
| 远程可用性 | 关闭、等待连接、已连接、需手机操作、不可用 | Android 宿主报告实际服务与网络条件，Go 管理已授权连接 |
| 采集模式 | 关闭、日常防护、调试采集 | Go 记录实际生效模式。Android 负责资源申请、切换和清理 |
| 采集进度 | 采集中、暂停采集、收尾中、已结束 | 按会话报告。收尾中的旧会话可以与新活动会话并存 |
| 浏览状态 | 当前会话、筛选、暂停列表、选中项、草稿 | 每个客户端独立维护，暂停列表不影响采集 |

现有 [Activity](../../app/src/main/java/dev/axiomcap/MainActivity.kt#L35)在可见时刷新工作区。[CaptureService](../../app/src/main/java/dev/axiomcap/CaptureService.kt#L195)管理抓包服务，返回 `START_NOT_STICKY`，部分[结束路径](../../app/src/main/java/dev/axiomcap/CaptureService.kt#L425)会移除通知并停止服务。阶段 3.1 的待命服务独立运行，关闭待命保活后恢复原有的前台启动要求。以下行为按[验收矩阵](CORE-VALIDATION.md)验证。

| 用户动作或事件 | 期望结果 |
| --- | --- |
| 手机未开启远程 | 不接受远程连接。开关与开始抓包分开 |
| 开启远程但尚未抓包 | 可选有通知的限时待命。设备限制后台启动时，需在手机打开工作区 |
| 退出工作区或熄屏 | 由服务提供数据，关闭 Activity 的界面轮询。系统权限仍需手机交互 |
| PC 断开或 AI 超时 | 保留本机采集，取消无人使用的只读任务，已提交的写操作按操作 ID 查询。断点原期限不变 |
| 停止抓包 | 按原意图恢复防护，报告存档收尾状态。支持待命时继续服务，否则明确要求手机再次开启 |
| 手机撤销授权或关闭远程 | 断开相应连接，停止分发数据，使旧游标、确认及未执行任务失效。保留本机采集 |
| 进程被回收、强行停止或设备重启 | 旧连接失效。首版需要用户重新开启，重新核对权限和设备状态，不承诺自动恢复 |

### Android 的平台约束

1. 项目[面向 API 37](../../app/build.gradle.kts#L49)。Android 17 对目标 SDK 37 及以上应用执行[局域网访问限制](https://developer.android.com/privacy-and-security/local-network-permission)，包括接受局域网 TCP 连接。项目已有[权限声明](../../app/src/main/AndroidManifest.xml#L3)和[申请入口](../../app/src/main/java/dev/axiomcap/Settings.kt#L144)。[局域网宿主](../../app/src/main/java/dev/axiomcap/RemoteLan.kt)检查权限并跟踪网络变化。不同采集后端的流量隔离需分别验证。
2. 当前 [Manifest](../../app/src/main/AndroidManifest.xml#L32) 为用户开启的网络检查与限时远程诊断分别声明了 `specialUse` 用途。不能据此推定空闲监听可以长期运行。需对照[前台服务类型及前置条件](https://developer.android.com/develop/background-work/services/fgs/service-types)和[后台启动限制](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)验证。可评估与外部设备交互的 `connectedDevice`，仅待命是否适用仍待确认。
3. 启动 VPN 前由宿主重新检查 [VpnService.prepare](https://developer.android.com/develop/connectivity/vpn)。同一用户或工作资料同时只能有一个活动 VPN 服务。不得依赖另一款 VPN 同时提供组网。需要用户操作时报告 `needs_device_action`，远程请求不能代替系统授权。

## 3. 面向网页和 AI 的业务操作

**ADB 回环和局域网 HTTPS 共用[接口契约](remote-v1.yaml)，事件推送仍为提案。** 用 [OpenAPI 3.1](https://spec.openapis.org/oas/v3.1.1.html) 描述稳定的 `operationId`、输入、输出和错误，并为每一项记录副作用、授权、设备条件和重试语义。JNI、HTTP 和 MCP 复用 Go 业务判断，允许各自传输格式不同。协议版本建议从 `/v1` 开始，不兼容变更需要新版本。客户端先查询能力，忽略可选的新字段，遇到未知动作或权限默认停用。

| 阶段 | 代表操作 | 语义及限制 |
| --- | --- | --- |
| 1 | `capabilities`、`capture_status` | 给出协议版本、实例、实际模式和授权范围内的可用动作。区分设备不支持、需要本机操作和授权不足 |
| 1 | `sessions_list`、`records_list`、`records_get` | 列出可见会话、查询有界摘要页、按引用查看获准的详情。默认不返回原文 |
| 2 | `records_list.filter`、`records_analyze` | 查询和全文匹配在手机上执行。统计覆盖所有命中，关联查找覆盖所选会话。敏感匹配条件由 `queryFields` 控制 |
| 2 | `records_inspect`、`records_compare` | 按引用和版本检查报文、比较差异。`detailFields` 独立控制原文读取。内容一律视为不可信数据，不能将其当作操作指令 |
| 2 | `records_messages`、`records_checks`、`records_tags` | 分页查看长连接消息、被动检查和动态标签，分别授权。`tagRevision` 变化时清除旧扫描 |
| 3 | `capture_start`、`capture_pause`、`capture_resume`、`capture_mark`、`capture_stop`、`operations_get` | 使用手机已批准的配置。切换返回操作 ID 和实际状态，按会话复核目标 |
| 4A | `config_get`、`config_preview`、`config_apply` | 目标应用、常用分组和记录配额。查看与申请修改分开授权，每次保存需要在手机确认。已保存版本与启动版本分别返回 |
| 4B | 同一组操作，通过 `configDomains` 发现额外授权 | 后端、HTTPS、持久规则、分析条件、脚本与改写顺序、订阅源按域提交。脚本新增或修改后须另行启用，插件安装和授权须在手机独立确认 |
| 5 | `records_annotate`、`files_stage`、`files_read`、`session_export`、`session_import`、`session_delete` | 工作集标注按行校验并原子更新。文件引用按授权隔离，导入、导出、删除逐次由手机确认 |
| 5 | `schema_list`、`schema_import`、`schema_select`、`schema_remove` | Protobuf 目录读取与变更分开授权，按版本申请导入、启停或移除 |
| 5 | `pending_resolve`、`records_replay` | 按 `records_get` 返回的等待阶段或可用版本申请，缺失时查看 `pendingUnavailable` 或 `replayUnavailable`。断线后只查 `operations_get`，见[输入输出样例](remote-v1-mutations.json) |
| 8 | `bytes_transform`、`bytes_smart_decode` | 只处理调用者提交的字节。每步最多 256 KiB，最多 6 步 |
| 8 | `protobuf_types`、`records_protobuf` | 解码需获准会话及正文，自动选方法还需网址。使用生效类型版本、报文方向和帧号，不授予类型库管理权限 |
| 8 | `rules_preview`、`scripts_check`、`scripts_test` | 样本匹配、语法检查、沙箱试跑分别授权。试跑需匹配目标及读取网址、头字段和正文。不会保存配置或改动流量 |
| 8 | `plugin_actions`、`plugin_tool`、`plugin_transform`、`plugin_inspect`、`plugin_session` | 发现和执行分别授权。动作引用与当前授权及插件版本绑定，仅在临时存储中运行。插件安装、授权及实时动作仍在手机 |

实际入口及本机接续方式见[跨端任务清单](KOTLIN-INVENTORY.md#跨端任务清单)。插件安装、更新、停用或授权变化时重新查询 `capabilities`，按 `pluginRevision` 和 `tagRevision` 丢弃对应的旧引用和扫描结果。新动作须重新选择。新增任务应同时提交契约样例与越权测试，禁止向远端开放任意引擎命令。

### 记录、查询和完整性

| 名称 | 建议含义 |
| --- | --- |
| 记录引用 | `instanceId`、`sessionId`、`recordId` 共同定位。本次运行结束后重新发现实例，已保存会话重新授权定位。引用本身不授予权限 |
| 数据范围 | `workingSet` 表示当前内存保留集合，`closedHistory` 表示已关闭存档。活动或收尾中不能翻存档时，显式报告状态 |
| 状态 | `upstreamCode`、`clientCode`、`grpcStatus`、`isFailure` 各自独立。缺失或未知不能冒充成功。旧存档的快速筛选与手机异常判定差异见[主方案](CORE-REFACTOR.md) |
| 查询与排序 | 同时绑定会话、数据源、条件、排序、时间基准和授权。时间戳与耗时标明毫秒，固定区间左闭右开。相同时间戳用稳定顺序消除歧义 |
| 版本与分页 | 返回本次查询的数据版本和不透明游标，游标绑定调用者、范围、条件、授权版本和有效期。版本不匹配时重取，不能连续拼接两个不同视图 |
| 结果覆盖 | 分别报告本页数量、已匹配数量、扫描是否完成、淘汰、录制漏记、存档损坏及正文截断。未知计数留空。工作集无结果只能说明当前可见集合无匹配 |
| 变更通知 | 先按版本查询，后续可用 [SSE](https://developer.mozilla.org/en-US/docs/Web/API/Server-sent_events/Using_server-sent_events) 合并发送授权范围内的失效提示。断连后按需重新取页，不能依靠全局 `Rev` 推断哪些行被删除 |

[引擎快照](../../engine/model.go#L559)携带全局顺序，可能包含其他会话的 ID。不能直接对外发送。当前[全文搜索](../../engine/search.go#L72)扫描内存，[存档查询](../../engine/recording_read.go#L190)使用索引。旧索引无法回答的问题应明确报告不支持，或取得许可后执行有预算的补读。标注、导出等操作始终绑定用户确认的集合，选区过期不能扩大到整个会话。

### AI 如何给出可核对的结论

以[商城样例](../../tools/shop.har)为例，用户想知道哪次请求失败了，以及后续是否出现成功响应。

1. 查询可用能力和已授权会话，选定数据范围。阶段 1 按上游状态 503 找到一条耗时 910 ms 的 GET，返回记录引用。需要找全部异常时使用 `isFailure`，不能只查 503。
2. 阶段 2 先按同会话、Origin、方法和去查询串的编码路径找关联候选。本例有 3 条。若允许比较请求目标，再按含查询串的原始目标和时间顺序定位后续响应。匹配敏感字段也需要权限，即使结果中不展示其值。
3. 本例后续同目标 GET 返回 200，耗时 254 ms。给出两条引用和可见差异，网页打开时独立复核权限。相同目标不能证明发生了业务重试。若数据不全，只描述所查范围内的证据。

## 4. 授权、写操作与失败恢复

- **最小授权**。手机按客户端、会话、时间、操作和字段批准。网页与 AI 分开授权。默认只给必要摘要。正文、完整 URL、请求头、消息、备注、搜索摘录和导出分别控制。筛选、聚合、事件、错误和下载在手机端进行同样的权限检查，避免通过计数或摘录推断受限内容。
- **不可信输入**。插件说明、报文内容和备注均视作数据，不能发起授权或改变工具权限。插件执行取调用者权限、插件授权与当前范围的交集。使用云端模型时明确哪些数据会离开手机，参照 [OWASP 间接提示注入防护](https://cheatsheetseries.owasp.org/cheatsheets/LLM_Prompt_Injection_Prevention_Cheat_Sheet.html)。
- **预览与确认**。对外发送请求、改变流量、安装代码、导出原文、删除等动作，确认应绑定调用者、操作、目标、参数、版本及期限。文件使用受控引用，复用[导入确认](../../engine/file_import.go)的内容绑定思路。不得接受客户端指定本地路径、FD、原始引擎票据或任意原记录。
- **并发与重试**。配置按预期版本提交，启停串行。写操作按调用者、操作、请求 ID 和参数摘要去重，相同 ID 不同参数返回冲突。断线先查询操作结果，无法确认时报告未知，禁止自动重放。断点沿用[单次决策和期限](../../engine/model.go#L628)，过期后不得执行。禁止持锁等待网络、用户或模型。
- **撤销与审计**。撤销使旧凭据、查询、订阅、确认和未执行任务失效。已对外发送或交付的内容无法撤回。审计只记录必要的调用者、操作、目标引用、时间和结果，避免保存报文、凭据或模型提示内容。

| 对外状态或错误示例 | 客户端应如何处理 |
| --- | --- |
| `pairing_closed` | 在手机重新开放 2 分钟配对窗口，已有授权保持原到期时间 |
| `needs_device_action` | 展示需在手机完成的动作，并通过操作 ID 跟踪结果 |
| `busy`、`rate_limited` | 合并重复读取并退避，保留停止采集的控制通道 |
| `timeout`、`output_limit` | 说明分析超时或输出超限，缩小输入后重新请求。不要把没有结果解释为没有匹配 |
| `stale_session`、`cursor_expired` | 重新选择已授权会话或取第一页，旧选区不自动继承 |
| `revision_conflict`、`confirmation_expired` | 重新获取版本与影响范围，要求重新确认 |
| `unsupported_scope`、`history_closing` | 解释可读取范围，等待收尾或让用户显式切换到工作集 |
| `unauthorized`、`forbidden`、`not_found` | 重新授权或停止。对不可见资源避免泄露其存在 |
| `outcome_unknown` | 保留请求 ID 核查结果，由用户决定后续动作，禁止静默重复发送 |

详细阶段和交付依赖由[重构总方案](CORE-REFACTOR.md)统一维护。上线前需通过[跨端、真机与授权验收](CORE-VALIDATION.md)。

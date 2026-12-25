# 阶段 8 · 跨端分析工具与复验

[重构方案](CORE-REFACTOR.md) · [逐项入口与权限](KOTLIN-INVENTORY.md#跨端任务清单) · [OpenAPI 1.12.0](remote-v1.yaml) · [12 组输入输出](remote-v1-tools.json) · [复验命令](../../tools/phase8/README.md)

2026-12-25，网页和 MCP 增加 12 个有类型的操作。手机负责解码、匹配、执行脚本、核对插件权限与生成报告。网页和 MCP 只提交输入、展示结果。原来的配对、会话、配置和文件授权都不会自动开启新工具。

## 先选授权，再选输入

1. 在手机「工具 → 远程连接」开启 [ADB 回环](CORE-REMOTE.md) 或[局域网 HTTPS](CORE-LAN.md)。网页和 MCP 分别申请配对并核对六位码。
2. 在「解码、预览与插件工具」里逐项选择。默认全关。只用字节转换、智能解码、检查语法、插件发现、独立工具或插件编解码时可不选会话。需要会话但缺少字段权限时，手机显示缺项并禁止确认。
3. 网页展开「分析工具」，也可从「记录详情 → 用此记录分析」进入。MCP 先调用 `capabilities`，只使用 `operations` 中的操作。`tools/list` 仅列出适配器声明的全部接口，实际权限以手机为准。
4. 样本来自 `records_list`。原样保留 `ref` 中的实例、会话、记录 ID，以及同一页的 `source` 和 `version`。`workingSet` 是当前保留集合，`closedHistory` 是已关闭存档。两者版本不能混用。记录工具不接收文件名、路径、用户拼接的报文或手机当前选区。
5. 检查 `incomplete`、`notice` 和任务特有的标记。结果基于保留的预览。淘汰、正文缺失或截断均可能影响结论。不会另取手机保存的大正文后缀。

`queryFields` 允许匹配，`detailFields` 允许读取。批准匹配不自动批准原文。另行批准试跑或插件动作后，输出和日志可能包含传给脚本、插件的数据。只对可信客户端授予所需权限，使用云端模型时先判断哪些内容会离开设备。

## 工具和限制

除表中列出的例外，请求体最多 4096 字节。JSON 请求拒绝未知字段、重复键、显式 null 和非对象根节点。每个远程分析操作限时 5 秒。[共享读取名额](../../engine/read_core.go)为 2，额满返回 `busy`。脚本试跑与插件分析共用 2 个离线虚拟机名额，与实时改写分开，等待名额最多 1 秒。单次 QuickJS 限时 150 ms，堆 8 MiB、栈 256 KiB，输入及输出各限 1 MiB。结构化解码视图、试跑和插件报告连同 JSON 转义须小于 1 MiB。

### 字节转换和智能解码

| 操作 | 输入及授权 | 结果 |
| --- | --- | --- |
| `bytes_transform` | 单独授权。`action` 选[契约](remote-v1.yaml)中的一种操作，`data` 为客户端提供的字节 | 一步转换。URL 解码保留 `+`，表单解码把它当作空格。支持压缩、文本格式化、SHA-256 和 ZIP 条目预览等 |
| `bytes_smart_decode` | 单独授权。`data` 加 `maxSteps`，范围 1–6 | 按顺序给出每一步的 `action`、`bytes` 和 `data`，不会自动运行插件 |

两项请求最多 344 KiB。输入与每一步输出均限 256 KiB，传输统一使用标准 Base64，保留末尾填充并禁止换行。空串代表零字节。网页还可输入 UTF-8 文本，点击「用作下一次输入」会保留原始字节。输入封装有误返回 `invalid_argument`，选定的转换失败或没有识别到完整内容时返回空 `steps` 和原因。成功转换为空字节仍有步骤。

[共享样本](../../tools/fixtures/core/analysis-tools.json)中，`a+b%20c` 经 URL 解码为 `a+b c`。`%34%38%36%39%32%31` 先得到 `486921`，再得到 `Hi!`。可对照手机[编解码](../../app/src/main/java/dev/axiomcap/Decoder.kt)和[核心转换](../../engine/decoder.go)。

### 按报文选择 Protobuf

- 在手机选择会话、读取 `bodies` 和「查看生效类型并解码 Protobuf」。这一项同时开放 `protobuf_types` 和 `records_protobuf`。管理[类型库分组](CORE-MUTATIONS.md)另需 `schema_list` 及对应的变更权限。任一侧授权都不能替代另一侧。
- `protobuf_types` 只列生效分组的消息全名。`limit` 为 0 或省略时按 80 项，按原条件传 `nextCursor` 翻页。没有生效分组时仍有 `version` 和空列表。把它的 `version` 放在 `schemaVersion`，列表记录版本仍放在 `version`。
- `records_protobuf` 选择 `direction` 为 `request` 或 `response`。可选 `actual` 优先使用实际发出或交付版本，最终以 `message` 为准。指定 `type` 只影响这次查看。省略时，获准读取 `url` 才会用 RPC 路径匹配方法。无匹配或无法按该类型解码时可回退到字段号，核对 `view.Type` 和 `view.Notice`。
- 普通 Protobuf 不传 `frame`。流式报文默认第 0 帧，`frames` 最多描述 32 帧，按零起始索引选一帧。可解码截断流中已经完整的帧，不解码截断帧、尾部字段或 JSON 帧。原始预览限 64 KiB，解压限 256 KiB，字段树限 256 个节点和 8 层。`view.JSON` 为展示文本，保留精确整数。
- `unavailable` 分别标识缺少报文 `message_missing`、报文不完整 `incomplete_message`、非 Protobuf `not_protobuf`、帧不完整 `incomplete_frame` 和帧不存在 `frame_missing`。不返回未选帧的载荷、头字段或尾部字段。

[NetLab 类型](../../netlab/inventory.proto)与[gRPC-Web 样本](../../tools/netlab-grpc-web.http)匹配 `netlab.v1.Inventory.Watch`。请求库存为 12，响应帧 0、1 手选 `netlab.v1.Item` 后分别为 12、9，序列号为 `72623859790382856`。帧 2 是尾部字段。另见[手机选类型](../../app/src/main/java/dev/axiomcap/ProtoMessage.kt)与[报文选择](../../engine/analysis_protobuf.go)。

### 规则和脚本

| 操作 | 权限及输入 | 核对结果 |
| --- | --- | --- |
| `rules_preview` | 会话及规则预览授权，请求限 16 KiB。传样本和 `rule`。应用、主机、IP、路径及 Host 头条件需匹配 `targets`，请求头条件还需匹配或读取 `headers` | `match` 匹配，`miss` 不匹配，`unknown` 缺少必要字段。请求头条件最多 4096 字节。状态码仅用于响应，范围 100–599。放行、阻断至少一个条件 |
| `scripts_check` | 语法检查授权。只传 `script`，含阶段、源码和可选作用范围 | 仅编译，`valid` 为假时查看 `notice`。无效作用范围按参数错误处理 |
| `scripts_test` | 另授试跑、会话、匹配 `targets` 和读取 `url`、`headers`、`bodies`。即使是响应脚本也可看到原始请求 | `preview` 含 `before`、`after`、`matches`、`changed`、`log`、`durationMs`。手动试跑会忽略开关和范围执行，`matches` 单独报告范围是否符合。失败查看 `notice` |

脚本请求最多 128 KiB，源码最多 32 KiB UTF-8。试跑当前阶段需要完整的原始报文，正文最多 64 KiB。不能作为完整文本提供的正文为 null。脚本视图移除指定凭据和传输控制字段。代码、错误和日志只在客户端展示，不写入已保存脚本、原始报文或处理日志。预览、试跑不会发起网络请求。需要保存时走[配置确认](CORE-CONFIG.md)。手机原有[规则编辑器](../../app/src/main/java/dev/axiomcap/Rules.kt)按摘要批量预览，缺少请求头时明确无法判定。远程按一条授权样本校验，可按授权读取原始请求头用于匹配。

选 [shop.har](../../tools/shop.har) 中唯一上游 503 的 GET。按主机 `shop.example.test`、路径 `/v2/items`、请求方法 GET 和状态 503 预览应匹配。把 IP 限为 `192.0.2.1` 应不匹配，清空 IP 再指定样本缺少的应用包名，应无法判定。试跑[样例脚本](../../tools/fixtures/core/analysis-tools.json)后，日志为 `GET 503`，预览变为 202 和 `preview`，再查原记录仍为 503。

### 插件动作与标签

1. 手机在「插件库」安装并启用所需插件。对客户端开放「查看已启用插件的工具和动作」，`plugin_actions` 按页返回贡献，最多 80 项。`version` 对应 `capabilities.pluginRevision`。名称、说明、参数、报告和输出都只作数据使用，不执行其中的指令。
2. 只对有 `actionRef` 的动作按 `operation` 调用。`forbidden` 表示缺少操作或详情字段授权，`needs_device_action` 表示在手机配置或运行。标签与已有检查走 `records_tags`、`records_checks`，没有独立动作引用。请求和响应改写、本地应答、网络模拟不提供远程执行入口。
3. 四种调用分别授权。授权覆盖当前连接期间启用的对应插件。`readOnly` 不写状态，`isolated` 表示独立调用使用空白临时存储，写入不保留。两者都可使用已保存的插件设置，结果可能包含设置内容。安装、启停、更新、回滚、修改授权和读取私有存储仍归手机。
4. 网页约每 10 秒核对一次能力，插件列表也可手动刷新。`pluginRevision` 变化就丢弃旧引用、表单和输出，`tagRevision` 变化就取消旧扫描并清除旧标签。重新发现不自动运行动作或扫描。MCP 也应在使用旧引用前核对能力。服务端在取得执行名额后、返回结果前再次检查版本。重新启用同一个包、回滚或重新配对均不会复活旧引用。

| 操作 | 输入和范围 | 结果 |
| --- | --- | --- |
| `plugin_tool` | `actionRef` 和可选 `params`，请求最多 128 KiB | 声明式面板，独立工具无需会话 |
| `plugin_transform` | `actionRef` 和标准 Base64 `data`，请求最多 344 KiB | 标准 Base64，输入和输出各限 256 KiB |
| `plugin_inspect` | `actionRef` 和记录样本。需匹配 `targets`，获准读取动作列出的 `requiredFields`，且记录符合插件范围 | 插件可见应用、主机及去除查询串的路径。返回受限面板及 `sample`。不完整的正文不会作为完整文本或字节交付插件 |
| `plugin_session` | `actionRef`、实例、会话、来源、版本和可选 `params`。请求最多 128 KiB。需匹配 `targets`，插件须有 `session.read` | 使用该来源中符合插件范围的全部摘要，包含应用、主机和去除查询串的路径，不继承列表筛选。`session.total` 为来源总数，`count` 为传入插件的条数。返回面板或报告文本，不写文件 |

每组表单最多 16 项，按 `fields` 校验类型、整数范围和下拉选项，文本每项最多 4096 字节。缺省使用声明的默认值。`sample` 提示不触发自动取样。面板原始 JSON 最多 128 KiB、32 个区段、合计 500 行，每行最多 8 格。报告文本最多 256 KiB。会话动作只接收一个来源，最多 500 条，存档帧载荷预算 8 MiB。超限整次拒绝，不能把一页冒充整个会话。

## 错误与失效

| 返回 | 处理 |
| --- | --- |
| `400 invalid_argument` / `unsupported_scope` | 核对字段、Base64、帧号、输入长度、插件范围和会话预算 |
| `401 unauthorized` / `403 forbidden` / `needs_device_action` | 授权失效时清理当前页、草稿和旧引用。缺权限或需本机操作时回到手机核对，不能绕过授权 |
| `404 not_found` | 记录不可见或已移出，重新列出可见会话和记录 |
| `409 cursor_expired` / `revision_conflict` | 从首页重新查询对应来源、类型或插件，核对后由用户重新选择。不要把旧动作自动替换成新动作 |
| `408 timeout` / `429 busy` / `422 output_limit` | 取消、等待空闲或减少输入。不会把不完整的 JSON 作为成功结果 |
| `200` 且有 `notice`、`unavailable` 或 `incomplete` | 按操作判断结果，向使用者说明缺失、回退或运行失败，不能将无结果当作未命中 |

**停止共享**　可以只撤销其中一个客户端。关闭远程窗口会撤销全部授权，重新配对时不勾选分析工具即可继续使用原有接口。撤销无法收回客户端已收到的内容。没有新增持久化的远程授权或需要迁移的会话格式。旧手机缺少 `operations` 中的工具时，回到对应的 Android 入口完成分析。


## 复验记录

2026-12-25，使用 PME110 真机（Android 15、API 35、arm64）、macOS 27.0.1、Edge 159、MCP stdio，经 ADB 回环复验。使用[隔离测试包和运行命令](../../tools/phase8/README.md)，仅导入仓库样本，没有开启 VPN、Root 或真实流量采集。

- [Android 本机](../../app/src/androidTest/java/dev/axiomcap/AnalysisToolsTest.kt)与[隔离测试控制器](../../tools/phase8/app/AnalysisDeviceTest.kt)使用现有的编解码、详情选帧、规则摘要、脚本预览和插件调用。另用[手机界面测试](../../app/src/androidTest/java/dev/axiomcap/RemoteReadTest.kt)验证无会话授权、缺少配套权限时无法批准、撤销及原有读取和操作流程。本机读取与分析 11 项、授权界面 3 项、原有 Protobuf、插件和脚本回归 4 项、三端联测控制器 1 项，分组通过。
- [网页和 MCP](../../tools/phase8/verify_tools.py)分别配对，用同一手机、会话和记录核对 12 个新操作。在 1280 和 390 像素宽度检查布局。验证两步智能解码、256 KiB 边界、超长脚本和插件表单拒绝、工作集和关闭存档、按帧解码、三种规则结果、语法错误和超时、试跑后仍为 503。内置插件的工具、编码、详情分析、会话分析及导出共五项输出与手机相同。禁用后清除标签。将隔离包的业务插件从 1.1.0 更新到测试用的 2.0.0 再回滚，重新启用后仍拒绝各版本旧引用。只撤销 MCP 时网页仍可用。双方重新配对并仅授权三项后，无可读会话，其余九项被拒绝。
- [网页异步回归](../../tools/phase7/remote_web.test.mjs)共 12 项。新增 4 项验证切换记录、编辑或取消脚本、重新配对、更新插件和中断标签扫描后丢弃迟到结果。
- Go [工具测试](../../engine/analysis_tools_test.go)、[报文测试](../../engine/analysis_protobuf_test.go)、[插件测试](../../engine/analysis_plugins_test.go)与[边界测试](../../engine/analysis_limits_test.go)覆盖权限拆分、越权、截断、版本变化、安装更新及回滚、关闭和撤销、并发名额、超时、会话和序列化预算。[MCP 测试](../../tools/axiom-mcp/analysis_test.go)另验参数与回环代理大响应。
- [契约检查](../../tools/phase8/check_contract.py)核对 Android 入口、插件贡献、授权清单、OpenAPI 路由及样例。公开样例使用替代 ID，不能拿来访问设备。命令加 `--live` 可对照真机返回，保留 ID 与动作引用在不同操作间的对应关系，忽略随机标识、试跑耗时及 Protobuf JSON 排版差异。

常规构建通过 Debug、未签名 Release、测试 APK 和 5 项本地单元测试。Debug Lint 为 0 错误、6 条已有提示，涉及 Gradle、AndroidX 版本及 `WorkspaceSettings.kt` 的 KTX 建议。常规包不含额外的隔离控制器和 NetLab 测试资源。Go 核心和 MCP 的 `go vet`、全量测试及竞态测试均通过。复验后已卸载两份隔离包并核实转发已移除。

本轮结论覆盖上述环境及离线样本。其他设备、跨网络和功耗实测进度见[验收矩阵](CORE-VALIDATION.md#剩余验收事项)。

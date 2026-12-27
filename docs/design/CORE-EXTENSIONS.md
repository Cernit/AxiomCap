# 阶段 2D · 扩展分析

[重构方案](CORE-REFACTOR.md) · [统一查询](CORE-QUERY.md) · [手机配对和撤销](CORE-REMOTE.md) · [OpenAPI 3.1](remote-v1.yaml)

2026-12-23，基于 `3a72e39`。手机上的 Go 核心负责长连接消息分页、字段索引、已有被动检查结果的汇总和按需运行标签插件。应用进程存活时，这些操作都能在工作区关闭后运行。网页和 MCP 共用[读取实现](../../engine/read_extensions.go)，可以分别分析当前工作集、[抓包中快照](CORE-MCP.md)或已关闭的存档。

## 用商城样例核对标签

1. 在独立测试环境导入 [shop.har](../../tools/shop.har)。只启用[业务状态码插件](../../plugins/business/)，保留默认设置。手机打开「分析 → 分析工具 → 标签统计」。6 条记录中 3 条为「业务成功」，1 条为「业务异常 1001」，2 条无标签。
2. 按[配对步骤](CORE-REMOTE.md)连接电脑。退出工作区后，网页选「已关闭存档」，清空记录筛选，查询后打开「扩展分析 → 插件标签 → 扫描标签」。再选择无标签，符合条件的记录应为 2 条。
3. MCP 从 `capabilities.operations` 确认有 `records_tags`，用 `sessions_list` 和 `records_list` 取得会话和版本。按下面的参数调用 `records_tags`。应返回 `matched=6`、`tags.tagged.count=4`、`tags.selected.count=1`。用外层的 `instanceId`、`sessionId` 和 `tags.selected.ids[0]` 组成完整引用，沿用来源和版本交给 `records_get` 核对。业务码与 HTTP 状态分开统计。

```json
{
  "sessionId": "<会话 ID>",
  "source": "closedHistory",
  "version": "<同一来源的列表版本>",
  "tags": {
    "tagged": true,
    "keys": [{"pluginId": "dev.axiomcap.business", "text": "业务异常 1001"}]
  }
}
```

去掉 `tags`，改用 `"term": "业务成功", "negative": true`，应选中 3 条。关闭唯一的标签插件后重新扫描，应有 6 条未扫描，0 条无标签，负向搜索选中 0 条。切换到 `workingSet` 时先重取该来源的列表版本。测试结束后关闭远程连接。

## 操作与字段

HTTP 使用 `POST /v1/<操作名>`，MCP 使用同名工具。已配对的电脑可直接读取下列四项。`queryFields.messages` 描述消息筛选和统计，`detailFields.messages` 描述消息预览。

| 操作 | detailFields | 结果与边界 |
| --- | --- | --- |
| `records_messages` | `messages` | 连接 ID、原始序号、时间、方向、类型、主题和预览。只搜索已保留的可读正文和主题。 |
| `records_fields` | `url`、`bodies`、`messages` | 对所有命中的保留预览汇总字段名称、方向、来源、类型、记录数与出现次数，不返回值。最多保留 2048 个分组，超过时可用 `name` 精确指定字段名。示例的 `recordId` 和可选的 `messageIndex` 供 `records_explore` 定位。 |
| `records_checks` | `checks` | 按插件 ID、版本、规则和目标汇总已有发现。仅返回规则说明、计数和示例引用，目标参与分组，远程结果省略主机名和 IP。重新检查仍由手机用户发起。 |
| `records_tags` | `tags` | 运行已启用且范围匹配的标签回调，返回标签、来源和示例引用。插件自身的字段权限仍生效，标签文字可能包含敏感内容。 |

这些扩展接口不接受调用者提供的脚本、插件命令、重查指令、文件路径或本机扫描结果。标签任务不提交插件存储或报文变更。

### 查询和翻页

四个操作都要求 `sessionId`、`source` 和 `version`，可传与 `records_list` 相同的 `filter`。先按过滤条件筛选完整记录集合，再处理消息、字段、发现或标签。外层 `matched` 始终是记录数。

- 首次请求省略 `cursor`。收到 `nextCursor` 时原样保留其余参数，用该值作为下一次的 `cursor`。若尚无 `messages`、`fields`、`checks` 或 `tags` 报告，只展示扫描进度。报告出现后继续翻页只追加明细，汇总数字每页重复，不能相加。
- 每页至多 80 项，网页取 20 项。明细序列化预算为 96 KiB。每次扫描至多处理 1024 条记录、读取 8 MiB 存档数据，约 600 ms 后在记录间让出执行机会。取消息页时可另读最多 8 MiB 以生成预览。
- 游标一次有效，保留 2 分钟，核心最多保留 3 份扩展进度。游标绑定电脑、操作、来源、版本和查询参数，标签游标还绑定插件配置版本，字段游标绑定 Protobuf 类型库版本。遇到 `cursor_expired` 或 `revision_conflict` 重新获取列表并从首页开始。撤销授权会清理该客户端的进度。
- `scanComplete` 表示能否完整遍历该来源，`incomplete` 还反映淘汰、漏记、内容缺失或分析未完成等限制。即使扫描结束，也要核对两者和报告中的 `truncated`。检查和标签各组至多返回按列表排序的 10 个示例 ID（跨来源对照时显式指定 `filter.order`），`count` 统计整组。

### 如何解释结果

**消息**　可选 `protocol`（WebSocket 或 MQTT）、`direction`（in 或 out）、`kind`、`term`、`regex`、`caseSensitive`。默认按消息时间倒序，`oldest=true` 改为正序。`total`、`retained` 和 `count` 分别为协议范围内的消息总数、保留数和进一步匹配数。原连接共 7 条而仅保留最后一条时，序号仍为 7。远程最多保留前 150000 个匹配位置再排序，超出时缩小范围复查。

**被动检查**　`unscanned`、`pending`、`checked`、`incomplete` 分别表示未检查、等待、完成、未完成。只有完成且无发现才计入 `clean`。未完成包括失败、跳过、取消和部分完成。`limited` 单列参与检查但内容不完整的记录。`flagged` 是有发现的记录数，`findings` 是发现项总数。远程最多保留 1024 组，过大的发现项会触发截断提示。

**标签**　未启用标签插件时计入 `unscanned`。启用后，范围外的记录或所有回调成功且均未返回标签的记录计入 `untagged`。有回调失败时计入 `failed`，排除在无标签和负向匹配之外。其他回调生成的标签仍可用于正向匹配，因此 `failed` 与 `tagged` 可以重叠。

标签状态统计覆盖全部列表命中。`selected` 和 `counts` 再应用 `tags`、`term` 等条件。空键集合按 `tagged` 选择有标签或无标签，非空键集合匹配任一插件 ID 与完整文字的组合。关键词同时匹配标签文字和插件名称，支持正则、大小写和负向搜索。同一记录中相同插件与文字只计一次，远程保留至多 4096 组。

## Android 与核心任务

- [消息历史](../../engine/message_history.go)共用搜索、排序和摘要生成。手机仍按冻结的连接 ID 选集和页码浏览。检查与标签统计通过 `snapshot_analyze` 批量读取，[分组逻辑](../../engine/extension_stats.go)与远程共用。手机保留工作集内的全部引用，旧快照和对照测试可使用 Kotlin 兼容路径。
- [Android 标签索引](../../app/src/main/java/dev/axiomcap/CoreTags.kt)合并可见行需求。筛选、搜索和统计可一次提交整个会话。JNI 传记录 ID 与行版本，Go 在锁外执行[标签任务](../../engine/tags.go)，按记录和插件版本复用结果。行更新后旧结果不可匹配，记录移出后清理。插件开关、顺序、范围、配置或可读存储变化会使相关索引失效。存档扫描不复用工作集缓存。
- 同一核心一次只运行一个标签扫描。单次脚本限时 150 ms，记录间和回调间检查取消，单记录用时超过 1 秒后停止继续调用，至多保留 32 个不同标签。超限按失败处理。JNI 的 `snapshot_tags` 可通过 `cancel_tags` 中断，HTTP 请求使用请求上下文。取消不会把未完成的记录标成无标签。

## 复验

```sh
(cd engine && go vet ./... && go test -race -count=1 ./...)
(cd tools/axiomcap-mcp && go vet ./... && go test -race -count=1 ./...)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
```

- [Go 用例](../../engine/read_extensions_test.go)覆盖两种来源、跨批续扫、示例排序、插件失效、取消排队及运行中的任务、越权、游标重用和撤销。另用竞态检测随机顺序复跑扩展用例 5 轮。
- [无界面插桩](../../app/src/androidTest/java/dev/axiomcap/CoreReadTest.kt)用 4 条合成记录比较两种来源的消息、检查与标签，确认读取不改变流量版本。Android 15 真机通过 7 项无界面用例。Android 12 模拟器通过 26 项相关用例，含[插件测试](../../app/src/androidTest/java/dev/axiomcap/PluginTest.kt)对 1、80、500 条记录各扫描两遍，每组只调用一次批量 JNI。插件测试需要独立的空白插件环境。
- 本次 Android 构建使用 JDK 21、离线依赖和已有 Zygisk 产物，附加 `--offline -x :app:buildZygisk`。网页用 Go 测试服务和 25 条合成记录核对两种来源的 20 + 5 翻页、示例跳转和取消，31 组请求与响应通过契约检查。真机未覆盖自动启动界面、长时运行和功耗。

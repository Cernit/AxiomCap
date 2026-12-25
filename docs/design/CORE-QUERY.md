# 阶段 2A · 统一记录查询

[重构方案](CORE-REFACTOR.md) · [基础读操作](CORE-READ.md) · [配对和撤销](CORE-REMOTE.md) · [OpenAPI 3.1](remote-v1.yaml)

2026-12-23，基于 `4ba0f16`。Android 工作区、应用内分页、网页和 MCP 共用手机上的 [Go 查询包](../../engine/internal/query/)。给定相同的数据版本、会话、条件、时钟和搜索结果，核对的是**完整的有序 ID 列表与命中总数**。工作集与已关闭存档有各自的版本和可见数据，不能用其中一份的计数代替另一份。

## 从商城样例复验

按[回环连接步骤](CORE-REMOTE.md)导入内置商城样例，分别批准两个客户端访问同一会话。仅勾选「请求和响应正文预览」就可以做下面的查询。网页选择「已关闭存档」和「耗时最长」，在「更多筛选」中填入方法 `GET`、全文搜索词 `try again`、范围「响应正文」。在 MCP 上先查 `capabilities` 和 `sessions_list`，再把相同条件交给 `records_list`。

```json
{
  "sessionId": "<已授权会话 ID>",
  "source": "closedHistory",
  "filter": {
    "methods": ["GET"],
    "order": "duration",
    "text": {"term": "try again", "scope": "responseBody"}
  },
  "limit": 2
}
```

应得到第 3 条记录，GET、上游 503、耗时 910 ms。两端用相同的 `instanceId`、`sessionId`、`recordId` 和该来源的列表版本核对详情。去掉 `text` 后，5 条 GET 按耗时依次为 910、254、164、135、42 ms。只授予正文匹配时，加上 `host` 应得到 `forbidden`。

[共享样例](../../tools/fixtures/core/query-baseline.json)用导入序号表示随机 ID，固定 `nowMs`。其中 17 组期望包含四种顺序、协议和状态组合、时间标记、目标范围、标注、站点、行内及正反向全文搜索。工作集保留全部 6 条记录时才能直接和完整存档比较。

应用内可用 [CoreReader](../../app/src/main/java/dev/axiomcap/CoreReader.kt) 的 `RecordFilter` 重载复验同一条记录。下例在协程中执行，`sessionId` 来自刚导入的商城会话。

```kotlin
val reader = app.recordings.core
val source = CoreReader.Source.CLOSED_HISTORY
val criteria = RecordFilter(methods = setOf("GET"), order = RowOrder.DURATION)
val page = reader.records(
    sessionId, source, criteria,
    text = TextQuery("try again", "responseBody"), limit = 2,
)
check(page.scanComplete && !page.incomplete && page.nextCursor == null)
val item = page.items.single()
check(item.upstreamCode == 503 && item.durationMs == 910L)
val detail = reader.record(item.ref, source, page.version)
```

该样例的全部命中能放入一页。通用分页调用需要循环读取 `nextCursor`，使用相对时间时应在循环外取一次 `nowMs`。

## 查询口径

| 条件 | 匹配规则 |
| --- | --- |
| 分类与状态 | `category` 可选全部、HTTP、连接、异常。异常看上游码、gRPC 和指定失败状态。`status` 按客户端实际响应的百位数，`clientCode` 优先交付码。未知结果不匹配 `isFailure` 的任一布尔值。旧索引的 `errors` 快筛保持原意。 |
| 方法与协议 | 方法区分大小写。两个列表各自取任一项，不同条件同时成立才命中。HTTP/3 上的 DoH 同时匹配 HTTP、HTTP/3、QUIC、DoH、DNS。离线明文沿用 HTTP 分类，只有非 HTTP 的 TLS、DTLS、QUIC 连接属于加密连接。 |
| 时间 | 固定范围为 `sinceMs ≤ At < untilMs`，0 表示该端不限。`minutes > 0` 要求显式传入 `nowMs`，增加下界 `At ≥ nowMs − minutes × 60000`。翻页沿用同一时刻。日期文本关键词采用 `timeZone`，默认 UTC，Android 和网页传本地时区。 |
| 顺序 | `newest` 按开始时间倒序，相同时间后插入者在前。`oldest` 反转整个顺序。`duration`、`size` 按数值倒序，同值按 `newest` 排。更新旧记录不会改变首次插入位置。 |
| 原始地址 | `host` 默认查域名或 IP 片段，精确时只比较域名。站点 `site` 要求原始 Origin 相同，指定方法时精确比较方法与编码路径，否则比较路径前缀。站点和目标范围都忽略路径中的查询串。 |
| 目标范围 | `scope` 省略表示不限制，空数组或全停用表示无命中。仅有排除规则时包含其他有效 HTTP Origin。排除始终优先。主机按 IDN 或 IP 规范化，未写协议和端口时不限端口，写明协议时补默认端口。目录 `/v2` 不匹配 `/v20` 或 `/v2%2Fx`，不解码路径、不合并斜杠。 |
| 其他条件 | 支持应用、交付响应的媒体类型、标色或备注、断点、参数、响应、静态资源后缀、耗时与大小下限及内容状态。精确定义和输入范围见 [RecordFilter](remote-v1.yaml)。 |
| 关键词与全文 | `query` 匹配摘要，`inline` 把全文预览命中并入关键词结果。`text` 是额外的交集条件，支持作用域、大小写、RE2 和反向匹配。只查已保留的可读预览。反向命中不能证明未保存的内容里也没有搜索词。 |

## Android 的快照和预设

- [增量刷新](../../app/src/main/java/dev/axiomcap/Store.kt)通过 `snapshot` 的 `Action=query` 取得完整顺序和变动摘要。Go 在采集锁内复制必要字段，保留最新视图和仍在合并的增量所对应的显示版本，在锁外排序和分类，不保留正文。其他快照调用不切换该视图。
- [SnapshotSelector](../../app/src/main/java/dev/axiomcap/CoreQuery.kt)一次传入版本、会话、筛选条件和必要的结果集合。`snapshot_select` 一次返回同版本的有序 ID 和 `matched`。默认列表直接用刷新顺序。冻结列表、多选和比较候选可限制 ID 集合，候选选择器保留原有次序。应用内统计和导出继续使用完整筛选集合。
- `withinIds` 和高级全文结果 `textIds` 取交集，缺省与空集不同。`inlineIds` 只能补充关键词命中。标签来自与当前摘要对象对应的本机插件索引。未扫描和失败均不计为无标签。分页接口不接收本机结果 ID 或插件标签。远程标签筛选使用[扩展分析](CORE-EXTENSIONS.md)的 `records_tags`，由核心按授权扫描。
- 本机工作区用 `displayed` 显式指定正在显示的版本。合并期间由 Go 对该版摘要计算，下一次刷新确认新版本后旧版返回 `revision_conflict`。旧范围条件被拒绝时，Android 仅缩小候选 ID，其他条件和排序仍由 Go 执行。详见[阶段 9 验收](CORE-REFACTOR.md#阶段-9-旧实现清理与发布验收)。HTTP 和分页 JNI 直接返回错误，禁止跨版本拼接。
- `query_scope` 校验规则。`query_presets` 批量投影[本机预设](../../app/src/main/java/dev/axiomcap/FilterPresets.kt)，兼容原有 `analysis` 偏好格式。保留相对时长、是否使用当前目标范围和搜索条件。固定打点区间、基准时钟、实际规则、记录 ID、命中结果及摘录不保存。应用预设时在当前会话重新检索。三项新增命令均限本机 JNI。

## 远程匹配权限

网页和 MCP 分别由手机授权。默认 `capabilities.queryFields` 为空。基本状态、分类、协议、方法、时间、耗时、大小、断点和内容状态可直接筛选。额外授权只允许在手机上判定是否匹配。即使不返回原文，也可能由多次查询和计数推断内容。

查看具体字段和报文差异需要独立的 [`detailFields` 授权](CORE-COMPARE.md#字段授权)。两组权限中的 `headers` 和 `bodies` 互不替代。

| 需要的额外字段 | 可以使用的条件 |
| --- | --- |
| `targets` | 应用、主机、响应类型、参数、静态后缀、站点和目标范围 |
| `annotations` | `annotation` 和全文范围 `comment` |
| `headers` | 请求和响应的头与尾部字段 |
| `bodies` | `requestBody` 或 `responseBody` |
| `messages` | 消息和主题 |
| `targets`、`annotations` | 摘要关键词 `query`，包含连接、规则名等摘要字段 |
| `targets`、`headers`、`bodies` | 全文范围 `request` 或 `response` |
| 全部五项 | `inline` 或全文范围 `all`，包括 DNS 信息 |

[授权检查](../../engine/read_query.go)在扫描前执行，缺少字段返回 `forbidden`。列表、详情和计数继续按授权隔离。HTTP 请求上限仍为 4096 字节，查询不能提交授权、内部路径、选中行或搜索结果。可选条件用省略表示。显式传 `null` 时，HTTP 返回 `invalid_argument`，MCP 在工具参数校验时直接拒绝。两端均保留 `scope: []` 和 `isFailure: false` 的含义。仅本机的批量查询允许更大的参数，最多 8 MiB。

## 存档和覆盖

[全局排序](../../engine/read_history.go)先按预算扫描整个可读存档，再按命中位置取页。使用新筛选条件时默认 `newest`。为了兼容 v1.0，仅传上游码、交付码、gRPC、异常判定、固定时间或空条件且省略 `order` 时，存档仍按首次写入逆序流式返回。需要跨来源一致顺序的调用方应显式传 `order`。

- 每次最多检查 1,024 帧和 8 MiB 载荷，每页最多 80 条。冷索引另读帧头。全局排序可能连续返回空页。只要有 `nextCursor` 就用相同参数继续取页。每页的 `matched` 和 `scanned` 都是累计值，不能相加。
- `scanComplete` 与 `incomplete` 表示不同事实。检查完所有可定位的记录，仍可能存在淘汰、漏记或预览截断。`partialRecords` 统计已扫描的部分记录，全文查询遇到这些记录会标明覆盖不完整。其他字段见[分页与完整性](CORE-READ.md#分页与完整性)。
- [缓存](../../engine/recording_cache.go)保留一个帧索引和最多六组扫描。每个位置预留 4 字节，全局排序另为每条候选预留两个 64 位键，数组预留总预算 9,000,000 字节，可并存三组各 150,000 条的全局排序。不缓存报文、搜索原文或摘要。排序后释放键，取消或文件变化时不发布本次进度。
- 存档及工作集全文预览共用两个并发名额。查询不打开历史会话，不改变手机选择、采集或工作集。版本、授权、条件或页大小发生变化时重新查首页。

工作集分页的摘要数组只在一次读取期间属于当前读者。引擎最多复用两块空数组，每块最多 500 行。无论成功、取消或游标失败，归还前都会清空引用。报文与搜索结果不放入复用数组。

## 复验命令

以下命令在仓库根目录运行。Android 设备步骤仅对专用测试模拟器执行。建议先跑自动化回归，再手动导入商城样例。构建使用 JDK 21，沿用前一阶段的范围，跳过与本次查询无关的系统增强模块。

```sh
(cd engine && go vet ./... && go test -race -count=1 ./... && go test -cover ./internal/query)
(cd tools/axiom-mcp && go vet ./... && go test -race -count=1 ./...)
(cd engine && GOMAXPROCS=4 go test -run '^$' -bench '^(BenchmarkQuerySnapshot|BenchmarkReadWorkingSet)$' -benchmem -benchtime=500ms -count=3 .)
(cd engine && GOMAXPROCS=4 go test -run '^$' -bench '^BenchmarkQueryHistoryMaxFrames$' -benchmem -benchtime=1x .)
node --check engine/remote_web/app.js
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease :app:testDebugUnitTest :app:lintDebug -x :app:buildZygisk

adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w \
  -e class dev.axiomcap.CoreQueryTest,dev.axiomcap.CoreReadTest,dev.axiomcap.RemoteReadTest \
  dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

[CoreQueryTest](../../app/src/androidTest/java/dev/axiomcap/CoreQueryTest.kt)去掉新投影的分类字段，让[测试包内的 Kotlin 算法](../../app/src/androidTest/java/dev/axiomcap/FilterBaseline.kt)在相同摘要上独立计算。除商城样例外，还验证相同时间的乱序输入、IDN、含双连字符的子域、IPv6、保留编码的路径、空结果集、冻结筛选、预设跨会话应用和刷新竞争。1、80、500 条记录每次选择均只调用一次 JNI。这里单独计算快照筛选，全文检索与插件扫描各自生成输入结果。

[Go 集成测试](../../engine/read_query_test.go)覆盖超过 1,024 条的乱序存档、跨页并列、取消后恢复、旧帧派生字段、8 个读者并发时的会话隔离和三组超过 8 MiB 的交替分页。另有[授权测试](../../engine/remote_query_test.go)和 [MCP 映射测试](../../tools/axiom-mcp/main_test.go)核对查询条件、权限与引用。

<details>
<summary>扩大到 96 项 Android 回归的测试清单</summary>

在 Bash 中使用相同的测试 APK，先确认 `ANDROID_SERIAL` 指向专用测试模拟器。前 8 个类整类运行，其余按方法选择。[WorkspaceRedesignTest](../../app/src/androidTest/java/dev/axiomcap/WorkspaceRedesignTest.kt) 会导入商城样例，三项界面用例按唯一的「HAR · 2 个主机」标题点击。模拟器已有同名会话时，请改用干净的测试实例。

```bash
classes=(
  CoreQueryTest CoreReadTest RemoteReadTest ReviewTest
  SessionFileTest WorkspaceRedesignTest AnalysisTest CaptureControlsTest
  CaptureAppsTest#legacySettingsAndInvalidScopes
  CaptureAppsTest#rulesAndSessionScopeStayIndependentFromGuardAndGroupEdits
  WorkspaceTest#combinedFilterMatchesAcrossDimensions
  WorkspaceTest#protocolFiltersPreserveApplicationAndTransport
  WorkspaceTest#archiveDisplaysMessagesAndOriginalTrailers
  WorkspaceTest#exportPreservesHeadersInAllVersionsWithoutChangingArchive
  WorkspaceTest#coldStartSavedSessionSearchMatchesBeforeAndAfterOpen
  WorkspaceTest#blockedRecordMatches4xxAndDistinguishesLocalDelivery
  WorkspaceTest#previewNavigatesFilteredRowsAndReturnsToTheSameScrollPosition
  WorkspaceTest#archiveUpdatePreservesEvictedRecords
  WorkspaceTest#captureAndGuardHaveIndependentScopesAndRules
  PluginTest#businessTagsFollowTheSwitchOnExistingShopRecords
  PluginTest#tagSearchFiltersAndStatisticsUseTheSameRecords
  PluginTest#failedTagsAreNotCountedAsUntaggedOrNegativeMatches
  PluginTest#customTagsKeepTheirSourceAndCountEachRecordOnce
  PluginTest#tagScanIncludesOffscreenRowsBeyondTheOldCacheSize
  PluginTest#twoAnnotationsIndependentPanelsAndReport
  PluginTest#mixedRewriteOrderAndCoverage
)
tests=$(printf 'dev.axiomcap.%s,' "${classes[@]}")
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class "${tests%,}" \
  dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

AndroidJUnitRunner 在用例失败时也可能让 adb 正常退出。核对末尾的 `OK (96 tests)`，中断后重跑整组。

</details>

## 本次验证

2026-12-23，以 `4ba0f16` 为对照。使用内置商城和生成的测试记录，未接入真实流量。

- Go 引擎、查询包和 MCP 通过 `go vet` 和竞态检测。共 248 项顶层测试，另有 105 个子用例。`internal/query` 单包的语句覆盖率为 100%。查询包另以随机顺序重复 50 轮，重点集成用例带竞态检测重复 5 轮。
- `BenchmarkQueryHistoryMaxFrames` 在新引擎上对 150,000 条模拟存档交替执行最新、最早和最长耗时三种查询。每两个连续写入的时间相同，最长和最短耗时相邻。每种查询经过 146 次空页续扫，随后取得 1,875 页数据。总计 6,063 次请求，逐一核对了 450,000 个位置上的记录 ID 和每组最终计数。
- Android 的 5 项 JVM 测试通过。`lintDebug` 报告 0 个错误、5 条已有的版本提示。Debug、未签名 Release 和测试 APK 均构建成功。两个应用包分别包含 arm64-v8a 和 x86_64 的 Go 库，同一架构的库内容一致。ELF 加载段与 APK 内未压缩库均通过 16 KiB 对齐检查。共享期望只进入测试 APK。
- 两台 arm64 模拟器使用同一套最终 APK。API 31（4 KiB 页）和 API 37（16 KiB 页）各通过上列 96 项插桩测试。早期运行曾在切换页面时短暂无 Compose 根节点，[等待逻辑](../../app/src/androidTest/java/dev/axiomcap/ReviewTest.kt)已改为在原有超时内继续查找目标。API 31 联调后的同名样例干扰了三项点击测试，移出该样例后整组通过。API 37 曾在另一台模拟器退出时中断，该次未计入结果。
- Gradle 的 [Go 输入](../../app/build.gradle.kts)已递归匹配 `**/*.go`。先确认 `:app:buildEngine` 无需重建，再仅改动 `internal/query` 的三个实现文件。`--info` 逐个列出了变化的输入并重新构建。
- API 31 模拟器上，网页与本机 MCP stdio 分别配对，授权同一个商城会话。工作区退到后台后，Edge 和 MCP 都打开了上游 503、耗时 910 ms 的同一条记录，完整引用一致。工作集、已关闭存档各按每页两条核对。网页获准匹配全部五类字段，17 组结果均符合预期。MCP 只获准额外匹配正文，8 组可用条件的 ID、顺序、计数和该来源的版本均与网页一致，另 9 组收到 `forbidden`。
- 网页还通过表单验证了范围排除、时间边界、行内搜索、反向正则、无效输入和重置，320 至 1280 像素的五种视口均无页面横向溢出。测试结束后已关闭远程入口并撤销 ADB 转发。
- 按 JSON Schema 2020-12 编译 OpenAPI 中六个操作的请求和成功响应。对照 Go 和 MCP 的 31 个公开筛选字段，17 组商城输入通过，11 组无效输入被拒绝。
- MCP 1.1.0 在 macOS arm64 上实际运行。核对 stdio 发布的工具定义和参数绑定，17 组样例均可提交，8 种显式空值均在配对检查之前被拒绝。另交叉编译通过 macOS、Linux 和 Windows 的 x86_64 版本，未在这些目标环境运行。

以上范围限于本机和 ADB 回环。真机长时负载、熄屏待命、功耗和局域网连接仍需单独验证。

### 500 条记录的查询开销

在 Apple M5、macOS arm64、Go 1.26.5 上关闭模拟器后复测。用 `git archive 4ba0f16 engine` 取阶段 1 的引擎副本，在该副本和当前目录分别执行同一项 `BenchmarkReadWorkingSet`。另测当前实现的 `BenchmarkQuerySnapshot`。`GOMAXPROCS=4`，每组 500 ms、三轮，表中为各轮每操作均值的中位数。

| 操作 | 时间（µs） | 分配字节（B） | 分配次数 |
| --- | ---: | ---: | ---: |
| 阶段 1 工作集异常首页 | 52.83 | 106,702 | 1,021 |
| 2A 工作集异常首页 | 40.80 | 28,895 | 183 |
| 阶段 1 按引用查详情 | 17.86 | 6,343 | 10 |
| 2A 按引用查详情 | 18.28 | 6,344 | 10 |
| 2A 快照筛异常 | 10.92 | 16,284 | 23 |
| 2A 快照匹配目标范围、GET 和参数 | 41.20 | 36,271 | 39 |
| 2A 快照检索未命中的关键词 | 160.79 | 12,575 | 23 |

工作集基准命中 83 条，首页返回 80 条摘要。快照基准使用已发布的查询视图，包含条件解码和结果 JSON 编码，依次返回 83、500、0 个 ID。两项基准的返回内容不同。分配字节反映每次操作的累计分配，不能推算常驻内存。以上测量未包含 Android 跨 JNI、界面绘制或网络开销。

与阶段 1 对照，异常首页的单次耗时下降约 23%，分配量下降约 73%。详情读取多用 0.42 µs，分配次数相同。锁内直接将所需字段写入读者的数组，避免重复复制整条记录。摘要关键词匹配使用局部缓冲区，长路径、长备注和编码变长的 Unicode 字符仍按完整内容匹配。

同一环境的 150,000 条存档全量遍历单跑一次，三组查询合计 4.23 秒。计时包含首次建立内存索引、扫描、全局排序和全部分页，不含生成测试文件、HTTP 或 JNI。该数据量的首次结果需要多次续扫，不能将总时间当作首页时延。

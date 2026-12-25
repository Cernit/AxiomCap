# 阶段 2B · 统计和关联

[重构方案](CORE-REFACTOR.md) · [查询口径](CORE-QUERY.md) · [连接与授权](CORE-REMOTE.md) · [OpenAPI 3.1](remote-v1.yaml)

2026-12-23，基于 `d3a0932`。Android 工作区、应用内读取、Web 和 MCP 共用 [Go 统计](../../engine/internal/query/analysis.go)和[关联判定](../../engine/internal/query/relations.go)。统计的分母是指定来源里**完整的筛选命中集合**。关联查找覆盖同一来源的**整个授权会话**，这样即使列表只显示异常，也可以追查后续请求。

## 在商城样例里核对一次 503

按[回环连接步骤](CORE-REMOTE.md)导入内置商城示例，分别授权网页和 MCP 访问这个会话。为了核对站点、路由与关联，在手机的「额外查询权限」中勾选「应用、地址、参数与响应类型」。无需授予正文或请求头匹配权限。

1. 在 Android「分析」查看概览、耗时和站点。在网页选「已关闭存档」，不加筛选，点「分析全部命中」。MCP 先用 `capabilities` 确认 `records_analyze` 和 `targets`，再用 `sessions_list` 取得会话 ID。向 `records_analyze` 传入下例。

   ```json
   {
     "sessionId": "<会话 ID>",
     "source": "closedHistory",
     "filter": {"order": "newest"},
     "limit": 3
   }
   ```

   [共享期望](../../tools/fixtures/core/read-baseline.json)为 6 条记录、6 条 HTTP、1 条异常、2 个 Origin、3 条路由、P50 为 164 ms、P95 为 910 ms，时间跨度 2,004 ms。前三条耗时为 910、254、190 ms。`limit` 只控制示例数量。

2. 网页筛选上游 503，打开唯一记录，点「查看会话内关联」。MCP 用相同条件调用 `records_list`，将返回的引用和版本填入下例，调用 `records_analyze`。

   ```json
   {
     "sessionId": "<会话 ID>",
     "source": "closedHistory",
     "filter": {"upstreamCode": 503},
     "version": "<列表版本>",
     "ref": {
       "instanceId": "<实例 ID>",
       "sessionId": "<会话 ID>",
       "recordId": "<503 的记录 ID>"
     }
   }
   ```

   本次 `matched` 为 1，`report.relations.sameRoute.count` 为 3，`laterSameTarget.count` 为 1，`replays.count` 为 0。按 HAR 序号，关联候选为第 6、4、1 条，后续同目标请求是第 4 条。用该记录 ID 和外层的 `instanceId`、`sessionId` 组成新引用，带上同一 `source`、`version` 调用 `records_get`，应看到上游 200、254 ms。网页可以直接点示例 ID。相同请求目标和先后顺序不能证明业务重试。

## 统计口径

| 结果 | 取值和顺序 |
| --- | --- |
| 概览 | `http` 沿用 2A 分类，含离线明文。`failures` 统计全部命中中可确认的异常，包括非 HTTP 记录和重放。上游错误、gRPC 非零和指定失败状态沿用 [Outcome](../../engine/internal/query/query.go)。未知判定单列。消息与检查项只累加已有值，检查项为 0 不能证明已扫描。 |
| 瀑布和跨度 | 概览与分页读操作以全部 HTTP 为时间范围。Android 详细瀑布沿用有 Origin 和方法的请求集合。按开始时刻升序，同刻保留输入次序。跨度取每条开始时刻相对最早开始时刻的偏移，加非负耗时和非负等待后取最大值。 |
| 分位数和耗时排行 | 只计有计时、非模拟、无等待票据、上游码至少 200、状态为已完成或已修改、耗时非负的响应。使用 Duration，断点等待单独存放。零和重复值均保留。升序取第 ⌈样本数 × 百分比⌉ 项，无样本时三个耗时字段均为 null。排行按耗时倒序，同值保留筛选顺序，详细瀑布按时间线顺序打破并列。 |
| 站点和路由 | 仅统计存在原始 Origin 和方法的记录。路由按 Origin、方法和去查询串的原始编码路径区分，保留端口、编码斜杠和尾随斜杠。路由状态码使用交付优先的客户端码。站点图的最慢值保留原始最大耗时，接口 P95 和排行只用有效测量。 |
| 站点排序 | Android 按请求数降序，再按站点名或路径、方法排序。异常优先时先比异常数。接口时间线先比 P95 再比请求数，无样本排在计时为零之后。远程只允许匹配地址，用代表记录 ID 指代分组，按请求数降序、代表 ID 升序展示。 |
| 抓包诊断 | 排除独立重放。按已解析 HTTP、TLS 原因、非握手异常、未知应用、内容不完整和跳过动作等分组，可下钻。同一记录可属于多组。握手和透传按连接计，HTTP 按请求计。设备当前状态、证书和策略说明仍由 Android 提供。 |
| 关联 | 排除自身、等待票据及独立重放候选。原始 Origin 缺失时，双方都缺失才可回退到忽略大小写的主机、端口、协议名前缀。后续同目标再要求含查询串的原始路径相同、开始时间严格更晚，按开始时间升序。 |
| 重放关系 | 按同会话 Parent ID 沿父链和子链遍历，去重并防环。父记录已淘汰时仍可识别共用该父 ID 的兄弟节点。缺失中间节点时不按 URL 猜测上级。只列有父 ID 的成员，包含作为查询起点的重放。 |

## 读取、权限与覆盖

- [Android 适配](../../app/src/main/java/dev/axiomcap/CoreAnalysis.kt)向仅限 JNI 的 `snapshot_analyze` 提交增量视图版本、会话、有序 ID 和所需分析类型。概览、瀑布、站点、诊断或关联各用一次批量调用。筛选、全文和标签结果沿用 2A。按 ID 复用当前行对象，合并增量期间仍由 Go 分析正在显示的版本。失效时提示重新打开，详见[阶段 9 验收](CORE-REFACTOR.md#阶段-9-旧实现清理与发布验收)。Android 工作区只统计已加载的集合，读取整个关闭存档可用 [CoreReader.analyze](../../app/src/main/java/dev/axiomcap/CoreReader.kt)。
- [records_analyze](../../engine/read_analysis.go)接收同一份 `filter`，可传 `version` 固定列表版本。省略排序默认按最新在前。与详情相同，引用绑定实例和会话。只读操作不会打开存档到工作集或改变手机选择。现有客户端若未发现该操作，可继续使用列表和详情。
- [授权](../../engine/read_query.go)在扫描前检查。基本授权可看耗时、异常和诊断。只有 `targets` 授权可查看站点统计、未知应用组及按引用关联。未授权时省略相关字段，显式请求关联返回 `forbidden`。消息数需要 `messages`。远程不返回域名、路径、分组摘要键、TLS 原因原文、脚本输出或报文。关联和计数也可能让客户端推断内容。
- `limit` 默认 10，上限 20。各组 `count` 为全数，`ids` 为有限示例。排行及站点、路由示例也各受此限制。所有示例共用外层实例、会话、来源和版本。切换来源需要重新取版本。
- 工作集在采集锁内复制摘要，聚合在锁外进行。存档每批检查至多 1,024 帧、8 MiB 载荷，沿用旧帧字段派生、完整性检查和两项并发预算。各批的 `scanned`、`matched` 为累计值。有 `nextCursor` 时保持其他参数和时钟不变继续请求。只有末次返回 `report`。
- 未完成的存档分析只保留数值、分组标记、记录关系与固定长度的目标匹配键。进度按授权、版本、筛选、引用和示例上限隔离。最多三组，按来源记录总数合计预留至多 150,000 个位置，超出时淘汰最久未续扫的一组。游标每批更新，闲置两分钟过期。完成或撤销后释放。遇到 `cursor_expired` 或 `revision_conflict` 需重新发起分析。
- 检查 [覆盖字段](CORE-READ.md)。扫描结束仍可能有不可读帧、淘汰、漏记或未知异常状态。受损存档可以给出可读部分的报告，同时标明 `scanComplete: false` 和 `incomplete: true`。存在未知判定时报告也会标记 `incomplete`。未保留的记录可能改变统计或切断关联链。

## 复验

使用 JDK 21，在仓库根目录执行。Android 操作针对专用测试模拟器。

```sh
(cd engine && go vet ./... && go test -race -count=1 ./... && go test -cover ./internal/query)
(cd engine && GOMAXPROCS=4 go test -run '^$' -bench '^BenchmarkAnalysisHistoryMaxFrames$' -benchmem -benchtime=1x .)
(cd tools/axiom-mcp && go vet ./... && go test -race -count=1 ./...)
node --check engine/remote_web/app.js
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease :app:testDebugUnitTest :app:lintDebug -x :app:buildZygisk

adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w \
  -e class dev.axiomcap.CoreQueryTest,dev.axiomcap.CoreReadTest,dev.axiomcap.RemoteReadTest,dev.axiomcap.ReviewTest \
  dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

[纯函数测试](../../engine/internal/query/analysis_test.go)与[集成测试](../../engine/read_analysis_test.go)覆盖并列次序、零耗时、模拟、等待、缺失计时、诊断分组、父记录缺失和循环、两种来源、共享筛选、预算续扫、取消恢复和授权隔离。Android 用 [CoreReadTest](../../app/src/androidTest/java/dev/axiomcap/CoreReadTest.kt) 对照同快照结果，并在 [CoreQueryTest](../../app/src/androidTest/java/dev/axiomcap/CoreQueryTest.kt) 中对 1、80、500 条记录计数 JNI 调用。

## 本次验证

2026-12-23。使用内置商城和本地生成的数据，未接入真实流量。

- Go 引擎、查询包和 MCP 均通过 `go vet` 及 `go test -race -count=1`。查询包随机顺序重复 25 轮，语句覆盖率 100%。引擎的 9 项 `TestAnalysis` 集成测试另带竞态检测重复 5 轮，包含同时续用一个游标、撤销一个客户端后另一个继续读取的情况。
- 150,000 帧模拟存档基准用 Go 1.26.5、macOS arm64、Apple M5、`GOMAXPROCS=4` 运行。每轮 147 次调用，核对首条最慢请求、150,000 个计时样本、P50 为 75,000 ms、P95 为 142,500 ms、149,999 条同路由候选。最终一轮累计分配 411,611,184 B，包含读取和解析时的临时对象，不能用于推算峰值内存或真机耗电。
- 使用本机 Go 测试宿主加载商城，Edge 和 MCP 1.2.0 stdio 进程各自配对。工作集和关闭存档均核对了未筛选统计、503 引用和后续 200 的 254 ms 详情。网页在 320、360、768、980、1280 像素宽度下展开统计，未出现页面横向溢出。按 JSON Schema 2020-12 编译七项操作的请求和成功响应，校验了网页请求与响应、17 组共用查询输入和 6 组无效参数。
- JDK 21 构建 Debug、未签名 Release 和测试 APK，跳过独立的 `buildZygisk`。5 项 JVM 测试通过。离线 Lint 无错误，1 条 Gradle 版本提示。Debug 与 Release 的 arm64-v8a、x86_64 Go 库按架构逐一比对一致，ELF 加载段和 APK 内未压缩库均通过 16 KiB 对齐检查。
- Edge 另用 2,087 条合成记录核对分批分析。扫描进度依次为 1,024、2,048、2,087。末批统计给出 1 条异常、P50 为 1,044 ms、P95 为 1,983 ms。延迟下一次分析请求后点击取消，页面没有被旧结果重新填充。
- arm64 模拟器 API 31（4 KiB 页）和 API 37（16 KiB 页）分别通过 [2A 扩展清单](CORE-QUERY.md#复验命令)的 97 项插桩用例，包含新增的商城分析对照。优化存档排序分配并加强批量测试后，用最终 APK 在两台模拟器各复跑 21 项相关用例，全部通过。复跑包含前三个核心测试类、时间线、重放链、命名副本、站点地图、两项对比和两项历史分析用例。

以上验证覆盖本机测试宿主和模拟器。真机持续采集、峰值内存、功耗和网络切换仍需另测。可沿用关联结果中的引用和版本，继续[核对报文与差异](CORE-COMPARE.md)。

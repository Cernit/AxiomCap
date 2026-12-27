# 首批 Go 只读查询

[重构总方案](CORE-REFACTOR.md) · [验收矩阵](CORE-VALIDATION.md) · [性能基线](CORE-PERFORMANCE.md)

2026-12-23，基于 `f971719`。本次覆盖阶段 0 的离线行为基线和阶段 1 的进程内读路径。Android 插桩测试通过 [CoreReader](../../app/src/androidTest/java/dev/axiomcap/CoreReader.kt) 调用 Go。现有工作区仍由 `CapApp.refresh` 增量更新，继续保留本机打开会话、查看完整报文和编辑的入口。

**阶段 2A 更新**　[统一查询](CORE-QUERY.md)扩展了 `records_list.filter`、`capabilities.queryFields` 和覆盖信息。原有调用方式继续有效。

**关联与报文**　[阶段 2B](CORE-ANALYSIS.md)用同一会话和来源做统计与关联。[阶段 2C](CORE-COMPARE.md)用相同引用和列表版本读取报文、对比差异。`records_get` 继续只报告摘要和版本可用性。

## 从商城找一条 503

以下代码运行在 Android 插桩测试的协程中。`sessionId` 取自已导入的商城会话。示例适用于 6 条记录全部留在工作集的情况。

```kotlin
val reader = app.recordings.core
val source = CoreReader.Source.WORKING_SET
val page = reader.records(sessionId, source, CoreReader.Filter(upstreamCode = 503))
check(page.scanComplete && !page.incomplete && page.nextCursor == null)
val summary = page.items.single()
val detail = reader.record(summary.ref, source, page.version)
check(detail.summary.durationMs == 910L)
```

更换为 `CLOSED_HISTORY` 可以独立核对已关闭存档。两个来源的引用相同，数据版本各自校验。引用由 `instanceId`、`sessionId`、`recordId` 组成。应用进程重启后须重新发现实例和记录。

| 进程内操作 | 输入与结果 |
| --- | --- |
| `capabilities` | 返回引擎实例、操作和数据源、每页上限、工作集条数与权重上限 |
| `capture_status` | 返回实际模式、运行状态、调试采集会话和采集暂停状态。列表暂停仍由界面管理 |
| `sessions_list` | 按开始时间倒序列出可见会话。分开报告工作集条数、存档状态和已知存档条数 |
| `records_list` | 指定会话和数据源，按上游码、交付码、gRPC 状态、是否异常及固定毫秒区间筛选。多个条件同时成立才命中，时间左闭右开 |
| `records_get` | 指定引用和数据源，可带列表版本。返回摘要、等待时间、是否模拟及四种报文是否存在 |

[Go 读操作](../../engine/read_core.go)从宿主取得存储根目录。每台[已配对电脑](CORE-REMOTE.md)均可查看现有和新增会话。不同电脑的游标相互隔离，同一台电脑的网页和 MCP 可以并发读取相同存档。网络仅开放定义好的接口。列表返回摘要，报文预览按需使用 `records_inspect`，已保留的长正文用 `records_body` 逐页读取。

## 分页与完整性

- 每页默认和上限均为 80 条。下一页保留原条件与页大小，带上 `nextCursor`。本机保留最近 256 个游标，有效期 2 分钟。配对电脑、监听实例、数据源、条件或版本变化、缓存淘汰会使游标失效。收到 `cursor_expired` 后从首页重取，禁止接到旧列表末尾。详情版本不符返回 `revision_conflict`。
- [工作集](../../engine/read_records.go)只在锁内提取给定会话的字段和版本，按开始时间倒序，同一时间后插入者优先。`evicted` 仅在引擎仍跟踪该次采集时给出。500 条和 16 MiB 权重上限由所有会话共享。
- [抓包中快照](../../engine/read_live.go)通过记录队列中的标记取得已经完整写入的帧和正文边界，再按 ID 合并尚未写入的内存版本。索引构建在采集锁外完成。`session_get` 与 `records_list` 可共享同一个版本。流式 HTTP 在[独立进度视图](../../engine/read_stream.go)中发布已收到的预览与尚未写满的正文块。读取时只拼接连续的字节，排除与磁盘重叠的内容。覆盖范围和续读示例见[边抓边分析](CORE-MCP.md)。
- [存档](../../engine/read_history.go)对仅用旧状态和固定时间条件且未指定排序的请求，沿用 `recordPage` 的首次写入逆序。指定排序或新增筛选条件时，先扫描再全局排序。同一 ID 选择最后完整帧。指定 `closedHistory` 时，采集中和收尾中分别返回 `history_active` 和 `history_closing`。不会隐式调用 `recordOpen` 或切回工作集。旧 `recordPage` 的 `errors` 快速筛选口径保持不变。
- 旧索引只有优先交付码。精确查询校验记录帧，按需提取标量字段。单次最多检查 1,024 条记录、8 MiB 记录载荷。冷索引另需读取固定长度帧头，最多索引 150,000 帧。并发冷读共用一次索引构建。新入口的存档操作与工作集全文检索共用两个并发名额，超出返回 `busy`。
- Go 在构建索引、等待和扫描时检查上下文取消。JNI 读请求的 Go 上下文超时为 5 秒。Kotlin 在 IO 线程执行同步 JNI 调用，取消协程不能直接中断正在运行的 Go 调用。
- `total` 是当前数据源可定位的行数。`matched`、`scanned` 和 `unreadable` 是本次查询已知的累计数量。`scanComplete` 表示是否已检查完所有可定位记录且无损坏缺口。**空页仍可能有下一页**。有 `nextCursor` 时继续读取，即使扫描已完成也可能仍有缓存命中待取。
- `incomplete` 标明已知覆盖缺口，包括淘汰、存档损坏、漏记或异常判定资料不足。`recordingMissed` 和 `bodyMisses` 分别表示未写入的记录更新和正文段。未知计数不补零。`partial` 表示记录自身不完整。`isFailure` 无法判断时为 `null`，不匹配 `true` 或 `false`，由 `unknownFailures` 计数。
- [缓存](../../engine/recording_cache.go)只保留一个文件的帧索引和最多六组查询的命中位置。每组最多 150,000 个 32 位位置。阶段 2A 将待排序的时间和数值键也计入预算，位置与键数组的预留总额为 9,000,000 字节。按近期使用淘汰，空闲 2 分钟后失效。旧索引快筛和精确查询使用独立的键。取消扫描不会发布未完成的本页进度。

## 离线复验

[共享期望](../../tools/fixtures/core/read-baseline.json)以 [shop.har](../../tools/shop.har) 中从 1 开始的序号映射随机 ID。第 3 条为 503，耗时 910 ms。同路由候选为第 6、4、1 条。只有第 4 条时间更晚且请求目标含查询串完全相同，返回 200，耗时 254 ms。现有证据不足以认定是业务重试。路由与分位数的正式迁移留在阶段 2。

```sh
cd engine
go vet ./...
go test -race -count=1 -run '^TestRead[A-Z]' .
go test -race -count=1 ./...
GOMAXPROCS=4 go test -run '^$' -bench '^BenchmarkRecording/(Alternate|Filtered)' -benchmem -benchtime=700ms -count=3 .
```

在工程根目录构建。以下命令只安装到 `ANDROID_SERIAL` 指定的独立 arm64 测试模拟器，跳过独立系统模块。

```sh
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest -Paxiom.abis=arm64-v8a -x :app:buildZygisk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w -e class dev.axiomcap.CoreReadTest dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

[Android 对照测试](../../app/src/androidTest/java/dev/axiomcap/CoreReadTest.kt)使用真实 JNI、HAR 导入、Kotlin 筛选与增量刷新。Go 侧分别见[基线](../../engine/read_baseline_test.go)、[读操作](../../engine/read_core_test.go)和[存档边界](../../engine/read_history_test.go)。

### 本次结果

- `go vet` 通过。Go 全量竞态检测通过 219 个顶层测试，其中本次新增 18 个。包括冷索引取消、跨页变更、损坏恢复、并发写入和多条件缓存失效。
- Android 的 5 个本地单元测试、Debug Lint 与 Debug / Release 构建通过。两种构建都包含 arm64-v8a 和 x86_64 的 Go 库。共享期望只打进测试 APK。构建跳过 `buildZygisk`，未验证系统增强模式。
- Android 12（API 31，4 KiB 页）和 Android 17（API 37，16 KiB 页）两台独立 arm64 模拟器各通过相同的 40 项 Android 插桩测试。包含新增的 5 项 `CoreReadTest`、[验收矩阵](CORE-VALIDATION.md)中的 24 项，以及会话导入导出、归档更新、标注、历史分析和对比等 11 项回归。
- 500 条实时记录占满工作集时，新读操作查存档和取详情后仍有 500 条，顺序、版本、淘汰数及手机选择不变。Go 反例测试中显式执行 `recordOpen` 会将其中 6 条换成存档记录，实时记录剩 494 条。

### 存档快筛复测

在 Apple M5、macOS arm64、Go 1.26.5 上，对 `f971719` 的引擎副本只补入相同的[基准文件](../../engine/recording_bench_test.go)，与此次实现分别运行三轮。20,000 条普通记录加一条大正文，预热后取每轮每页均值的中位数。每页 80 条，按顺序轮换 `items`、`items/`、`/items`。

| `recordPage` 条件 | 原版耗时 | 本次耗时 | 本次每页累计分配 |
| --- | ---: | ---: | ---: |
| 固定 | 0.243 ms | 0.249 ms | 约 86 KiB |
| 两组轮换 | 53.312 ms | 0.242 ms | 约 86 KiB |
| 三组轮换 | 53.095 ms | 0.240 ms | 约 86 KiB |

该基准只衡量旧索引快筛的热页访问。精确状态补读、冷索引、JNI、手机转发和耗电均不在计时内。

### 待命实验

首批进程内实现没有新增网络监听。后续[远程只读](CORE-REMOTE.md)单独记录模拟器结果。未采集、采集中、停采后的真机待命、熄屏重连及授权撤销均未测。后续按[验收矩阵](CORE-VALIDATION.md)单独验证。

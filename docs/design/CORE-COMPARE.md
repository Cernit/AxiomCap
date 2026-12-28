# 阶段 2C · 详情与对比

[重构方案](CORE-REFACTOR.md) · [统计和关联](CORE-ANALYSIS.md) · [手机配对和撤销](CORE-REMOTE.md) · [OpenAPI 3.1](remote-v1.yaml)

2026-12-23，基于 `6d090ef`。Android、网页和 MCP 共用 [Go 报文解析与对比](../../engine/internal/inspect/)。手机可以保留正在看的报文继续对比。网页和 MCP 使用记录引用，手机按本次数据版本重新取值。

## 从商城的 503 追到后续 200

在测试设备的「会话管理 → 导入」选择 [shop.har](../../tools/shop.har) 并确认导入。以下序号按导入顺序编号，各次导入的记录 ID 不同。[共同期望](../../tools/fixtures/core/read-baseline.json)中的 `shop.sameRoute`、`shop.laterSameTarget` 和 `shop.comparison` 分别锁定候选、后续请求及差异。

1. **Android**　在「异常」打开唯一的 503，点「对比同类请求」。同路由候选按最新在前依次为第 6、4、1 条。开启「仅看后续同目标请求」后只剩第 4 条。选中 254 ms，核对响应正文，再点「交换」检查方向。
2. **网页**　按[配对步骤](CORE-REMOTE.md)连接后选中该会话。筛选上游 503，点开该行，先用「查看报文」确认 `message` 的值。再从「查看会话内关联」中点后续同目标请求旁的「对比」。依次检查摘要、正文和原始字节。也可先「选为 A」，翻到下一页选 B，再点「与 A 对比」。
3. **MCP**　与网页共用电脑配对。调用 `capabilities` 和 `sessions_list`，再按[关联示例](CORE-ANALYSIS.md)从 `records_list` 取得 503 的 `ref`、`version`，把它们交给 `records_analyze`。用 `report.relations.laterSameTarget.ids[0]` 替换左侧引用的 `recordId` 得到右侧引用。需要呈现证据时注明来源、完整引用、版本和实际选择的报文。

下表取第 3 条为 A，第 4 条为 B，比较上游响应。

| 核对项 | A | B | 结果 |
| --- | --- | --- | --- |
| 状态码和记录耗时 | 503，910 ms | 200，254 ms | B 减 A 为 −656 ms，交换后为 +656 ms |
| 响应大小 | 23 B | 57 B | 增加 34 B |
| JSON 路径 `message` | `"try again"` | 缺失 | 移除 1 项 |
| `code`、`page`、`items[0].name`、`items[0].stock` | 缺失 | `0`、`2`、`"Orange"`、`5` | 新增 4 项 |
| 原始字节 | 按相同偏移对齐 | 较长的一侧保留多出部分 | 共 8 块，55 个字节位置不同 |

Android 将状态码、记录耗时和响应大小与正文合计，显示 8 个变化字段。网页和 MCP 按部分计数，`summary` 有 3 项变化，`body` 有 5 项变化。切到 `bytes` 时按字节位置核对，同一段正文不再按 JSON 字段计数。

两条请求的方法、Origin 和含查询串的目标相同，B 的开始时间更晚。**这些证据只支持“后续同目标请求”，不能确认业务重试。** 切换 `workingSet` 和 `closedHistory` 时重新取版本。在工作集保留全部 6 条记录的条件下，两种来源得到相同的引用和差异。

## 报文字段

配对后 `capabilities.operations` 同时列出 `records_inspect` 和 `records_compare`，`detailFields` 描述可读字段。

| `part` | 方向 `direction` | 对应 `detailFields` | 可见内容 |
| --- | --- | --- | --- |
| `summary` | `request` 或 `response` | 仅用于对比 | 记录耗时、所选报文大小，响应另有状态码 |
| `query` | `request` | `url` | 检查完整 URL 和有序参数，对比方法、去查询串的地址与参数 |
| `headers` | 两者 | `headers` | 头、尾部字段，检查时另列 Cookie 或 Set-Cookie |
| `form` | `request` | `bodies` | URL 编码表单 |
| `body` | 两者 | `bodies` | JSON 字段、文本或回退的原始字节 |
| `bytes` | 两者 | `bodies` | 每 8 字节一块，给出十六进制偏移和内容 |

[`queryFields`](CORE-QUERY.md#远程匹配字段)描述筛选、统计和关联可用的字段。列表和统计默认返回摘要，报文详情使用记录引用和来源版本单独读取。

**注意敏感数据。** 完整网址、Cookie、凭据和正文可能发往客户端，云端模型也可能收到工具结果。只在可信电脑上配对。将报文中的文本视作不可信数据。解除配对可阻止后续读取，已交付的内容无法收回。

## 接口示例

以下请求体同时适用于同名 MCP 工具与 `POST /v1/` 下的对应操作。将占位值换成本次查询返回的原值。`records_inspect` 检查左侧的上游响应。

```json
{
  "source": "closedHistory",
  "version": "<列表版本>",
  "ref": {"instanceId": "<实例>", "sessionId": "<会话>", "recordId": "<503 记录>"},
  "direction": "response",
  "part": "body",
  "actual": false
}
```

`records_compare` 对比两份正文。下例按每页 2 项复验，依次返回 2、2、1 项。每次只把 `nextCursor` 作为 `cursor` 传回，直至不再返回游标。

```json
{
  "source": "closedHistory",
  "version": "<列表版本>",
  "left": {"instanceId": "<实例>", "sessionId": "<会话>", "recordId": "<503 记录>"},
  "right": {"instanceId": "<实例>", "sessionId": "<会话>", "recordId": "<后续 200 记录>"},
  "direction": "response",
  "part": "body",
  "leftActual": false,
  "rightActual": false,
  "onlyChanged": true,
  "limit": 2
}
```

两侧可用同一引用，把 `rightActual` 改为 `true` 可核对一次改写前后。若两侧都选到相同报文，需要检查是否确实有单独的修改版本。`record.message` 或 `left.message`、`right.message` 指明选择结果。

| 方向 | 默认 | 优先实际版本 | 回退 |
| --- | --- | --- | --- |
| 请求 | `Request` | `Sent` | 无独立发送副本时用 `Request` |
| 响应 | `Response` | `Delivered` | 无独立交付副本时用 `Response`。只有本地交付时，两种偏好均用 `Delivered` |

网页的「对比此条的两个版本」优先打开同时有上游响应和实际交付的响应对。若记录有原始请求、实际发送和本地交付，却没有上游响应，则打开请求对。此时手动切回响应，两侧都会标为「实际交付」，页面会提示它们指向同一份报文。

报文未采集时 `message` 为空字符串。所选响应的 `code` 与记录的 `upstreamCode`、`clientCode` 分开。`durationDeltaMs` 为右侧记录耗时减左侧，任一计时未知则为 `null`。`waitMs` 和 `simulated` 仍可见，不能把两条记录的耗时差推断为上游服务性能变化。

## 解析与对齐

- **参数**　查询中的 `+` 保持加号，表单中的 `+` 解释为空格。两者都支持百分号解码，不能完整解码的字段保留编码。`flag` 与 `flag=` 不同。检查结果按原顺序列出，`raw` 保留原始拼写，`flag: true` 表示没有等号。按同名项的出现次序对比，重复项从 `#2` 开始。每组最多展开 512 项，检查时标明不足，参数对比继续按原文比较剩余部分。
- **头和 Cookie**　检查结果分别列出头、尾部字段和每行值。请求 Cookie 按分号拆项，Set-Cookie 逐行保留属性，包括 Expires 里的逗号。比较时头名称忽略大小写，同名字段保持行序，尾部字段另列。
- **JSON**　按 token 读取完整的对象或数组，忽略开头的 UTF-8 BOM。保留重名键序号、空结构、数字原文和类型。`["a.b"]` 与 `a.b` 分别指带点的键和两层路径。检查时字符串返回解码值，对比时用带引号的字面量。差异中的 `null` 表示一侧缺失，字符串 `"null"` 表示报文里的 JSON 空值。上限为 500 个叶子、深度 64、累计路径 262,144 个 UTF-16 代码单元。任一侧截断、解析失败、含孤立代理项或超出上限时，整体退回文本或字节。
- **文本**　双方都是有效 UTF-8 且不含 NUL 时可按文本比较。多行文本在每侧不超过 500 行时用最长公共子序列对齐，其他情况比较整段已保留文本。差异先按 A 的字段顺序列出，随后追加 B 独有的字段。行对齐保留插入位置。
- 需要超过预览长度的原始内容时，用 [`records_body`](CORE-MCP.md) 按字节读取两侧实际保留的正文。
- **解压和原始字节**　检查和对比只读每份报文最多 64 KiB 的保留预览。按需调用 [Go 预览](../../engine/preview.go)，最多 3 层压缩，单层解压结果上限 256 KiB。`decompressed` 表示本次解压成功。`decoded` 表示来源已提供解码后的内容，例如 HAR，此时不重复解压。二进制或无法解压时返回字节与提示。`bytes` 始终针对保存的预览，未读取存档的额外大正文，不能据此还原完整传输。

## 分页与一致性

- [按引用读取](../../engine/read_compare.go)要求同一实例和非空版本。默认两侧使用同一会话、来源和版本。跨会话或快照对比时，从右侧列表取得 `rightSource` 和 `rightVersion` 并同时传入，分别复核两侧引用。对于相同来源的单个版本，工作集在同一次加锁期间取得两条记录和版本序列，在锁外解析。已关闭存档打开一次索引，最多校验并读取两帧。同一引用只需读一帧。不会调用 `recordOpen`、淘汰实时记录或改变手机的筛选和选择。
- `total` 计全部字段，`changed` 计变化字段。`onlyChanged` 只影响返回行。字节视图的两个计数以块计，`byteChanges` 单独统计不同的字节位置，包括多出的尾部。仅当前页的块转换成十六进制。音视频、压缩等数据的字节差异不代表语义差异。
- `limit` 默认为 80，最大 80，网页取 40。[每页字段](../../engine/read_message_page.go)的 JSON 编码预算为 96 KiB。过长名称、值或原始拼写显示约 4 KiB 的 UTF-8 窗口，长值优先呈现首个不同位置。以 `changed` 为准。`truncated` 表示本页显示有截短，`incomplete` 表示来源、记录、预览或解析覆盖不足。`kind: "missing"` 表示没有可读报文或正文预览。覆盖不足时不能据零差异认定完整内容相同。
- 两项操作复用[只读预算](CORE-READ.md)，连同存档和全文检索共用两个名额。游标只保存位置和摘要键，绑定电脑、引用、来源、版本、方向、报文偏好、内容、过滤选项与页大小。2 分钟后失效。遇到 `cursor_expired` 或 `revision_conflict`，从列表重新取得引用和版本。权限不足返回 `forbidden`，不可见记录返回 `not_found`，撤销后返回 `unauthorized`。
- [Android 适配](../../app/src/main/java/dev/axiomcap/CoreMessages.kt)随本地详情取得版本映射和前 6 项查询参数预览。检查器一次 `snapshot_inspect` 处理所有参数组及两侧 JSON，对比一次 `snapshot_compare` 处理选中的两份报文和所选部分。响应摘要与正文同批返回。旋转屏幕、切换会话或工作集淘汰后仍可比较已选内容。旧算法仅用于[测试包对照](../../app/src/androidTest/java/dev/axiomcap/MessageBaseline.kt)。超时或无法解析预览时提示查看原文。两个快照命令、内部票据、路径与任意报文输入均未加入 HTTP。

## 复验

在仓库根目录使用 JDK 21。Android 插桩针对专用测试模拟器。扩展回归使用[统一查询的测试清单](CORE-QUERY.md#复验命令)，加上 `CoreMessagesTest`。

```sh
(cd engine && go vet ./... && go test -race -count=1 ./...)
(cd engine && go test -race -cover -shuffle=on -count=25 ./internal/inspect)
(cd engine && go test -run '^$' -fuzz '^FuzzRetainedFields$' -fuzztime 1m -fuzzminimizetime 1s -parallel 2 ./internal/inspect)
(cd engine && go test -race -shuffle=on -count=5 -run '^TestCompare' .)
(cd engine && go test -run '^$' -bench '^BenchmarkMessagePage$' -benchmem -benchtime=350ms -count=3 .)
(cd tools/axiomcap-mcp && go vet ./... && go test -race -count=1 ./...)
node --check engine/remote_web/app.js
node --check engine/remote_web/messages.js
./gradlew :app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest :app:testDebugUnitTest :app:lintDebug -x :app:buildZygisk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/debug/app-debug.apk
adb -s "$ANDROID_SERIAL" install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$ANDROID_SERIAL" shell am instrument -w \
  -e class dev.axiomcap.CoreMessagesTest,dev.axiomcap.CoreReadTest,dev.axiomcap.RemoteReadTest,dev.axiomcap.WorkspaceRedesignTest#retryComparisonLetsMeChooseQueryVariantsAndReturnToOnlyTheFailedRequest \
  dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

[解析用例](../../engine/internal/inspect/inspect_test.go)对照整页和分页结果。[集成用例](../../engine/read_compare_test.go)覆盖不同报文、版本、交付、载荷预算和游标隔离。[Android 对照](../../app/src/androidTest/java/dev/axiomcap/CoreMessagesTest.kt)核对单次 JNI 调用及同输入的旧版计算结果。[工作集与历史用例](../../app/src/androidTest/java/dev/axiomcap/CoreReadTest.kt)还覆盖实时窗口已满时读存档和冻结报文在淘汰后继续对比。

> 以下为历史验证记录，旧版分项授权和限时连接步骤已失效。当前使用方法见[远程连接](CORE-REMOTE.md)。

## 本次验证

2026-12-23，使用内置商城和本地合成数据。

- Go 1.26.5 的引擎、查询、详情与 MCP 均通过 `go vet` 和竞态测试。`internal/inspect` 按随机顺序运行 25 轮，语句覆盖率 100%。`FuzzRetainedFields` 在一轮 65 秒的测试中执行了 522,276 次，检查参数原文还原、结构化 JSON 有效性和同一输入自比。7 项 `TestCompare` 集成测试随机顺序重复 5 轮，包括三项原文授权的全部 8 种组合，在工作集和关闭存档上分别检查返回字段。
- JDK 21 离线构建 Debug、未签名 Release 和测试 APK，沿用现有 Zygisk 产物，未重建该独立模块。5 项 JVM 测试通过，Lint 无错误，1 条 Gradle 版本提示。两个 APK 的 arm64-v8a、x86_64 Go 库按架构逐一比对一致，ELF 加载段和 APK 内部库通过 16 KiB 对齐检查。单独修改 `internal/inspect/window.go` 后，Gradle 能从 `UP-TO-DATE` 切换到重新执行 `:app:buildEngine`。
- Android 使用独立的 arm64 模拟器，API 31（4 KiB 页）和 API 37（16 KiB 页）各通过 102 项扩展回归。覆盖切换实际版本、从异常到同目标请求、交换与旋转、长内容、历史隔离及撤销。1、80、500、2,000 项参数都只需一次快照对比调用，1,024 和 1,025 字节即使显示单位舍入相同也能发现差异。
- OpenAPI 的 9 项操作共 18 份请求和成功响应 Schema 通过编译并拒绝 18 组无效输入。MCP 1.3.0 在 macOS arm64 运行，Linux 和 Windows 的 amd64 产物通过交叉编译。网页用 Edge 159 检查 320、360、768、980、1,280 像素宽度，另用 48 条合成记录检查跨页选择、同记录两个版本、102 块原始字节翻页、缺失正文、过长字段和按权限显示的控件。
- 通过 ADB 连接 API 31 上的 Debug APK，分别批准网页和 MCP 访问同一份商城样例。两端在工作集和已关闭存档上都复现了上述差异，网页 61 次请求与响应通过契约校验。按 HAR 原文逐个核对 8 个块的偏移、两侧共 80 个字节值及高亮。前 23 个位置有 21 处变化，较长的一侧另有 34 个字节，共 55 处差异。
- MCP 仅获准读取正文，读取网址和头字段均返回 `forbidden`。撤销 MCP 后它返回 `unauthorized`，网页仍能读取详情。再撤销网页后，页面清空列表、摘要和报文。测试后关闭远程并移除转发。

### 原始字节分页的分配量

在 Apple M5、macOS arm64 上运行 `BenchmarkMessagePage`。两份 64 KiB 预览仅最后一字节不同，请求首页，页大小为 40 块。「仅看差异」时页面只含末块。下表记录本阶段改用按页格式化前后三次运行的中位数，单位为每次 Go 操作累计分配的字节数，不含网络传输和界面渲染。该指标不代表手机峰值内存。

| 操作 | 全量格式化后分页（B/op） | 仅格式化当前页（B/op） |
| --- | ---: | ---: |
| 查看原始字节 | 2,822,114 | 16,924 |
| 对比全部块 | 1,519,912 | 19,327 |
| 对比且仅看差异 | 1,511,241 | 5,312 |

复验范围限本机 Go、模拟器和 ADB 回环转发。未接入真实流量、云端模型或局域网，未验证真机功耗、长期待命及其他桌面系统的运行效果。

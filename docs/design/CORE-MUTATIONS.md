# 阶段 5 · 标注、文件、断点与重放

[重构方案](CORE-REFACTOR.md) · [配对和 ADB 转发](CORE-REMOTE.md) · [OpenAPI 1.10.0](remote-v1.yaml) · [18 组请求与响应样例](remote-v1-mutations.json) · [验收矩阵](CORE-VALIDATION.md)

[完成配对](CORE-REMOTE.md)后，网页、MCP 和 CLI 可通过 ADB 回环或[局域网 HTTPS](CORE-LAN.md)使用相同的操作。手机的「远程连接 → 变更记录」可查看结果。

**已配对电脑可以直接修改标注、导入或删除会话、修改类型库、处置断点和重放请求。** 手机自动执行，无逐次审批。删除、上传和重放可能产生不可撤销的影响，务必在客户端核对目标。

[隔离设备测试](../../tools/phase7/README.md)覆盖同一电脑从网页和 MCP 并发处理同一断点，并在断线后按操作 ID 查询重放结果。

## 一次操作怎样完成

1. 先读 `capabilities.operations`，只使用已列出的动作。用 `sessions_list` 和 `records_list` 获取会话和选区。`version` 固定数据源及其当前内容，`revision` 固定工作集的一行，`schema_list.revision` 固定类型库。三者用途不同。不要在客户端计算版本或跨电脑复用行版本。
2. 对一次明确的意图生成一个随机 `operationId`，长度 16–64，字符为字母、数字、下划线或连字符。用 `POST /v1/<操作名>` 或同名 MCP 工具提交。[样例](remote-v1-mutations.json)中的 ID、版本和时间仅供说明，各例可独立阅读。实测时必须换用当前客户端实际读到的值。
3. `preparing` 表示准备计划，`pending` 表示等待手机自动执行，`executing` 表示已经开始。等待时只调用 `operations_get`，例如 `{"operationId":"sample-operation-06"}`。同一台电脑最多有一个排队或执行中的计划，标注单独处理。排队最长两分钟，输入文件或断点更早失效时按其截止时间处理。
4. 手机宿主经 JNI 取走任务，Go 在真正执行时复查记录版本、目标和影响范围。过期、解除配对、文件替换或目标改变均会使尚未执行的计划失效。
5. `succeeded` 表示动作完成。重放完成仅表示收到了完整 HTTP 结果，业务状态需查看子记录。`failed` 和 `expired` 分别表示失败和过期。`outcome_unknown` 表示可能已产生外部影响，无法确认最终结果。**断线或结果未知时禁止自动重发。** 使用原操作 ID 查询结果。解除配对、监听重启或进程退出会清除临时回执。

同一台电脑的采集和变更共用操作 ID。同一个 ID 和相同参数返回原状态，重复使用 ID 提交不同动作或参数会冲突。每台电脑最多登记 256 个变更，终态回执保留 30 分钟后可回收。`files_stage` 使用专门的 `uploadId` 和字节偏移。配置操作见[配置契约](CORE-CONFIG.md)。

## 手机端怎样接续

[Android 宿主](../../app/src/main/java/dev/axiomcap/CoreMutations.kt)处理文件选择、表单、确认和展示。[Go 核心](../../engine/mutation_local.go)区分本机进程与各台配对电脑。下表的 JNI 命令和宿主字段仅在手机内使用。网页和 MCP 只能调用下一节的公开操作。

文件、类型库、删除和重放的预览返回 `operationId` 和 `expiresMs`。确认时将原 ID 放入 `Token`，按原参数提交。核心只为预览保留校验摘要、目标引用和影响摘要。预览最长有效两分钟，待提交和已过期的预览最多 32 份，空间不足优先清理过期或最早的预览。每进程最多 512 份回执，执行中的操作不会被清理，终态保留 30 分钟。手机通过 `operations_get` 的 `Read` 传入 `{"operationId":"sample-operation-06"}` 查询自己的回执。换进程后原回执失效。

| 手机入口 | 提交内容与返回 | 执行前的检查 |
| --- | --- | --- |
| `records_annotate` | `Read` 提交本机生成的操作 ID、会话、来源和选区。工作集用 `workingSet`，本机长会话列表用 `session`。`revision` 使用本机 `RowVersion` 的十进制字符串。返回 `count`、`changed` | 每批最多 500 条。逐行校验同一会话、版本及重复项，再整批写入。已移出内存的记录直接追加存档版本。存档写入无法确认时保留工作集结果，回执为 `outcome_unknown` |
| `sessionImportPreview` → `sessionImport` | `Action` 取 `json`、`har`、`http` 或 `https`。每次交付新读取句柄。预览返回 `Count`、`Cached`、`Bytes`、`Evictions`，成功返回 `sessionId`。单报文还有 `recordId` | 流式复读并写入临时存档，复查原始协议、文件摘要和将移出工作集的记录及版本。单条 HTTP 上限 1 MiB，HAR 512 MiB，JSON 8 GiB |
| `practiceOpen` → `practiceClose` | Android 在「分析 → 练习」从安装包载入三份离线记录。练习期间的本地读取和标注携带本次练习的 `Practice` 标识 | 在独立内存中解析，不发布到历史或真实工作集。退出时按标识释放本次数据，过期操作不能访问新练习 |
| `sessionExportPreview` → `sessionExport` | `Read` 传会话、格式、有序 `recordIds` 或 `wholeSource: true` 和导出选项。预览返回 `source`、`Count`、`bytes`、`Marks`。成功后 `state` 为 `succeeded` | 本机 `sessionList` 和 `sessionSelection` 按有序编号读取完整列表或选区。抓包中固定已写入的位置和最新内存版本，停止后读取已关闭的存档。其他调用仍按存档或工作集选择单一来源。复核来源版本和文件全部字节后才打开目标 |
| `schemaChangePreview` → `schemaChange` | `Action` 取 `import`、`select`、`remove`，带 `ExpectedRevision` 和 `Files` 或分组 `ID`。预览含 `BaseRevision`、`Groups`，成功返回 `revision` | 再读输入，核对文件、分组和库版本，提交前复核授权。预览不改变已启用的库 |
| `sessionDeletePreview` → `sessionDelete` | `Session` 指定会话。预览返回 `workingSetCount`、`historyCount` 与 `damaged`。成功后手机清除对应视图、重发标签和原记录引用 | 核对活动、写入、等待和重放状态，比较同一组记录版本、时间标记、目录和文件元数据。正文文件原地替换也会使旧确认失效 |
| `editorBuild` → `resolve` | `Session`、`ID`、`Rev`、本机票据和 `Read` 中的操作 ID、`stage`。`Action` 取「原样放行」「已终止」或「修改放行」，仅修改时附 `Edit`。可按 ID 查 `pending_resolve` 终态 | 复查后端、等待阶段、票据、原期限和编辑内容。每个等待项只允许一次决定 |
| `editorBuild` → `replayPreview` → `replay` | 绑定 `Session`、`ID`、`Rev`、`Edit`。预览显示 `Method`、`URL`、`Bytes`、`Evictions` 与受影响会话。提交返回子记录 `ID` | 再取来源并校验资格、编辑内容和淘汰集合。拿到子记录时可能仍在执行。按原操作 ID 查最终结果，连接异常时保留子记录引用 |
| [重发器](REPEATER.md)沿用上面三个步骤 | 空白请求用 `Action=composeInSession` 指定当前或已载入的本地会话，或用 `Action=compose` 进入引擎分配的临时会话。两者均无来源 ID。已有来源用 `Action=repeater` 并提供完整引用 | 确认摘要绑定会话、标签标识、来源和请求。提交时重新核对范围和会话，删除、切换或清空后不会自动改投其他会话。首次确认后才发布记录 |
| `replayCancel` | `Token` 为本机已提交的操作 ID | 取消该次等待，保留记录和回执。服务端可能已收到请求，不能据此判断未执行或自动重试 |

**文件交付**　`Path` 是宿主提供的私有根目录，文件选择器的 URI 留在 Android。预览的 `Comments` 和 `Marks` 表示可选的备注与时间标记数量，写入时按 `includeComments` 决定是否附带。导出先流式写入应用私有的匿名临时文件，需要约一份输出文件大小的可用空间。核对成功后，仅获得执行权的那一次提交能请求目标写入句柄。过期、源文件变化或重复回调都不会重新打开并截断目标。目标已打开后发生写入或关闭错误，应核对文件，不能自动重写。

**编辑与重发标签**　`editorBuild` 从 `Read` 接收方法、网址、状态码、头字段和正文。Go 保留重复头、原始尾部字段和不可编辑的二进制正文，移除由传输层生成的字段。正文与头部（含尾部字段）各限 64 KiB。手机最多打开 12 个重发标签。未发送的修改只保留在打开的编辑器和标签内。已保存会话的重发列表只另记原记录 ID 和标签 ID。网页和 MCP 都无法读取未提交内容。

## 操作与影响

下表每个操作名都对应 [JSON 样例](remote-v1-mutations.json)中的 `operation`。`request` 是完整请求体，`response` 是返回对象。

| 操作 | 关键输入和成功结果 | 可用范围及核对重点 |
| --- | --- | --- |
| `records_annotate` | `targets` 中每条提供 `recordId`、`revision`。结果返回 `count` 和实际改动数 `changed` | 仅 `workingSet`，一次 1–500 条。遗漏字段保留，空串清除。色标可批量修改，备注限单条、最多 500 个 Unicode 码点。任一行缺失或过期都不改动整批 |
| `files_stage` | 每个文件固定 `uploadId`、`name`、`size`，从 `offset: 0` 开始发送 Base64 `data`。返回 `fileId`、`next`、`size`、`expiresMs` | 只接受文件名。按 `next` 续传，已写字节不能替换。`next == size` 才可导入 |
| `session_import` | 提交已完成的 `fileId`，成功后返回新 `sessionId` | 支持 AxiomCap JSON（`.axcap`、`.json`）8 GiB、HAR 512 MiB 和单条离线 HTTP（`.http`、`.https`）1 MiB。完成后新会话直接可见，释放上传文件 |
| `session_export` | 提交 `source`、列表 `version`、`format` 和范围。完成后返回 `fileId` 与初始截止时间 `fileExpiresMs` | 必须明确选用非空 `recordIds` 或 `wholeSource: true`，后者忽略筛选。支持工作集、抓包中快照和已关闭存档，导出内容见下文 |
| `files_read` | 用导出返回的 `fileId`、`offset` 获取 Base64 `data`。按 `next` 读取至 `size`，以最新的 `expiresMs` 为准 | 仅发起导出的电脑可以下载。不能读取上传文件、任意路径、其他电脑的文件或已过期文件。下载后的副本无法收回 |
| `session_delete` | `instanceId` 和 `sessionId`，预览工作集及存档数量 | 删除整个会话及其本机正文、标注和重发列表。活动会话、写入收尾、等待或重放中不可删除。审批后目标变化须重新核对 |
| `schema_list` | `{}` 返回 `revision`、`active` 和 `groups` | 只提供类型库摘要，不返回描述文件。以下三项变更需提交 `expectedRevision` |
| `schema_import` | 提交 `fileIds`，成功后启用对应分组并返回新版本 | 1–32 个 .proto 合计最多 512 KiB，或一个 .protoset 最多 2 MiB。预览只编译和校验。最多保留 16 组、合计 8 MiB |
| `schema_select` | 提交 `groupId`，成功返回 `revision` | 必须显式指定分组。空串停用用户类型。影响手机上的 Protobuf 解码 |
| `schema_remove` | 提交非空 `groupId`，成功返回 `revision` | 移除当前分组也会停用它。不会修改已保存的会话 |
| `pending_resolve` | `records_get.pending` 提供 `stage` 和 `deadlineMs`。提交 `ref`、`source`、`revision`、原 `stage` 及 `decision` | 只在当前调试抓包的 VPN 或 Root 代理后端使用。仅支持原样放行 `pass` 或终止 `abort`。同一等待项最多接受一个决定 |
| `records_replay` | 提交 `ref`、`source`、`revision` 和 `replayVariants` 中的 `request` 或 `sent`。发送后 `recordId` 是子记录，`sourceRecordId` 是来源 | 只使用完整且符合条件的工作集请求。手机核对方法、目标、版本、正文长度和可能的淘汰。重复发送可能产生外部影响 |
| `operations_get` | 用原 `operationId` 查询本次连接中的受理状态和终态 | 采集控制仍返回带 `status` 的控制结果。记录变更返回 `MutationResult`。未查到结果不代表未执行 |

### 判断断点和重放是否可用

先读 `records_get`。仅当详情提供 `pending` 时才能处置断点。重放只能使用 `replayVariants` 列出的版本。请直接使用接口给出的可用性信息。

- `pendingUnavailable` 区分非等待项、阶段或版本已变、等待到期、会话已失效、忙碌和不支持的来源。重新获取记录不会延长等待期限。
- `replayUnavailable` 区分只读导入、请求仍在处理、无请求、正文不完整、协议升级和尚不支持的来源。`closed_history` 表示读取的是已关闭存档，`live_history` 表示抓包中快照。两种操作都需要当前工作集引用。

### 导出与文件约束

手机和配对客户端共用[导入校验](../../engine/file_import.go)和[导出数据源选择](../../engine/file_export.go)。手机选区只要有一条记录尚未保存，就从工作集按原顺序重新取整组选区。配对客户端指定存档和版本后，缺少记录或版本变化都会返回错误。预览和提交使用同一个[导出实现](../../engine/mutation_export.go)，[手机端](../../engine/mutation_local_export.go)核对暂存内容后才打开目标文档。

- **网址和头字段**。两种格式都包含网址和头字段。原始头字段可能含 Cookie 和凭据。关闭 `includeQuery` 仅移除请求地址的查询串，无法清除头字段、正文和其他业务数据中的敏感内容。
- **可选内容**。配对客户端默认不附查询串、正文或备注。用 `includeBodies` 和 `includeComments` 选择是否附加正文与备注。HAR 默认使用原始请求与上游响应，`actual: true` 优先实际发出与交付。HAR 只保留可表示的 HTTP 交换。
- **AxiomCap JSON**。保存所有已保留的报文版本、色标与检查结果。时间标记要求包含备注，且导出覆盖完整的已关闭存档。手机「导出当前列表」由 Go 核对是否覆盖完整存档。手工选区即使恰好选中全部记录也不附时间标记。手机和配对电脑的导入、导出上限一致，JSON 为 8 GiB，HAR 为 512 MiB。两种格式均支持最多 15 万条、原始请求和响应正文各 64 MiB。工作集仍受 500 条和 16 MiB 限制。
- **变更后的内存**。导入和重放均模拟工作集淘汰，执行前核对相同记录和版本。等待项不会被淘汰。重放响应到达时若空间不足，宁可让该子记录离开工作集，也不会扩大原计划的淘汰范围。记录能否从历史读回取决于该会话是否已启用并成功写入存档。

### 文件传输与手机存储

- **分块传输**　每块最多 192 KiB 原始数据，`size`、`offset`、`next` 和预览中的 `bytes` 使用 64 位字节数。每台电脑的上传、下载分开计算，每个方向最多同时暂存 32 个文件，合计 8 GiB。同一电脑的网页和 MCP 共用额度，上传按声明的整份文件大小计入。
- **文件有效期**　每次成功上传或下载一块，手机把该文件的截止时间延至 30 分钟后。读取文件进行预览或导入期间暂停回收，读取结束后重新计时。成功导入后立即释放上传文件，导出文件可在到期前重复下载。解除配对或关闭监听时释放相关文件。配对码和排队任务各自的截止时间保持不变。
- **手机存储**　[空间检查](../../engine/transfer_space.go)会扣除其他传输尚未写入的预留量，并留出 64 MiB。上传按声明大小检查，导出按预览的实际字节数检查，导入另算新存档的记录、索引、正文和必要的排序副本。已写入的上传文件已计入磁盘用量。长任务会在执行前和分块写入期间复查。空间不足时清理未完成的输出，保留原有会话。
- **长任务**　会话预览超过一秒时可能先返回 `preparing`。继续用同一个 `operationId` 查询 `operations_get`，手机会自动处理。排队的两分钟从预览完成后计算。
- **文件访问**　客户端只传字节和当前连接的文件引用，不传路径、文件描述符、内部引擎命令、票据、`Original` 或任意重放目标。客户端各自保留未提交的编辑。

## 失败与审计

| 返回 | 后续动作 |
| --- | --- |
| `invalid_argument`、`unsupported_scope` | 检查格式、字段、长度、选区、数据来源与报文完整性。空选区不能退回全量导出 |
| `unauthorized`、`forbidden`、`needs_device_action` | 核对配对、请求来源和设备状态。重新配对后旧引用与回执失效 |
| `revision_conflict`、`confirmation_expired`、`stale_session` | 重新读取版本、目标和影响范围，重新取得用户意图后用新 ID 提交 |
| `not_found` | 目标已移除、不可见、文件尚未完成或引用失效。查不到操作结果时先在手机核实 |
| `storage_low` | 手机的可用空间不足。请为暂存文件、新存档和 64 MiB 余量腾出空间。分块上传失败时重新上传。若已完成上传且确认导入失败，可在文件有效期内用原 `fileId` 和新的 `operationId` 重试导入 |
| `history_active`、`history_closing`、`history_damaged`、`storage_failed` | 核对会话是否仍在采集、收尾或存储失败。查看本机记录，不能声称已经持久化 |
| `busy`、`timeout`、`internal_error` 或连接中断 | 等待、检查配额和连接。对已发送的写操作先查询原 ID，不能重发来探测结果 |
| `outcome_unknown` | 可能已发出请求，或工作集已修改但无法确认存档写入。检查子记录、目标系统或存档，由用户决定下一步 |

手机「远程连接 → 变更记录」展示本进程最近 64 条变更终态，区分本机和不同电脑。记录包括时间、电脑名称与配对标识、操作 ID、动作、目标引用、数量、结果和错误码。审计不持久化，不含密钥、备注、报文和文件内容。解除配对可阻止尚未执行的操作，无法撤回已发送的请求和已交付的副本。

## 复验

1. 按[配对步骤](CORE-REMOTE.md)连接，从「历史会话 → 导入」选择 [shop.har](../../tools/shop.har) 并确认导入。网页与 MCP 读取同一行。网页写入备注，MCP 用旧 `revision` 更新，预期发生版本冲突。重读详情后可以看到新备注。
2. 网页选一条记录导出 HAR，从 MCP 读取同一文件并核对仅含该条。换另一台电脑访问此 `fileId` 应失败。导入已暂存的商城文件，检查新会话是否直接可见。
3. 使用独立测试目录导入一组类型。在另一端停用后，旧版本的移除操作不能生效。修改测试会话的一条备注，使用旧版本提交删除应被拒绝。
4. 用下方测试内的模拟等待项并发提交放行与终止，只能有一个成功。重放仅使用测试内的本机 HTTP 回环服务。分别验证断线后查询、相同 ID 重发、上游已接收后断开连接三种情形。核对服务实际收到的请求数和子记录 ID。

```sh
(cd engine && go vet ./... && go test -race -count=1 -shuffle=on ./...)
# 分别测量 JSON 和 HAR 预览的每次分配量。样本含 200 条记录，正文共 12.5 MiB。
(cd engine && GOMAXPROCS=4 go test -run '^$' -bench '^BenchmarkPreviewWorkingSet$' -benchmem -benchtime=8x -count=5 .)
(cd tools/axiomcap-mcp && go vet ./... && go test -race -count=1 -shuffle=on ./...)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease :app:testDebugUnitTest :app:lintDebug -x :app:buildZygisk
```

[Android 核心测试](../../app/src/androidTest/java/dev/axiomcap/CoreMutationsTest.kt)使用独立临时目录和回环服务。[手机界面测试](../../app/src/androidTest/java/dev/axiomcap/RemoteReadTest.kt)覆盖配对、标注与自动执行删除。请使用隔离测试设备。

<details>
<summary>Android 回归范围与复跑方法</summary>

在隔离测试环境中预先安装匹配的 Debug 和测试 APK。下例使用常规测试包名，`ANDROID_SERIAL` 指向测试模拟器。独立包改用对应的测试包名，测试类仍以 `dev.axiomcap.` 开头。前五个类即真机执行的无界面范围。

```sh
classes=$(sed 's/^/dev.axiomcap./' <<'TESTS' | paste -sd, -
CoreMutationsTest
CoreReadTest
CoreMessagesTest
CoreQueryTest
SessionFileTest
WorkspaceDomainsTest
WorkspaceSettingsTest
RemoteReadTest#pairOnceForAnnotationsAndAutomaticDelete
RemoteReadTest#approveOnPhoneThenReadAfterClosingWorkspace
ProtobufTest
ReviewTest
WorkspaceRedesignTest
WorkspaceTest#replayCopyAndCompare
WorkspaceTest#expiredBreakpointPreservesUnsentText
WorkspaceTest#archiveDisplaysMessagesAndOriginalTrailers
WorkspaceTest#exportPreservesHeadersInAllVersionsWithoutChangingArchive
WorkspaceTest#archiveUpdatePreservesEvictedRecords
AnalysisTest#annotationFilterArchiveAndExport
AnalysisTest#savedDraftFromHomeSendsOnlyAfterConfirmationAndReturnsToItsSession
AnalysisTest#draftLimitsPreserveOtherEditsAndEvictionClearsExcerpts
AnalysisTest#independentFormDraftsSurviveSwitchAndOnlyResetTheirOwnSource
AnalysisTest#singleTapExportsOriginalResponseAndRequestBytes
AnalysisTest#partialResponseExplainsTheSavedLengthBeforeExport
WorkflowTest#importDecodedMultiplexedExchanges
WorkflowTest#archiveReloadAndIndependentReplay
PluginTest#onlyExplicitRecheckReadsAnImportedSession
WorkspaceTest#coldStartSavedSessionSearchMatchesBeforeAndAfterOpen
AnalysisTest#searchAndInspectUseTheMatchingEditedVersion
AnalysisTest#binaryResponseDiffKeepsSummaryAsText
AnalysisTest#compareIndependentRecordsAndSwitchBetweenRepresentations
AnalysisTest#archivedImageUsesVerifiedTailWithoutExtendingTheRawPreview
AnalysisTest#searchOpensTheMatchedStreamMessageAndResponseHeaders
TESTS
)
adb -s "${ANDROID_SERIAL:?}" shell am instrument -w -e class "$classes" \
  dev.axiomcap.test/androidx.test.runner.AndroidJUnitRunner
```

核对运行器末行的通过数量和是否跳过。仅凭 ADB 退出码无法判断所有用例都通过。

</details>

> 以下为历史验证记录，旧版分项授权和限时连接步骤已失效。当前使用方法见[远程连接](CORE-REMOTE.md)。

## 阶段 5 收尾复验

2026-12-24，以 `4cb1740` 为起点。使用独立应用 ID、临时目录、商城样例、合成等待项和本机 HTTP 回环服务。未启用真实业务抓包、断点或重放。

| 环境 | 本轮结果 |
| --- | --- |
| Go 引擎和 MCP | 两个模块通过 `go vet` 和乱序竞态检测，引擎 343 项顶层测试，MCP 3 组，无失败或跳过。另选 17 项手机操作、并发、撤权和替换用例重复 12 轮通过 |
| 契约 | OpenAPI 3.1 校验通过，共 33 条路径。17 种操作的 96 组实测请求与响应、18 组文档样例通过 JSON Schema 校验。另验未声明字段、空值和私有字段拒绝。[MCP 往返测试](../../tools/axiomcap-mcp/mutations_test.go)逐例核对实际转发的参数、结构化结果和 HTTP 请求次数，重复 12 轮通过 |
| 网页与 MCP | Edge 159 与 MCP 1.10.0 经 ADB 转发连接同一隔离应用。跨端标注冲突、分块文件传输、类型库版本、删除、撤权和重新配对通过。网页断线后按 ID 取回结果，MCP 重复同一操作得到相同子记录。两次独立确认对应回环服务两次收件 |
| 并发处置 | Go 测试进程中，网页和 MCP 对同一模拟等待项分别申请放行和终止。并发确认只有一方成功，重复提交没有第二次处置 |
| Android 构建 | 常规包名的 Debug、测试 APK、未签名 Release 构建通过，检查包名、arm64-v8a 和 x86_64 的 16 KiB 对齐及临时宿主排除。5 项单元测试通过。Lint 为 0 错误、6 条既有警告，涉及依赖版本和偏好编辑器用法。跳过独立 Zygisk 模块 |
| Android 12 模拟器 | Pixel 6，API 31，88 项全部通过。含变更确认、取消、旧确认拒绝、重复回调、文件内容、跨会话草稿、历史搜索及报文对比 |
| Android 15 真机 | PME110，API 35。独立包运行 27 项无界面测试全部通过。界面批次因系统清理任务中断，未计入通过项。已卸载两个测试包，清理临时日志，保留原有安装 |
| Android 17 模拟器 | Pixel 10，API 37，16 KiB 内存页。并行运行时另一台模拟器关闭后共享网络服务中断，宿主模拟器进程退出。单独冷启动后重新执行完整的 88 项，全部通过，无跳过 |

仓库内可重跑[本机文件、回执与并发测试](../../engine/mutation_local_test.go)、[编辑与重放测试](../../engine/mutation_local_traffic_test.go)、[Android 文件测试](../../app/src/androidTest/java/dev/axiomcap/SessionFileTest.kt)和[历史页与文件选择器测试](../../app/src/androidTest/java/dev/axiomcap/WorkspaceRedesignTest.kt)。浏览器联合验证使用隔离测试宿主，常规 APK 不包含该宿主。

## 初次接入验证（2026-12-24）

以下结果对应 `08bb73b` 之后的首次远端接入，保留当时的接口版本与测试范围。

| 环境 | 结果 |
| --- | --- |
| Go 引擎和 MCP | 两个模块均通过 `go vet` 和乱序竞态测试。引擎 328 项顶层测试、MCP 2 组测试，无失败或跳过。另选 10 项并发、替换和去重用例重复 12 轮通过。 |
| HTTP 和 MCP 契约 | OpenAPI 3.1 校验通过。核对 33 条路径和全部引用。来自 17 种操作的 93 组实测请求与响应、16 组文档样例通过 JSON Schema 校验。 |
| 浏览器与 MCP | Edge 159 与本地 MCP 1.9.0 经 ADB 转发接入同一隔离实例。实测跨端标注冲突、选区导出、分块导入、类型库变更、拒绝与确认删除、撤销和重新配对。断线后网页只查结果，MCP 用原操作 ID 取回同一条重放子记录的 ID。两次独立批准的重放只到达回环服务两次。 |
| 断点竞争 | 在 Go 测试进程中创建等待项，网页申请放行，MCP 申请终止。并发消费手机侧的确认，只有一个决定生效，重试未再次处置。 |
| Android 构建 | 常规包名下的 Debug、测试 APK 和未签名 Release 均构建成功。核对 arm64-v8a、x86_64 和 16 KiB 对齐。5 项单元测试通过。Lint 为 0 错误、6 条既有警告，涉及版本更新提示及偏好编辑器用法。独立 Zygisk 模块未构建。 |
| Android 12 模拟器 | API 31 的 81 项回归通过，覆盖现有读取、标注、编辑草稿、重放、会话文件、类型库、设置和远程连接。 |
| Android 15 真机 | API 35 独立应用 ID 下，29 项核心与文件等测试、3 项界面测试通过。系统阻止测试框架从后台打开页面时，用 ADB 在前台启动隔离应用，未更改系统权限。测试完成后已卸载两个临时包，删除设备上的临时测试日志，保留原安装。 |
| Android 17 模拟器 | API 37、16 KiB 内存页。首轮 79 项实际执行通过，两项待命测试因通知权限跳过。只在临时模拟器上为测试包授予通知权限，补跑两项并增加六项正文导出、存档、编辑后搜索及观察模式测试，均通过。共 87 项。 |

[批量标注验证](../../engine/mutation_annotation_test.go)、[文件传输验证](../../engine/mutation_files_test.go)、[类型库与删除验证](../../engine/mutation_schema_test.go)、[断点和重放验证](../../engine/mutation_traffic_test.go)以及 [MCP 工具验证](../../tools/axiomcap-mcp/mutations_test.go)可在仓库内重跑。浏览器与 MCP 的联合验证使用临时测试宿主，常规 APK 不包含该宿主。测试仅使用合成数据、商城样例和回环服务，未连接云端模型，未对真实业务流量执行断点或重放。

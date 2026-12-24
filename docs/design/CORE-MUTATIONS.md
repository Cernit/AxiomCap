# 阶段 5 · 标注、文件、断点与重放

[重构方案](CORE-REFACTOR.md) · [配对和 ADB 转发](CORE-REMOTE.md) · [OpenAPI 1.9.0](remote-v1.yaml) · [16 组请求与响应样例](remote-v1-mutations.json) · [验收矩阵](CORE-VALIDATION.md)

基于 `08bb73b`。网页和 MCP 继续通过手机回环接口工作。进入「工具 → 远程连接」，分别核对网页和 MCP 的配对码，在「标注、文件与处置」选取需要的权限。所有新增权限默认关闭。更换客户端、操作或会话范围需要重新配对。

**授权标注后可以立即读写工作集的色标与备注。** 其余影响会话、类型库或流量的变更，需要在手机的「核对变更申请」中逐次确认。临时上传、读取类型库、下载已批准的导出文件无需再次确认。只想查备注时，可单独授权「报文读取与对比 → 标记颜色和备注原文」即 `detailFields.notes`。`queryFields.annotations` 仍然只允许匹配。

## 一次申请怎样完成

1. 先读 `capabilities.operations`，只使用已列出的动作。用 `sessions_list` 和 `records_list` 获取授权会话和选区。`version` 固定数据源及其当前内容，`revision` 固定工作集的一行，`schema_list.revision` 固定类型库。三者用途不同。不要在客户端计算版本或跨授权复用行版本。
2. 对一次明确的意图生成一个随机 `operationId`，长度 16–64，字符为字母、数字、下划线或连字符。用 `POST /v1/<操作名>` 或同名 MCP 工具提交。[样例](remote-v1-mutations.json)中的 ID、版本和时间仅供说明，各例可独立阅读。实测时必须换用当前客户端实际读到的值。
3. `preparing` 表示准备预览，`pending` 等待用户批准，`executing` 表示已开始执行。等待时只调用 `operations_get`，例如 `{"operationId":"sample-operation-06"}`，值换成原操作 ID。每端同时最多一份待审或执行中的变更申请，标注单独进行。确认最长保留两分钟，到授权、输入文件或等待项的原截止时间为止，以最早者为准。
4. 手机查看申请方、目标、报文版本、范围及后果。一次性确认标识只交给本机 JNI。确认时 Go 重新获取源记录、校验权限和版本并复查影响范围。过期、撤销、文件替换或目标改变均不能沿用旧确认。断点申请被拒绝时，等待项仍遵守原有期限。
5. `succeeded` 表示本次动作完成。重放完成只说明收到了完整的 HTTP 结果，业务状态请看新记录。`failed`、`rejected`、`expired` 分别表示失败、手机拒绝和过期。`outcome_unknown` 表示已发生或可能发生外部影响，无法确认最终结果。**断线或结果未知时禁止自动重发。** 保留原授权与操作 ID 查结果。网页用同一标签页「重新连接」，MCP 保留原进程。撤销、窗口关闭、应用进程退出或换一份授权后无法查询原操作。

同一授权下，采集控制和本阶段操作共用操作 ID 命名空间。已受理的同一动作和参数返回原状态，即使目标已删除也不会重复执行。复用 ID 更换动作或参数会冲突。每份授权最多登记 256 个本阶段操作，达到上限时保持已有结果可查。`files_stage` 使用专门的 `uploadId` 和字节偏移。配置的确认与查询仍按[阶段 4](CORE-CONFIG.md)处理。

手机本地的标注与重放通过 JNI 提交记录引用和行版本。本地请求独立去重，进程内保留 30 分钟，最多 512 条。已提交的相同 ID 与参数可取回原结果或重放子记录 ID。手机处置断点时还需匹配当前会话、记录和一次性票据。

## 操作、授权与影响

下表每个操作名都对应 [JSON 样例](remote-v1-mutations.json)中的 `operation`。`request` 是完整请求体，`response` 是返回对象。除文件分块和查询外，客户端还需对应的单项操作授权。会话操作必须使用获准的会话。

| 操作 | 关键输入和成功结果 | 可用范围及核对重点 |
| --- | --- | --- |
| `records_annotate` | `targets` 中每条提供 `recordId`、`revision`。结果返回 `count` 和实际改动数 `changed` | 仅 `workingSet`，一次 1–500 条。遗漏字段保留，空串清除。色标可批量修改，备注限单条、最多 500 个 Unicode 码点。任一行缺失或过期都不改动整批 |
| `files_stage` | 每个文件固定 `uploadId`、`name`、`size`，从 `offset: 0` 开始发送 Base64 `data`。返回 `fileId`、`next`、`size`、`expiresMs` | 需对应的会话或类型库导入授权。只接受文件名。按 `next` 续传，已写字节不能替换。`next == size` 才可申请导入 |
| `session_import` | 提交已完成的 `fileId`，预览条数、字节数、跳过、不完整和淘汰数。确认后返回新 `sessionId` | 支持 HAR、AxiomCap JSON 和 .axcap。手机展示文件摘要及预计移出的会话。淘汰涉及未授权会话时拒绝。导入的新会话不自动共享 |
| `session_export` | 提交 `source`、列表 `version`、`format` 和范围。完成后返回 `fileId` 与 `fileExpiresMs` | 必须明确选用非空 `recordIds` 或 `wholeSource: true`，后者忽略筛选。支持工作集与已关闭存档，具体权限见下文 |
| `files_read` | 用导出返回的 `fileId`、`offset` 获取 Base64 `data`。按 `next` 读取至 `size` | 仅原导出授权可以下载。不能读取上传文件、任意路径、其他客户端的文件或已过期文件。下载后的副本无法收回 |
| `session_delete` | `instanceId` 和 `sessionId`，预览工作集及存档数量 | 删除整个会话及其本机正文、标注和对应草稿。活动会话、写入收尾、等待或重放中不可删除。审批后目标变化须重新核对 |
| `schema_list` | `{}` 返回 `revision`、`active` 和 `groups` | 单独授权后可查类型库摘要，不返回描述文件。以下三项还需各自的变更授权，并提交 `expectedRevision` |
| `schema_import` | 提交 `fileIds`，确认后启用对应分组并返回新版本 | 1–32 个 .proto 合计最多 512 KiB，或一个 .protoset 最多 2 MiB。预览只编译和校验。最多保留 16 组、合计 8 MiB |
| `schema_select` | 提交 `groupId`，成功返回 `revision` | 必须显式指定分组。空串停用用户类型。影响手机上的 Protobuf 解码 |
| `schema_remove` | 提交非空 `groupId`，成功返回 `revision` | 移除当前分组也会停用它。不会修改已保存的会话 |
| `pending_resolve` | `records_get.pending` 提供 `stage` 和 `deadlineMs`。提交 `ref`、`source`、`revision`、原 `stage` 及 `decision` | 只在当前调试抓包的 VPN 或 Root 代理后端使用。仅支持原样放行 `pass` 或终止 `abort`。同一等待项最多接受一个决定 |
| `records_replay` | 提交 `ref`、`source`、`revision` 和 `replayVariants` 中的 `request` 或 `sent`。发送后 `recordId` 是子记录，`sourceRecordId` 是来源 | 另需 `url`、`headers` 和 `bodies`。只使用完整且符合条件的工作集请求。手机核对方法、目标、版本、正文长度和可能的淘汰。重复发送可能产生外部影响 |
| `operations_get` | 用原 `operationId` 查询本次授权下的受理状态和终态 | 采集控制仍返回带 `status` 的控制结果。记录变更返回 `MutationResult`。未查到结果不代表未执行 |

### 导出与文件约束

- **网址和头字段**。两种格式都需 `url` 和 `headers`。原始头字段可能含 Cookie 和凭据。关闭 `includeQuery` 仅移除请求地址的查询串，无法清除头字段、正文和其他业务数据中的敏感内容。
- **可选内容**。默认不附查询串、正文或备注。`includeBodies` 另需 `bodies`，`includeComments` 另需 `notes`。HAR 默认使用原始请求与上游响应，`actual: true` 优先实际发出与交付。HAR 只保留可表示的 HTTP 交换，最多 500 条、16 MiB。
- **AxiomCap JSON**。保存所有已保留的报文版本、色标与检查结果，另需 `notes` 和 `checks`，正文开启时另需 `messages`。只在完整的已关闭存档按全量导出且包含备注时附时间标记。存档可能包含大于正文预览的内容，导出文件也可能超过手机重新导入的记录或正文上限。
- **引用与配额**。每块最多 192 KiB 原始数据。单份授权的上传和下载各最多 32 个引用、合计各 32 MiB。文件引用最长存活五分钟，撤销或关闭时释放。输入由安卓文档选择器或客户端选择文件，远端只传字节和授权内引用。HTTP 不接受本机路径、FD、内部引擎命令、票据、`Original` 或任意重放目标。客户端不共享未提交的草稿。
- **变更后的内存**。导入和重放均模拟工作集淘汰，确认前后核对相同记录和版本。等待项不会被淘汰。重放响应到达时若空间不足，宁可让该子记录离开工作集，也不会扩大已批准的淘汰范围。记录能否从历史读回取决于该会话是否已启用并成功写入存档。

## 失败与审计

| 返回 | 后续动作 |
| --- | --- |
| `invalid_argument`、`unsupported_scope` | 检查格式、字段、长度、选区、数据来源与报文完整性。空选区不能退回全量导出 |
| `unauthorized`、`forbidden`、`needs_device_action` | 在手机核对本次授权、字段和当前状态。重新配对后旧引用与操作不会转移 |
| `revision_conflict`、`confirmation_expired`、`stale_session` | 重新读取版本、目标和影响范围，重新取得用户意图后用新 ID 提交 |
| `not_found` | 目标已移除、不可见、文件尚未完成或引用失效。查不到操作结果时先在手机核实 |
| `history_active`、`history_closing`、`history_damaged`、`storage_failed` | 核对会话是否仍在采集、收尾或存储失败。查看本机记录，不能声称已经持久化 |
| `busy`、`timeout`、`internal_error` 或连接中断 | 等待、检查配额和连接。对已发送的写操作先查询原 ID，不能重发来探测结果 |
| `outcome_unknown` | 可能已发出请求，或工作集已修改但无法确认存档写入。检查子记录、目标系统或存档，由用户决定下一步 |

手机「远程连接 → 变更记录」展示本进程最近 64 条已登记的变更终态。关闭监听后仍可在手机查看。记录时间、客户端及授权标识、操作 ID、动作、适用的目标引用与数量、结果和错误码。只读请求、分块、格式或授权检查阶段拒绝的输入不单列为变更。审计不持久化，不保存访问令牌、确认标识、备注、报文、文件内容或编辑草稿。撤销会阻止未执行的申请，已发送的请求和已交付的副本不能撤回。

## 复验

1. 按[配对步骤](CORE-REMOTE.md)导入内置商城样例，分别授权网页与 MCP。先只给网页标注权限，确认另一端的 `records_get` 看不到备注。重新配对 MCP 并授予所需权限后两端读取同一行。网页写备注，MCP 用旧 `revision` 批量修改，确认整批冲突。刷新后批量改色，原备注应保留。
2. 网页选一条记录申请 HAR 导出。确认前不能下载，手机核对完整 ID 后批准，文件仅含该条。再用其他授权读取相同 `fileId` 应失败。用已暂存的商城文件申请导入，确认后新会话仍需另行授权。
3. 使用独立测试目录导入一组类型。在另一端停用后，旧版本的移除申请不能生效。对测试会话先申请删除，再修改其中一条备注，旧确认应失败。重新审批前可明确拒绝并查看终态。
4. 用下方测试内的模拟等待项并发提交放行与终止，只能有一个成功。重放仅使用测试内的本机 HTTP 回环服务。分别验证断线后查询、相同 ID 重发、上游已接收后断开连接三种情形。核对服务实际收到的请求数和子记录 ID。

```sh
(cd engine && go vet ./... && go test -race -count=1 -shuffle=on ./...)
(cd tools/axiom-mcp && go vet ./... && go test -race -count=1 ./...)
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease :app:testDebugUnitTest :app:lintDebug -x :app:buildZygisk
```

[Android 核心测试](../../app/src/androidTest/java/dev/axiomcap/CoreMutationsTest.kt)使用独立临时目录和回环服务。[手机界面测试](../../app/src/androidTest/java/dev/axiomcap/RemoteReadTest.kt)覆盖授权、接收网页标注、拒绝和确认删除。运行安装及仪器测试时使用独立测试包或无用户数据的测试设备。

## 2026-12-24 验证记录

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

[批量标注验证](../../engine/mutation_annotation_test.go)、[文件传输验证](../../engine/mutation_files_test.go)、[类型库与删除验证](../../engine/mutation_schema_test.go)、[断点和重放验证](../../engine/mutation_traffic_test.go)以及 [MCP 工具验证](../../tools/axiom-mcp/mutations_test.go)可在仓库内重跑。浏览器与 MCP 的联合验证使用临时测试宿主，常规 APK 不包含该宿主。测试仅使用合成数据、商城样例和回环服务，未连接云端模型，未对真实业务流量执行断点或重放。

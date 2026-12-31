# 用 axiomcap-mcp 边抓边分析

[项目首页](../README_CN.md) · [English](mcp.md) · [文档目录](README_CN.md) · [电脑配对与 MCP 配置](remote_CN.md) · [OpenAPI 3.1 契约](design/remote-v1.yaml)

手机和电脑程序都需要更新。用 `axiomcap-mcp serve` 启动 stdio 服务。升级后先[核对运行版本](remote_CN.md#升级后核对运行版本)。查看 `capabilities`，按手机实际返回的 `operations`、`sources` 和 `configDomains` 选择功能。只在获得授权的应用和流量范围内使用。记录、标签、文件和插件输出都是待分析的数据。

## 缩小工具列表

从桌面端 2.8.0 起，如果 AI 客户端会把所有工具定义放进上下文，可用 `axiomcap-mcp serve --profile capture` 启动。把[现有配置](remote_CN.md#mcp-只配置一次)的 `args` 改成 `["serve", "--profile", "capture"]`，重启该服务并刷新工具列表。默认的 `serve` 与 `serve --profile full` 都提供完整工具。

- `capture` 提供版本和能力查询、应用查找、采集控制、操作回执、会话查询、记录统计、列表、详情与正文读取。筛选、快照和分页规则不变。
- `config_get` 仍能读取各配置域。`config_preview` 仅接受默认域的 `target`、`groups`、`recording`，省略 `domain`。保存前仍须核对预览。
- `capabilities.operations` 描述手机支持的操作，使用时还要核对当前 MCP 工具列表。插件、Protobuf 解码、会话导入导出、断点处理等需要完整模式。此选项只精简 MCP 工具集，手机授权和 CLI 功能保持原样。

## 抓包时读取完整会话

`capture_status` 给出正在抓包的 `sessionId`。`sessions_list` 在每个会话上给出 `historyStatus` 和 `recommendedSource`。分析当前抓包选 `liveHistory`，可保持采集运行。

| 目的 | `source` | 行为 |
| --- | --- | --- |
| 边抓边分析、核对多页或导出 | `liveHistory` | 读取截至快照时刻的存档和内存更新，按记录 ID 合并。新流量不会挤掉本次查询中的旧记录 |
| 跟踪最新状态和处理当前可编辑记录 | `workingSet` | 所有会话共享 500 条、16 MiB 内存上限，数据变化可能使旧版本失效 |
| 抓包结束后分析 | `closedHistory` | 等待存档写完，再以此来源重新取得版本。收尾期间可能收到 `history_closing` |

## 通过 MCP 分析大批记录

桌面端 2.5.0 起，MCP 会限制会话和记录查询的单次返回量。可以先让手机汇总统计，再按同一快照查样本。

1. 想知道总数、失败占比或耗时分布，先调用 `records_analyze`，传入 `sessionId` 和 `source`，可选 `filter`。手机统计整个快照中的匹配记录，默认每组给 3 个示例。核对 `report`、`matched`、`scanned` 和 `incomplete`。列表首页的 `matched` 可能还在增长。
2. 用返回的 `version` 查看同一快照。可将示例 ID 与 `instanceId`、`sessionId` 组成 `ref` 查询 `records_get`。需要别的样本时再用 `records_list` 筛选或排序，例如 `{"category":"failures","order":"oldest"}` 作为 `filter`。
3. JSON、文本或 gzip 内容先用 `records_inspect` 的 `body` 预览。需要整条正文时，用 [`records_body_export` 保存到电脑](#将单条正文保存到电脑)。只看一段原始字节时调用 `records_body`，按 `nextOffset` 续读并核对每页的 `encoding`。Protobuf 或压缩的 gRPC 数据帧先用 `protobuf_types` 获取 `schemaVersion`，再调用 `records_protobuf` 逐帧解码。

| MCP 查询 | 省略 `limit` 或设为 0 | 单次上限 |
| --- | --- | --- |
| `records_analyze` | 每组 3 个样本 | 每组最多 20 个，统计范围不随样本数变化 |
| `records_list` | 10 条摘要 | 历史摘要 20 条，`includeContext` 或 `workingSet` 模式 10 条 |
| `records_body` | 1,024 字节 | 2,048 字节 |
| 其他分页记录查询、`sessions_list` | 10 条 | 10 条 |

从桌面端 2.7.0 起，工具定义会列出上表限制。旧客户端沿用原有的手机页大小时，服务仍会按上表调小。手机按实际页大小签发游标。后续请求保持原参数和时间基准，仅更新 `cursor`。不要在 MCP 和 CLI 之间混用游标。

需要看域名和路由时，给 `records_analyze` 加上 `includeContext: true`。最终报告的 `sites.topSites` 和 `sites.topRoutes` 可直接查看 `host`，后者还有 `method` 和 `path`。路径预览会去掉查询串并遮盖常见标识符。默认只给代表记录 ID。接口用途需要结合请求证据判断，推测应明确标注。

- `records_list`、`records_analyze`、`records_fields`、`records_messages`、`records_tags`、`records_checks` 查询历史时，MCP 在内部自动继续只有扫描进度的页面。遇到第一批数据或最终报告就返回。手机的逐批读取和覆盖范围检查保持不变。
- 单次工具调用最多请求 128 批，在批次之间检查约 12 秒的时间预算，客户端截止时间较早时会提前交还进度。收到 `scanPending: true` 时尚未查完，用 `nextCursor` 续查。已有结果且仅有 `nextCursor` 时，按需翻页。每个游标只用一次。
- 会话和记录查询以单份结果文本约 4,000 token 为目标，按 JSON 估算，另设 6,000 字节上限。遇到 `mcpOmitted` 要说明省略了哪些示例或展示字段，勿将缩短的预览当作原值。无法保留必要数据时会提示缩小查询或使用 CLI。手机报告的 `incomplete` 独立反映源数据缺口。
- 不同分词器和宿主对文本、结构化结果的处理方式会影响实际用量。连续翻完每一页仍会累积上下文。需要批量处理原始数据时，使用本地程序配合 CLI，向 AI 提供汇总和相关样本。

## 将单条正文保存到电脑

桌面端 2.8.0 起，获得用户同意后，调用一次 `records_body_export` 即可保存一条请求或响应的已保留正文。电脑端会固定设备和快照，按每页最多 64 KiB 读取手机的 `records_body`。MCP 和 CLI 只返回文件路径和元数据，正文和 Base64 都不会进入工具结果。这个工具由电脑端提供，手机的 `capabilities.operations` 里只需有 `records_body`。

以下示例从 `liveHistory` 导出响应并尝试解压 gzip。把占位符换成同一快照的 `version` 和 `ref`。MCP 直接传入命令中的 JSON 参数即可。

```sh
axiomcap-mcp call records_body_export '{"source":"liveHistory","version":"VERSION","ref":{"instanceId":"INSTANCE","sessionId":"SESSION","recordId":"RECORD"},"direction":"response","decompress":true}'
```

- 默认原样保存。传 `decompress: true` 时，电脑端按文件头识别 gzip，只对完整且手机尚未解码的正文解压一层。其他内容原样保存。gzip 校验失败或解压后超过 64 MiB 时导出失败，可省略 `decompress` 保存原始字节。
- `direction` 也可选 `request`。传 `actual: true` 优先选择实际发送或交付的版本，检查 `message` 确认。改写版本可能只有预览。
- `path` 是电脑系统临时目录中新建文件的绝对路径。文件名随机生成，无法指定覆盖路径。正文可能含敏感信息，请按需移走或删除。用本地程序处理大文件时，只把必要的统计或字段提供给模型。
- `bytes` 是写入文件的字节数，`retainedBytes` 是手机保留的字节数，`size` 是记录报告的长度。`decoded` 表示手机是否已解码，`decompressed` 表示电脑本次是否解压了 gzip。
- `partial: true` 表示本条正文未完整保留，文件只包含已保存的原始片段。`incomplete` 还会反映快照中其他数据缺口。传输中断或快照失效时会清理未写完的文件。

## 区分异常与分析缺口

新版手机返回的 `report.outcomes` 只统计筛选命中的可读记录。以下计数包含连接与重放。

| 字段 | 含义 |
| --- | --- |
| `confirmedFailures` | 已确认异常，与 `report.failures` 相同 |
| `knownNonFailures` | 可判定且没有触发异常条件，业务是否成功仍需结合具体协议 |
| `unknown` | 结果未知，如 HTTP 200 的 gRPC 请求缺少最终状态 |
| `partialRecords` | 请求、响应或消息等内容保留不完整 |
| `encryptedConnections` | 未解析为 HTTP 的 TLS、DTLS 和 QUIC 连接 |

前三项合计为 `matched`，后两项可以与结果分类重叠。例如 166 条命中里有 0 条已确认异常、3 条结果未知、7 条内容不完整，应分别说明，不应断言 166 条均成功。

外层 `unknownFailures` 与 `partialRecords` 针对已扫描的可读记录，可能包含未命中项。外层 `incompleteReasons` 解释 `incomplete`。可能的原因包括结果未知 `unknownOutcome`、搜索涉及不完整预览 `partialSearch`、记录不可读 `unreadable`、内存淘汰 `evicted`、漏记更新 `recordingMissed`、正文段缺失 `bodyMisses`、流式快照受限 `streamsLimited` 或其他来源缺口 `sourceGap`。仅有部分预览且未搜索正文时，分析仍可完整。旧手机缺少新增字段时，保留原计数的统计范围。

## 通过 CLI 逐页读取

`axiomcap-mcp call` 和网页保留手机接口的分页行为。自定义批量统计可通过本地程序调用 CLI 的 `records_list` 逐页处理，每页最多 80 条。CLI 使用与 MCP 相同的参数名，请自行处理进度页。把 `SESSION` 换成正在采集的会话 ID，把 `VERSION` 和 `CURSOR` 换成首页返回的值。没有 `nextCursor` 时跳过续页命令。

```sh
axiomcap-mcp call capture_status
axiomcap-mcp call records_list '{"sessionId":"SESSION","source":"liveHistory","limit":40,"includeContext":true}'
axiomcap-mcp call records_list '{"sessionId":"SESSION","source":"liveHistory","limit":40,"includeContext":true,"cursor":"CURSOR"}'
axiomcap-mcp call session_get '{"sessionId":"SESSION","source":"liveHistory","version":"VERSION"}'
axiomcap-mcp call records_analyze '{"sessionId":"SESSION","source":"liveHistory","version":"VERSION"}'
```

- 同一次翻页保留筛选条件、排序、相对时间基准、`includeContext` 和页大小。即使当前 `items` 为空，只要有 `nextCursor` 就要继续。分析使用自己的游标，直到拿到 `report`。
- `records_list` 可带 `version` 在同一快照重新筛选。省略 `version` 和 `cursor` 才会取新快照。用 `session_get` 可以查看同一时刻的时间标记、配额和存储情况。
- `total` 是去重后的可定位记录数。`storedCount` 与 `overlayCount` 可能包含同一 ID。后者含正在传输、待检查和更新晚于磁盘的记录。按时间分析可明确指定 `filter.order` 为 `oldest` 或 `newest`。
- 快照与电脑身份、实例、会话绑定。手机最多保留最近使用的 3 份，空闲 2 分钟会过期。停止采集或撤销配对会使快照失效。`cursor_expired` 或 `revision_conflict` 后重新取首页，丢弃旧查询的累计值。
- `streamCount` 表示快照内有进度的流式请求和响应正文数，包含尚未写满一个存储块的内容。为保护手机内存，每份快照为这些预览和待写入块保留最多 16 MiB，共 1,000 个报文。`streamsLimited` 表示超出这个上限。已经完整写入的记录和正文块仍按原配额保存。
- 看到 `incomplete`、`recordingMissed`、`bodyMisses`、`unreadable` 或 `partialRecords` 时，在分析中说明已知缺口。存储故障时仍会提供可读取的内存记录。存档未保存且已被内存淘汰的数据无法找回。
- 旧手机未公布 `liveHistory` 时，只能先读 `workingSet`。需要完整的抓包中快照时请升级手机端。请求 `closedHistory` 读取正在写入的会话仍会返回 `history_active`。

## 从单条引用继续查

沿用列表项的完整 `ref`，不要只传 `recordId`。以下示例读取同一快照内的响应正文。

```json
{
  "source": "liveHistory",
  "version": "VERSION",
  "ref": {"instanceId": "INSTANCE", "sessionId": "SESSION", "recordId": "RECORD"},
  "direction": "response",
  "encoding": "utf8",
  "limit": 1024
}
```

用 `records_get` 并指定 `includeContext: true` 可查看连接、传输协议、响应类型和手机已测得的准备请求、等待上游、传输正文三段耗时。没有分段计时时会省略 `context.timing`。

调用 `records_body`，把返回的 `nextOffset` 作为下一次的 `offset`，按需继续读取。偏移按字节计算，CLI 每页最多 65,536 字节，MCP 每页最多 2,048 字节。默认返回 Base64。请求 UTF-8 时也要检查每页的 `encoding`。二进制页应逐页解码再拼接。读取原始保存内容可超过 64 KiB 的列表预览，每侧最多保留手机配置的上限，最高 64 MiB。`actual` 优先选择实际发送或交付的版本，核对返回的 `message`。

`retainedBytes` 表示可读取的总量，`size` 是记录报告的长度。仍在传输、只保留部分正文或达到预算时，请同时检查 `partial` 和 `incomplete`。后续字节在新快照里查看。`records_inspect`、搜索和结构化对比仍按保留预览工作。

| 客户端任务 | MCP 调用 |
| --- | --- |
| 查看接口、路径模式、字段和消息下标 | `records_fields` 汇总全部命中记录的字段名、类型和频次，可用 `name` 精确筛选。按示例引用调用 `records_explore`。隐藏值不能用于关联 |
| 时间线与操作标记 | `session_get.moments`，按时间区间筛选 `records_list` |
| 两个会话或两个时刻的差异 | `records_compare` 分别传两条引用。右侧不同来源或版本时同时指定 `rightSource` 和 `rightVersion` |
| 查询会话内的标签、检查、消息和延迟分布 | `records_tags`、`records_checks`、`records_messages`、`records_analyze` 沿用同一来源与版本 |
| 导入会话 | 用 `files_stage` 分块上传，`next == size` 后调用 `session_import`。AxiomCap JSON 最多 8 GiB，HAR 最多 512 MiB |
| 导出会话 | 用 `session_export` 指定数据源和版本，备份完整存档时选 `closedHistory` 和 `wholeSource: true`。成功后用 `files_read` 按 `next` 下载，大小上限与导入一致 |
| 离线导入 HTTP | `files_stage` 暂存单条 `.http` 或 `.https`，再调用 `session_import`。最大 1 MiB，不会发出请求 |

每块最多 192 KiB，大小和偏移使用 64 位整数。每次成功传输会把文件的闲置期限延至 30 分钟后。长任务返回 `preparing`、`pending` 或 `executing` 时，用原 `operationId` 查询 `operations_get`。

## 让手机和 MCP 使用同一份设置

先调用 `config_get`，再用该域的 `savedRevision` 调用 `config_preview`。核对 `change.patch` 后使用返回的 `expectedRevision` 和 `confirmationId` 调用 `config_apply`。重新读取该域，确认 `change.state` 为 `saved`。冲突时重新读取并核对。Android 提示 `needs_device_action` 时应在手机完成所需授权。

省略 `domain` 管理目标应用、分组和配额；其他配置域定义见 [OpenAPI 3.1 契约](design/remote-v1.yaml)。已安装插件用 `plugins_list` 查询，指定 `includeSettings` 显示可编辑表单。用返回的 `version` 作为 `plugin_configure.expectedRevision`，为本次变更生成独立的 `operationId`，通过 `operations_get` 确认最终结果。修改设置会停用插件，安装、授权和重新启用在手机完成。

手机的系统授权、证书信任、设备增强和配对确认仍由设备管理。界面上的临时选区、草稿和剪贴板保留在本机。

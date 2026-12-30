# 会话分析

用 `sessions_list` 核对会话和 `recommendedSource`，当前采集的 ID 也可从 `capture_status.sessionId` 取得。抓包期间优先用 `liveHistory`，无需停采。结束且写盘完成后用 `closedHistory`。只有 `workingSet` 时说明这是近期窗口。

使用 `liveHistory` 时，先在操作前查一次。要看新流量，对同一 `sessionId` 重新调用 `records_analyze`，省略 `version` 和 `cursor` 获取新快照。结合操作时间和记录 ID 区分新增与更新的请求。快照覆盖此前的记录，不能把各次总数相加。

## 先汇总，再抽样

1. 统计总量、失败分布、耗时或常用站点时，先用 `records_analyze`，传 `sessionId`、`source` 和需要的 `filter`。以最终 `report` 为准，核对 `matched`、`scanned` 和 `incomplete`。统计覆盖该快照的全部可读命中。MCP 默认每组 3 个示例，最多 20 个，`limit` 不改变统计范围。
2. 需要域名和路由时，给 `records_analyze` 加 `includeContext: true`。查看 `report.sites.topSites[].host` 和 `topRoutes[]` 的 `host`、`method`、`path`。若 `sites.contextIncomplete` 为真，部分展示信息缺失，分组计数仍然有效。路径去掉查询串，`masked` 表示部分内容已遮盖，`truncated` 表示显示不全。不要把显示路径当作精确过滤条件。根据证据描述用途，区分推测和事实。若 MCP 校验报 `unexpected additional properties`，先按[连接说明](setup.md)核实运行版本和工具缓存。旧手机不支持时省略该参数，再按示例 ID 查询。
3. 复用 `source`、`version` 和原筛选条件，用 `records_list` 定位少量相关记录。把示例 ID 和外层 `instanceId`、`sessionId` 组成完整 `ref`，调用 `records_get`。需要耗时分段时加 `includeContext: true`，检查 `context.timing`。关联查找覆盖整个会话，后续同目标请求不能单独证明发生过重试。

## 判断异常与覆盖范围

- `report.outcomes` 只统计筛选命中。`confirmedFailures` 与 `report.failures` 相同，表示已确认异常。`knownNonFailures` 表示未触发异常条件，`unknown` 表示无法判定。三者之和等于 `matched`。HTTP 200 的 gRPC 请求仍需核对最终状态。不要把未知计为成功或失败。
- `report.outcomes.partialRecords` 表示内容不完整，可能涉及请求、响应或消息。`encryptedConnections` 是未解析为 HTTP 的 TLS、DTLS、QUIC 连接。两项可与异常或未知重叠。
- 外层 `unknownFailures`、`partialRecords` 覆盖已扫描记录，含未命中项。旧手机仅返回外层字段时，不要将其套到筛选命中上。`incomplete` 提示分析有缺口，结合 `incompleteReasons`、漏记和不可读计数说明影响。`unknownOutcome` 表示有结果未知，`partialSearch` 表示预览不全可能影响搜索。`mcpOmitted` 单独表示桌面端省略了部分展示内容。

## 按需解读正文

先看 `capabilities.operations` 和 `detailFields`。对少量样本复用 `ref`、`source`、`version`，指定 `direction` 为 `request` 或 `response`。只报告必要字段，隐藏敏感值。

| 内容 | 优先调用 |
| --- | --- |
| JSON、文本、gzip 压缩的 HTTP 内容 | `records_inspect` 传 `part: "body"`，按报文编码解读保留预览。核对截断和解码提示 |
| Protobuf 或 gRPC 压缩数据帧 | 先调用 `protobuf_types`，即使列表为空也把返回的 `version` 传给 `records_protobuf.schemaVersion`，记录的 `version` 保持不变。普通报文省略 `frame`，流式报文从第 0 帧开始。检查 `frames`、`unavailable`、`view.Type` 和 `view.Notice`。无类型定义时只能按字段号解释 |
| 已有完整的小段字节 | `bytes_smart_decode` 接收标准 Base64 和 1–6 的 `maxSteps`，输入与每步结果最多 256 KiB。检查步骤和提示，不猜测加密内容 |
| 需要原始字节或超出预览的部分 | `records_body` 按每页 `encoding` 解读，用 `nextOffset` 继续。Base64 只是传输编码。先分别还原每页字节再拼接，不要逐页解压压缩流。核对 `partial`、`retainedBytes` 和 `size` |

## 批量处理

MCP 的 `records_list` 默认每页 10 条，普通历史摘要最多 20 条，带 `includeContext` 或使用 `workingSet` 时最多 10 条。需要逐条自定义聚合时，用本机程序分页调用 CLI，每页最多 80 条，在本地计算，向模型只提供汇总和必要样本。不要把整份数据逐页送进上下文。

MCP 返回 `scanPending: true` 时，用 `nextCursor` 作为下次的 `cursor`。CLI 会返回单独的进度页，即使条目为空也要检查续页游标。每个游标只用一次，除游标外保持参数不变。切换 CLI 或 MCP 时从头查询，不能混用游标。游标过期或版本冲突时丢弃之前的统计并重新查询。

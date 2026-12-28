# 会话分析

1. 用 `sessions_list` 核对会话和 `recommendedSource`，当前采集的 ID 也可从 `capture_status.sessionId` 取得。抓包期间优先用 `liveHistory`，无需停采。结束且写盘完成后用 `closedHistory`。只有 `workingSet` 时说明这是近期窗口。
2. 统计总量、失败分布或耗时，先用 `records_analyze`，传 `sessionId`、`source` 和所需的 `filter`。以最终 `report` 为准。查看 `matched`、`scanned` 和 `incomplete`。MCP 默认每组给三个样本。
3. 复用返回的 `version`，用 `records_list` 定位少量相关记录。将完整 `ref`（含 `instanceId`、`sessionId`、`recordId`）、`source` 和 `version` 传给 `records_get`。需要耗时分段时加 `includeContext: true`，核对 `context.timing` 是否存在。
4. 仅在需要时用 `records_body` 读取所需片段，指定 `direction`。按每页 `encoding` 解读，以 `nextOffset` 继续。检查 `partial`、`incomplete`、`mcpOmitted` 和漏记计数，标明结论的覆盖范围。

MCP 返回 `scanPending: true` 时用 `nextCursor` 作为下次的 `cursor`，保留其余请求参数。CLI 会返回单独的进度页，即使条目为空也要检查续页游标。每个游标只用一次，同一查询不要混用 CLI 与 MCP。游标过期或版本冲突后重新查询，丢弃之前累积的统计。

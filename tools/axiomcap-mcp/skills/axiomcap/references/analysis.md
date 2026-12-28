# 会话分析

用 `sessions_list` 核对会话和 `recommendedSource`，当前采集的 ID 也可从 `capture_status.sessionId` 取得。抓包期间优先用 `liveHistory`，无需停采。结束且写盘完成后用 `closedHistory`。只有 `workingSet` 时说明这是近期窗口。

## 先汇总，再抽样

1. 统计总量、失败分布、耗时或常用站点时，先用 `records_analyze`，传 `sessionId`、`source` 和需要的 `filter`。以最终 `report` 为准，核对 `matched`、`scanned` 和 `incomplete`。统计覆盖该快照的全部可读命中。MCP 默认每组 3 个示例，最多 20 个，`limit` 不改变统计范围。
2. 需要域名和路由时，给 `records_analyze` 加 `includeContext: true`。查看 `report.sites.topSites[].host` 和 `topRoutes[]` 的 `host`、`method`、`path`。若 `sites.contextIncomplete` 为真，部分展示信息缺失，分组计数仍然有效。路径去掉查询串，`masked` 表示部分内容已遮盖，`truncated` 表示显示不全。不要把显示路径当作精确过滤条件。根据证据描述用途，区分推测和事实。旧版手机不支持该参数时，省略它，再按示例 ID 查询。
3. 复用 `source`、`version` 和原筛选条件，用 `records_list` 定位少量相关记录。把示例 ID 和外层 `instanceId`、`sessionId` 组成完整 `ref`，调用 `records_get`。需要耗时分段时加 `includeContext: true`，检查 `context.timing`。关联查找覆盖整个会话，后续同目标请求不能单独证明发生过重试。
4. 仅在需要时用 `records_body` 读取所需片段，指定 `direction`，按每页 `encoding` 解读，以 `nextOffset` 继续。报告 `partial`、`incomplete`、`mcpOmitted` 和漏记计数对结论的影响。

## 批量处理

MCP 的 `records_list` 默认每页 10 条，普通历史摘要最多 20 条，带 `includeContext` 或使用 `workingSet` 时最多 10 条。需要逐条自定义聚合时，用本机程序分页调用 CLI，每页最多 80 条，在本地计算，向模型只提供汇总和必要样本。不要把整份数据逐页送进上下文。

MCP 返回 `scanPending: true` 时，用 `nextCursor` 作为下次的 `cursor`。CLI 会返回单独的进度页，即使条目为空也要检查续页游标。每个游标只用一次，除游标外保持参数不变。切换 CLI 或 MCP 时从头查询，不能混用游标。游标过期或版本冲突时丢弃之前的统计并重新查询。

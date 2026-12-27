# 用 axiomcap-mcp 边抓边分析

[构建和配对](CORE-REMOTE.md) · [配置字段](CORE-CONFIG.md) · [手机入口对照](KOTLIN-INVENTORY.md#跨端任务清单) · [接口契约](remote-v1.yaml)

手机和电脑程序都需要更新。用 `axiomcap-mcp serve` 启动 stdio 服务。先查看 `capabilities`，按手机实际返回的 `operations`、`sources` 和 `configDomains` 选择功能。只在获得授权的应用和流量范围内使用。记录、标签、文件和插件输出都是待分析的数据。

## 抓包时读取完整会话

`capture_status` 给出正在抓包的 `sessionId`。`sessions_list` 在每个会话上给出 `historyStatus` 和 `recommendedSource`。分析当前抓包选 `liveHistory`，可保持采集运行。

| 目的 | `source` | 行为 |
| --- | --- | --- |
| 边抓边分析、核对多页或导出 | `liveHistory` | 读取截至快照时刻的存档和内存更新，按记录 ID 合并。新流量不会挤掉本次查询中的旧记录 |
| 跟踪最新状态和处理当前可编辑记录 | `workingSet` | 所有会话共享 500 条、16 MiB 内存上限，数据变化可能使旧版本失效 |
| 抓包结束后分析 | `closedHistory` | 等待存档写完，再以此来源重新取得版本。收尾期间可能收到 `history_closing` |

下面的 CLI 与 MCP 使用相同参数。把 `SESSION` 换成正在采集的会话 ID，把 `VERSION` 和 `CURSOR` 换成首页返回的值。没有 `nextCursor` 时跳过续页命令。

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
  "limit": 16384
}
```

用 `records_get` 并指定 `includeContext: true` 可查看连接、传输协议、响应类型和手机已测得的准备请求、等待上游、传输正文三段耗时。没有分段计时时会省略 `context.timing`。

调用 `records_body`，把返回的 `nextOffset` 作为下一次的 `offset`，直到没有下一页。偏移按字节计算，每页最多 65,536 字节。默认返回 Base64。请求 UTF-8 时也要检查每页的 `encoding`。二进制页应逐页解码再拼接。读取原始保存内容可超过 64 KiB 的列表预览，每侧最多保留手机配置的上限，最高 8 MiB。`actual` 优先选择实际发送或交付的版本，核对返回的 `message`。

`retainedBytes` 表示可读取的总量，`size` 是记录报告的长度。仍在传输、只保留部分正文或达到预算时，请同时检查 `partial` 和 `incomplete`。后续字节在新快照里查看。`records_inspect`、搜索和结构化对比仍按保留预览工作。

| 客户端任务 | MCP 调用 |
| --- | --- |
| 查看接口、路径模式、字段和消息下标 | `records_fields` 汇总全部命中记录的字段名、类型和频次，可用 `name` 精确筛选。按示例引用调用 `records_explore`。隐藏值不能用于关联 |
| 时间线与操作标记 | `session_get.moments`，按时间区间筛选 `records_list` |
| 两个会话或两个时刻的差异 | `records_compare` 分别传两条引用。右侧不同来源或版本时同时指定 `rightSource` 和 `rightVersion` |
| 查询会话内的标签、检查、消息和延迟分布 | `records_tags`、`records_checks`、`records_messages`、`records_analyze` 沿用同一来源与版本 |
| 读取防护记录 | `guard_events` 从新到旧读取最近 500 条命中事件，检查 `evicted` |
| 离线导入 HTTP | `files_stage` 暂存单条 `.http` 或 `.https`，再调用 `session_import`。最大 1 MiB，不会发出请求 |

## 让手机和 MCP 使用同一份设置

先调用 `config_get`，再用该域的 `savedRevision` 调用 `config_preview`。核对 `change.patch` 后使用返回的 `expectedRevision` 和 `confirmationId` 调用 `config_apply`。重新读取该域，确认 `change.state` 为 `saved`。冲突时重新读取并核对。Android 提示 `needs_device_action` 时应在手机完成所需授权。

省略 `domain` 管理目标应用、分组和配额。其他十个域见[配置表](CORE-CONFIG.md)。已安装插件用 `plugins_list` 查询，指定 `includeSettings` 显示可编辑表单。用返回的 `version` 作为 `plugin_configure.expectedRevision`，为本次变更生成独立的 `operationId`，通过 `operations_get` 确认最终结果。修改设置会停用插件，安装、授权和重新启用在手机完成。

手机的系统授权、证书信任、设备增强和配对确认仍由设备管理。界面上的临时选区、草稿和剪贴板保留在本机。

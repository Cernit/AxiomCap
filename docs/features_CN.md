# 手机、网页与 MCP 功能对照

[首页](../README_CN.md) · [English](features.md) · [文档目录](README_CN.md)

在手机上找到一个功能后，可以用下表查网页入口和对应的 MCP 工具。表中「仅手机」表示这一步需要在手机上完成。可用工具以当前手机返回的 `capabilities` 为准。

[连接与抓包](#连接与抓包) · [会话与文件](#会话与文件) · [查询与分析](#查询与分析) · [规则与重发](#规则与重发) · [工具与插件](#工具与插件)

## 连接与抓包

先在手机「工具 → 远程连接/AI」开启连接，按[首次配对](remote_CN.md#首次配对)核对六位码。网页、MCP 和 CLI 共用这台电脑的配对。配对与解除配对由电脑命令 `connect` 和 `forget` 处理，对应接口为 `pair` 和 `unpair`。

| 手机功能 | 网页入口 | MCP 工具和操作范围 |
| --- | --- | --- |
| 远程连接/AI <!-- feature REMOTE --> | 连接状态、手机设置 → 远程待命 | `capabilities` 查看可用功能。开启连接和确认配对在手机上完成 |
| 抓包方式对比 <!-- feature GUIDE --> | 手机设置 → 采集后端 | `config_get` 查看已保存的后端。选择建议见[抓包方式](getting-started_CN.md#选择抓包方式) |
| 抓包方式 <!-- feature METHOD --> | 手机设置 → 采集后端、旁路订阅 | `config_get` 读取 `backend` 和 `observer`。系统授权仅手机支持 |
| 目标应用 <!-- feature TARGET --> | 手机设置 → 下次抓包设置 | `capture_apps` 查应用，`config_get` 核对目标、分组和范围 |
| HTTPS 解析 <!-- feature HTTPS --> | 手机设置 → HTTPS 解析范围 | `config_get` 查看 `https` 设置。证书安装与信任由手机管理 |
| 证书固定绕过 <!-- feature UNPIN --> | 仅手机 | 仅手机 |
| 其他设置 <!-- feature OPTIONS --> | 手机设置 → 下次抓包设置、显示与通知 | `config_get` 查看记录配额，`display` 管理外观和通知。系统权限在手机上授予 |
| 新建会话 <!-- feature NEW --> | 抓包 → 开始抓包 | `capture_status` 查看状态，`capture_preflight` 核对已保存的配置，`capture_start` 开始抓包。另见[本次原始包录制](packets_CN.md#从-axiomcap-mcp-启动) |
| 暂停、继续、打标记、停止 | 抓包 → 会话上方的控制按钮 | `capture_pause`、`capture_resume`、`capture_mark`、`capture_stop` 操作当前抓包。通知、磁贴和悬浮窗由手机管理 |

修改[手机设置](mcp_CN.md#让手机和-mcp-使用同一份设置)时，先用 `config_get` 读取版本，再调用 `config_preview` 预览，核对后用 `config_apply` 保存。操作中途断线时，用原来的 `operationId` 查询 `operations_get`，避免重复提交。

## 会话与文件

| 手机功能 | 网页入口 | MCP 工具和操作范围 |
| --- | --- | --- |
| 历史会话 <!-- feature HISTORY --> | 历史 → 搜索会话 ID 或日期 | `sessions_list` 查会话，`session_get` 读详情。`session_delete` 会删除整个会话 |
| 分析练习 <!-- feature PRACTICE --> | 导入[同一份样例](README_CN.md#示例文件) | 手机练习中的临时记录只在本机可见。要在电脑上核对结果，先[导入商城样例](remote_CN.md#用商城样例核对网页和-mcp) |
| 导入记录 <!-- feature IMPORT --> | 历史 → 导入会话 | `files_stage` 分块上传，`session_import` 导入会话或单条离线 HTTP 报文 |
| 导出记录 <!-- feature EXPORT --> | 抓包 → 导出 → 下载导出文件 | `session_export` 选择范围，`files_read` 分块下载。选择整个数据源时忽略筛选条件 |

[网页工作区](remote_CN.md#网页工作区)和 MCP 都能选择数据来源。查手机当前保留的记录用实时工作集 `workingSet`，抓包中分页查看用快照 `liveHistory`，抓包结束后查完整存档用 `closedHistory`。文件格式和大小限制见[导入与导出](sessions_CN.md#导入与导出)。

## 查询与分析

| 手机功能 | 网页入口 | MCP 工具和操作范围 |
| --- | --- | --- |
| 筛选记录 <!-- feature FILTER --> | 抓包 → 筛选、手机设置 → 筛选预设 | `records_list` 按条件查询，预设保存在 `analysis` 设置中 |
| 全文搜索 <!-- feature SEARCH --> | 筛选 → 全文搜索 | `records_list` 的 `filter.text` 可搜索已保留的可读预览 |
| 多选记录 <!-- feature SELECT --> | 勾选记录或选择本页 | `records_annotate` 批量标色，`session_export` 导出所选记录。勾选状态由各端分别保存 |
| 记录详情、正文和备注 | 记录详情 → 请求、响应、操作 | `records_get` 查详情，`records_inspect` 检查报文，`records_body` 分段读正文，`records_body_export` 保存单条正文到电脑，`records_annotate` 修改标注 |
| 耗时排行 <!-- feature RANK --> | 分析 → 筛选统计 | `records_analyze` 汇总命中记录的耗时。网页抓包页的概览只统计本页 |
| 请求时间线 <!-- feature TIMELINE --> | 抓包 → 瀑布图 | `records_list` 和 `records_get` 提供时间和耗时。网页按当前页绘图 |
| 站点地图 <!-- feature SITES --> | 分析 → 筛选统计 | `records_analyze` 汇总站点和路由，`records_list` 按条件查明细 |
| 字段索引 <!-- feature DATA --> | 记录详情可查单条报文 | `records_fields` 汇总字段类型与频次，`records_explore` 查看单条记录的字段和消息下标 |
| 操作记录 <!-- feature OPERATIONS --> | 抓包 → 打标记、按时间筛选 | `session_get` 读取操作标记，`records_list` 按时间区间查记录 |
| 抓包诊断 <!-- feature DIAGNOSIS --> | 分析 → 筛选统计、抓包 → 采集状态 | `records_analyze` 和 `capture_status` 查看异常与采集状态。系统权限和网络环境在手机检查 |
| 消息历史 <!-- feature MESSAGES --> | 扩展分析 → 消息历史 | `records_messages` 按方向、协议、类型和消息预览查询 |
| 记录对比 <!-- feature COMPARE --> | 勾选两条后点「对比所选」，或在详情选为 A 再与 A 对比 | `records_compare` 支持跨会话对比。右侧来源或版本不同时传入 `rightSource` 和 `rightVersion` |

用 MCP [从列表继续查详情](mcp_CN.md#从单条引用继续查)时，保留列表项的完整 `ref`、数据来源和版本。切换快照后重新获取引用。

## 规则与重发

| 手机功能 | 网页入口 | MCP 工具和操作范围 |
| --- | --- | --- |
| 断点规则 <!-- feature BREAKPOINTS --> | 规则 → 断点规则、记录详情 → 操作 | `rules_preview` 预览匹配，`pending_resolve` 处理等待项。编辑后放行需要手机 |
| 快速改包 <!-- feature QUICK --> | 工具 → 脚本检查与试跑 | `scripts_test` 可试跑脚本草稿。快速改包表单在手机上填写 |
| 新建脚本 <!-- feature SCRIPT --> | 工具 → 脚本检查与试跑 | `scripts_check` 检查语法，`scripts_test` 用选定的报文副本试跑 |
| 改写规则 <!-- feature REWRITES --> | 规则 → 脚本与改写顺序 | `rules_preview` 预览匹配。修改 `extensions` 中的规则后先保存停用版本，再单独启用 |
| 改写顺序 <!-- feature ORDER --> | 规则 → 脚本与改写顺序 | 在 `extensions` 中分别设置请求和响应的执行顺序 |
| [重发器](rules_CN.md#重发器) <!-- feature REPEATER --> | 重发 → 打开标签、与起始记录对比 | `records_get` 和 `records_compare` 可回看并比较报文。网页重发页只读，编辑草稿和发送新请求在手机上完成 |
| 发送历史 <!-- feature REPLAY_HISTORY --> | 重发 → 查找同源重放 | `records_analyze` 查看会话内关联。手机可恢复已发送的版本 |
| 独立重放 | 记录详情 → 操作 | `records_replay` 会再次发送符合条件的请求，可能重复提交数据 |

## 工具与插件

| 手机功能 | 网页入口 | MCP 工具和操作范围 |
| --- | --- | --- |
| 编解码 <!-- feature DECODER --> | 工具 → 字节转换、智能解码 | `bytes_transform` 和 `bytes_smart_decode` 直接处理输入，无需会话 |
| [Protobuf 类型库](grpc_CN.md) <!-- feature PROTOBUF --> | 会话与文件 → Protobuf 类型库，工具 → Protobuf 报文 | `schema_list`、`schema_import`、`schema_select`、`schema_remove` 管理类型库。`protobuf_types` 查类型，`records_protobuf` 解码报文 |
| 插件库 <!-- feature LIBRARY --> | 仅手机 | 在手机浏览和安装内置插件 |
| 导入插件 <!-- feature IMPORT_PLUGIN --> | 仅手机 | 在手机选择安装包、确认权限 |
| 我的插件 <!-- feature INSTALLED --> | 工具 → 插件动作可查看已启用的动作 | `plugins_list` 查看已安装插件，`plugin_configure` 修改设置和范围。修改后插件会停用，需在手机重新启用 |
| 插件工具 <!-- feature PLUGIN_TOOLS --> | 工具 → 插件动作 | `plugin_actions` 列出可用动作及所需字段 |
| JSON 工具箱 <!-- feature JSON --> | 工具 → 插件动作 | 先在手机启用插件，再用 `plugin_tool` 或 `plugin_transform` |
| 被动检查 <!-- feature CHECKS --> | 扩展分析 → 被动检查 | `records_checks` 汇总已有结果。重新检查在手机上完成 |
| 弱网模拟 <!-- feature WEAK --> | 插件动作 → 网络配置 | `plugin_actions` 查看动作，在手机预览效果并确认启用 |
| 本地 Mock <!-- feature MOCK --> | 插件动作 → 模拟响应 | `plugin_configure` 保存插件设置和范围，在手机确认启用 |
| 开源许可 <!-- feature OPEN_SOURCE --> | 仅手机 | 在手机「工具 → 更多操作」查看许可和署名 |

### 插件扩展点

插件可用的动作取决于手机上的启用状态、权限和作用范围。更新插件或调整设置后，重新调用 `plugin_actions` 获取动作引用。各类型的输入和输出见[插件扩展点](plugins_CN.md#扩展点)。

| 插件声明 | 网页入口 | MCP 工具 |
| --- | --- | --- |
| 独立工具 `tools` | 插件动作 → 工具 | `plugin_tool` |
| 编解码 `encoders`、`decoders` | 插件动作 → 编码或解码 | `plugin_transform` |
| 详情分析 `inspectors` | 用此记录分析 → 插件动作 | `plugin_inspect` |
| 会话分析与导出 `analyzers`、`exporters` | 插件动作 → 会话分析或导出 | `plugin_session` |
| 流量标签 `annotations` | 扩展分析 → 插件标签 | `records_tags` |
| 被动检查 `passive` | 扩展分析 → 被动检查 | `records_checks` |
| 请求与响应改写 `request`、`response`，本地应答 `responders`，网络模拟 `networkProfiles` | 插件动作提示到手机操作 | `plugin_actions` 返回 `needs_device_action`，由手机管理启停和授权 |

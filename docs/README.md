# AxiomCap 文档

[项目首页](../README.md) · [下载 APK](https://github.com/Cernit/AxiomCap/releases) · [SSL Unpinning](ssl-unpinning.md) · [电脑与 AI](remote.md) · [构建与发布](build.md)

## 核心能力与手机使用

| 想做什么 | 使用说明 |
| --- | --- |
| 第一次打开 AxiomCap | [安装与校验](getting-started.md#安装与校验) · [用内置数据体验分析](getting-started.md#离线练习) · [第一次抓包](getting-started.md#第一次抓包) |
| 无需 VPN 抓包 / 选抓包方式 | [三种抓包方式（Root 透明代理 · eBPF 旁路 · 本地 VPN）](getting-started.md#选择抓包方式) |
| 解密 HTTPS 与绕过 SSL Pinning | [SSL Unpinning（证书链重放）指南](ssl-unpinning.md) · [HTTPS 解析条件](getting-started.md#https-解析与证书固定绕过) · [常见问题](getting-started.md#常见问题) |
| 全栈协议、RPC 与游戏流量 | [协议支持总览](getting-started.md#协议支持) · [gRPC 与 Protobuf](grpc.md) · [TCP 字节流、UDP 数据报与 PCAPNG](packets.md) |
| 深度分析会话与长会话管理 | [接口画像、值追踪与对比](sessions.md) · [找到失败后的重试](sessions.md#找到失败后的重试) · [长会话与大正文](sessions.md#长会话与大正文) · [HAR 与 JSON 导入导出](sessions.md#导入与导出) |
| 类 Burp Suite 主动调试、改包与插件 | [重发器与断点](rules.md) · [快速改包与 JS 脚本](rules.md#快速改包) · [本地 Mock 和弱网模拟](rules.md#插件) |

## 连接电脑与 AI（省 Token 架构）

先在手机「工具 → 远程连接/AI」选择[可信局域网或 ADB 转发](remote.md)，支持「复制给 AI」一键自动下载校验与配置。电脑配对一次后，**AI（MCP）、Web 工作区与 CLI** 共用授权。

- **[手机、网页与 MCP 功能对照](features.md)**　按手机上的功能名称查找网页入口、MCP 工具和需要在手机上完成的操作。
- **为什么极其省 Token**　手机端 Go 分析引擎在本地完成全量统计、接口聚合、P50/P95、字段索引与结构化对比，MCP 内置 ~4,000 Token 单次预算控制，AI 先拿全量摘要再精准抽样，详见 [用 MCP 边抓边分析](mcp.md#通过-mcp-分析大批记录)。
- **桌面网页与配对**　[连接方式与配对](remote.md) · [打开 Web 工作区](remote.md#网页工作区) · [切换手机与换网重连](remote.md#切换手机和重新连接) · [用商城样例核对结果](remote.md#用商城样例核对网页和-mcp)。
- **命令行与 MCP**　[安装与更新](../tools/axiomcap-mcp/skills/axiomcap/references/setup.md) · [配置 MCP](remote.md#mcp-只配置一次) · [边抓边分析](mcp.md) · [AI 技能说明](../tools/axiomcap-mcp/skills/axiomcap/SKILL.md)。

## 示例文件

三份离线练习已内置在 APK 中，打开「分析 → 练习」即可免抓包体验。要在手机历史、网页或 MCP 中核对同一份数据，可下载原始文件，从「历史会话 → 导入」打开（练习模式中的临时记录只在手机可见）。更多单条报文见[离线样例与测试数据](../tools/fixtures/README.md)。

| 文件 | 可核对的结果 |
| --- | --- |
| [商城练习](../tools/fixtures/sessions/shop-actions.axcap) | 6 站点、20 聚合接口、32 条记录。三次查询涉及两笔订单，订单 `8721` 状态从 `created` 变为 `paid`，可在 HTTP / gRPC / WebSocket 中跨协议追踪。 |
| [商城库存与重试](../tools/fixtures/sessions/shop.har) | 6 条记录中有 1 条 503，同一目标的下次请求返回 200（耗时缩短 656 ms）。 |
| [多协议与改包](../tools/fixtures/sessions/netlab.axcap) | `/updates` 上有一条订阅消息和一条库存回推。 |
| [gRPC-Web 报文](../tools/fixtures/http/netlab-grpc-web.http) 和 [类型定义](../netlab/inventory.proto) | HTTP 返回 200，gRPC 状态为 7。按[离线体验](grpc.md#离线体验)查看两帧库存。 |

## 开发、接口契约与构建

- **源码构建与测试**：[构建、测试与发布](build.md) · [NetLab 与本地回显服务](../netlab/README.md) · [插件 API 与可运行示例](plugins.md)
- **Zygisk 模块**：[SSL Unpinning 使用与原理](ssl-unpinning.md) · [`zygisk/` 模块源码](../zygisk/)
- **远程接口契约**　[OpenAPI 3.1 契约](design/remote-v1.yaml) · [分析工具调用样例](design/remote-v1-tools.json) · [变更操作调用样例](design/remote-v1-mutations.json)
- **[测试脚本](../tools/tests/README.md)**　[网页回归](../tools/tests/web/remote_web.test.mjs) · [接口契约校验](../tools/tests/contract/check_contract.py) · [隔离设备测试](../tools/tests/device/README.md) · [跨端集成测试](../tools/tests/integration/README.md)

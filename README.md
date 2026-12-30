<p align="center">
  <img src="docs/images/logo.svg" width="76" alt="AxiomCap Logo">
</p>
<h1 align="center">AxiomCap</h1>

<p align="center">
  <strong>Android 全协议抓包、深度分析与 AI 调试工具 · 类 Burp Suite 工作流体验</strong><br>
  自带证书链重放 SSL Unpinning · 支持无需 VPN 透明抓包 · 全栈协议解析 · 手机端深度分析引擎 · 原生 MCP 省 Token 接入 AI
</p>

<p align="center">
  <a href="https://github.com/Cernit/AxiomCap/releases"><strong>下载 APK</strong></a> ·
  <a href="#核心优势">核心优势</a> ·
  <a href="docs/ssl-unpinning.md">SSL Unpinning</a> ·
  <a href="#快速上手">快速上手</a> ·
  <a href="docs/remote.md">电脑与 AI</a> ·
  <a href="docs/README.md">文档目录</a>
</p>

---

## 核心优势

AxiomCap 不是传统「只占 VPN、只看 HTTP 流水账」的手机抓包工具。它由手机端 Go 核心引擎、可选轻量 Zygisk 模块与跨平台桌面 MCP/Web 客户端构成，围绕五个核心能力从底层重新设计：

### 1. 下一代 SSL Unpinning：证书链重放

区别于传统 Frida / Xposed 在上层逐个 Hook 类名强行跳过校验，AxiomCap 通过 **MITM 代理与极轻量 Zygisk 模块双向协同**，在 TLS 层直接重放真实上游证书链，从根源解决 SSL Pinning：

- **零重型框架、抗混淆、不破安全边界**：不依赖 Frida / Xposed / LSPlant，无需适配混淆类名；默认 `ca_bound` 模式让 App 自身的证书校验逻辑照常执行，停止抓包即失效。
- **全栈覆盖与低特征**：覆盖 Java / Conscrypt、OkHttp / 自研校验、Native OpenSSL / BoringSSL、Cronet / WebView、HTTP/3 QUIC、Flutter / 静态 BoringSSL 及无 SNI / 纯 IP TLS；支持上游指纹镜像、未选中应用零残留卸载与自动熔断，且完整保留断点、改包、脚本与 HTTP/3。
- **模块解耦、应用内一键导出**：纯系统 CA 模块（`axiomcap-ca.zip`，不依赖 Zygisk）与绕过模块（`axiomcap-unpin.zip`）相互独立，按需刷入 Magisk / KernelSU / APatch。

详细原理与配置步骤见 [SSL Unpinning 指南](docs/ssl-unpinning.md) · [Zygisk 模块源码](zygisk/)。

---

### 2. 支持无需 VPN 抓包，三模式覆盖全场景

不愿顶掉现有 VPN / 代理，或担心目标应用检测系统 VPN？AxiomCap 提供三种按应用抓包方式，可在不占系统 VPN 的前提下完成全协议调试：

| 抓包方式 | 系统 VPN | Root 权限 | 协议与调试能力 | 适用场景 |
| --- | :---: | :---: | --- | --- |
| **Root 透明代理** | **不占用** | 需要 | IPv4/IPv6 双栈 TCP/UDP、HTTPS + Unpinning、HTTP/3、断点/改包/脚本/Mock、TCP 字节流与 UDP 数据报、原始包 | **高阶主力模式**：与现有 VPN 共存、游戏低延迟抓包（实测额外延迟 **< 10 ms**） |
| **eBPF 只读旁路** | **不占用** | 采集端需要 | 基于 eCapture 内核旁路读取 HTTP/1.x、HTTP/2（**无需安装 CA 证书**） | 不便装证书、无需改包的只读观察场景 |
| **本地 VPN** | 占用 | **无需** | 完整 HTTP/1/2/3、HTTPS、断点/改包/脚本/Mock、TCP 字节流与 UDP 数据报、单应用原始包与 PCAPNG | **无 Root 设备**开箱即用 |

Root 透明代理对 IPv4 与 IPv6 独立选路：TCP 自动依次探测 `REDIRECT → 内核 TPROXY → TUN`，UDP / QUIC 优先通过双向自检的内核 `TPROXY`，失败自动回退 `TUN`，兼顾转发性能与兼容性。详见 [选择抓包方式](docs/getting-started.md#选择抓包方式)。

---

### 3. 全栈协议支持：从 HTTP/3、gRPC 到游戏 TCP / UDP

不止覆盖常规 HTTP，应用层与传输层协议统一纳入同一工作区：

| 协议层级 | 支持范围与核心能力 |
| --- | --- |
| **Web / API** | HTTP/1.x、HTTP/2（含明文 h2c）、**HTTP/3（QUIC v1 / v2）**、HTTPS（含无 SNI / 纯 IP TLS） |
| **实时与消息** | WebSocket / WSS、SSE 实时事件流、明文 MQTT |
| **RPC 与二进制** | **gRPC、gRPC-Web、Connect、Protobuf** — 支持导入 `.proto` 类型库，逐帧解码、还原压缩帧并解析状态与尾部字段（[详情](docs/grpc.md)） |
| **网络与握手** | DNS（TCP / UDP）、DoH、TLS / QUIC 握手详情 |
| **游戏与自定义协议** | 无需开启原始包即可查看 **TCP 双向字节流**（含协议提示与自定义分帧）和 **UDP 保留边界数据报**；支持按单应用额外录制完整 IP 原始包并**导出 PCAPNG**（[详情](docs/packets.md)） |

---

### 4. 类 Burp Suite 体验 + 强大的本地分析引擎

AxiomCap 许多核心交互参考了 **Burp Suite**，把桌面安全测试与接口调试顺手的工作流搬到手机端——同时不止局限于 HTTP，由手机内置的 Go 核心引擎统一驱动「抓包 · 分析 · 重发 · 规则 · 工具」：

- **类 Burp Suite 主动调试工作流**：内置多标签**重发器（Repeater）**（与接口画像双向关联、支持逐次对比）、请求/响应**断点拦截**、**快速改包**、**QuickJS JavaScript 改写脚本**（支持离线试跑）、**报文对比（Comparer）**、**字节转换与智能解码（Decoder）**、**本地 Mock**（支持按序返回如 503 → 200）、**弱网模拟**与可扩展插件体系。
- **站点地图、接口画像与耗时分析**：自动合并动态路径（如将 `/v2/orders/8721`、`/v2/orders/8722` 聚合为 `GET /v2/orders/{id}`），按站点与接口汇总请求数、异常数、**P50 / P95 耗时**、慢请求排行与请求时间线。
- **跨协议字段索引与值追踪**：无需人工翻查海量日志，搜索一个字段名或业务值（如订单号、优惠码），瞬间定位它在 **HTTP 路径/查询/表单/JSON、gRPC 与 WebSocket** 中出现的所有位置和变化过程。
- **三维精准对比 & 失败关联**：除单条**报文对比**（请求头/参数/JSON 字段/原始字节差异）外，还支持**操作对比**（打时间标记后对比两次操作前后的全部请求差异）、**跨会话对比**，以及同路由/后续同目标与重放链自动关联、抓包诊断。
- **长会话大数据量不卡顿**：本地磁盘流式存档支持高达 **15 万条记录 / 8 GiB**（单侧 HTTP 正文最高 64 MiB），内存缓存严格限制在 500 条 / 16 MiB；完整支持 **AxiomCap JSON（`.axcap`）** 与 **HAR 1.2** 导入导出。

| [定位失败与重试](docs/sessions.md#找到失败后的重试) | [跨协议追踪订单号](docs/getting-started.md#离线练习) | [业务码与响应正文对比](docs/sessions.md) |
| :---: | :---: | :---: |
| ![同一商品查询先返回 503，随后返回 200](docs/images/retry.png) | ![在 HTTP、gRPC 和 WebSocket 消息中追踪订单 8721](docs/images/order-trace.png) | ![两次响应都是 200，业务码和优惠门槛却不同](docs/images/coupon-diff.png) |

---

### 5. 原生 AI / MCP 接入：先分析再喂数据，极致省 Token

把几千条抓包记录或整份 HAR 直接丢给大模型，不仅动辄消耗几十万 Token、瞬间撑爆上下文窗口，而且噪音极高、容易漏掉关键问题。

AxiomCap 将强大的 **Go 分析引擎直接开放给 AI（MCP）**，实现「**手机端全量计算 → AI 拿高密度摘要 → 按需精准下钻**」的省 Token 架构：

- **全量统计下沉手机端**：AI 先调用 `records_analyze`，由手机端本地扫描整份会话（哪怕上万条记录），一次返回异常统计、耗时 P50/P95、热门站点与路由、抓包诊断及失败关联，默认每组仅附带 **3 个代表样本**——用极少 Token 掌握全局态势。
- **结构化按需下钻**：复用同一快照 `version`，仅针对异常或关键记录调用 `records_fields`（全会话字段索引）、`records_compare`（结构化差异）、`records_inspect`（解压预览 JSON/文本）、`records_protobuf`（Protobuf 逐帧解码）或 `bytes_smart_decode`（自动多步解码）；只有真正需要原始字节时才通过 `records_body` 分段拉取。
- **硬性 Token 预算保护**：`axiomcap-mcp` 内置单次结果 **~4,000 Token / 6,000 字节** 上下文预算控制、自动折叠纯扫描进度页与分页上限，绝不会因单条大响应体意外打爆对话窗口。
- **AI 端到端闭环 + 一句话自动配对**：支持**局域网**与 **ADB 转发**，在手机「工具 → 远程连接/AI」点「复制给 AI」即可自动从手机下载并校验 `axiomcap-mcp` 与内置 Skill（APK 自带 macOS Apple Silicon / Windows x64 / Linux x64 桌面端）。配对一次后，AI 可直接通过 MCP 完成选应用、预检、启停抓包、**`liveHistory` 边抓边分析（无需暂停/停采）**、改配置与重放；同时附带桌面 **Web 工作区**与 **CLI**。

详见 [从电脑连接 AxiomCap](docs/remote.md) · [用 axiomcap-mcp 边抓边分析](docs/mcp.md)。

---

## 快速上手

从 [GitHub Releases](https://github.com/Cernit/AxiomCap/releases) 下载并安装 APK（支持 **Android 10 及以上的 arm64-v8a 设备**）。

### 方式一：0 门槛体验深度分析（无需抓包或证书）

打开底栏「分析 → 练习」，内置 3 套离线会话（商城练习、库存与重试、多协议与改包）。在商城练习中搜索 `apply`，打开 `POST /v1/apply` 点「对比」，即可体验业务码与响应正文差异；或在「数据」中追踪 `orderId = 8721`，一眼看清它横跨 HTTP、gRPC 与 WebSocket 的完整轨迹。

### 方式二：开始抓包与 HTTPS / 证书固定绕过（常用）

1. **选择目标应用**：在「抓包 → 目标应用 → 指定应用」勾选要调试的应用并确认。
2. **选择抓包方式**：日常快速上手或无 Root 设备选 **本地 VPN**（首次按系统提示授权）；有 Root 且不想占用现有 VPN 时，选 **Root 透明代理**（自动探测 IPv4/IPv6 的 REDIRECT / TPROXY / TUN）。
3. **解析 HTTPS 与绕过 SSL Pinning**：
   - **抓包证书**：在「抓包 → HTTPS 解析」导出 `.crt`（无 Root 调试版信任）或 `axiomcap-ca.zip`（Root 设备刷入 Magisk / KernelSU / APatch 后重启，不依赖 Zygisk）。
   - **证书固定绕过**：遇到 SSL Pinning 时，在「抓包 → 证书固定绕过」导出独立的 `axiomcap-unpin.zip` 刷入并重启，开启开关即可配合 **本地 VPN** 或 **Root 透明代理** 直接解析明文。详见 [SSL Unpinning 指南](docs/ssl-unpinning.md)。
4. **开始与回看**：点「开始抓包」，切到目标应用操作后返回 AxiomCap 查看实时记录、接口画像、对比与重发；点「停止」自动保存会话。

### 方式三：一句话接入 AI 或电脑网页

在手机「工具 → 远程连接/AI」选择「局域网」或「ADB 转发」并开启，点击「复制给 AI」发送给支持终端的 AI 客户端（如 Claude Code、Codex 等），核对手机六位配对码后即可让 AI 边抓边分析；也可以在电脑运行 `axiomcap-mcp web` 打开大屏工作区。

---

> **合规与安全提示**：仅用于调试已获授权的应用与服务。配对电脑在远程开启期间可读取全部会话、启停抓包、修改配置及重放请求，请仅配对可信电脑并妥善保管本地私钥。

---

## 文档导航

- **入门与抓包**：[安装与第一次抓包](docs/getting-started.md) · [SSL Unpinning 指南](docs/ssl-unpinning.md) · [gRPC 与 Protobuf](docs/grpc.md) · [连接字节流与原始包](docs/packets.md)
- **分析与调试**：[分析与保存会话](docs/sessions.md) · [重发、规则、脚本与插件](docs/rules.md) · [插件 API](docs/plugins.md)
- **电脑与 AI**：[电脑配对、Web 与 MCP 配置](docs/remote.md) · [用 MCP 边抓边分析（省 Token 工作流）](docs/mcp.md)
- **构建与架构**：[完整文档目录](docs/README.md) · [源码构建与发布](docs/build.md) · [反馈问题](https://github.com/Cernit/AxiomCap/issues) · [MIT 许可证](LICENSE)

---

## 其他

1. ssl unpinning

这个可以算是特色之一，是最核心的部分。
整个设计也是我提出的，不过ai帮我实现了大量细节，这一点如果人来实现相当麻烦。
在我看来证书重放是更强更好的下一代 unpinning 实现。是从问题的根源出发，也更加符合MITM。
详细的设计和实现 -> [zygisk模块](./zygisk)

目前已经比较完善，后续遇到问题都会修复和添加更多新特性，更底层，更隐蔽。
对于Go/Rust静态链接的tls，然后做ssl pinning，这个还在考虑中。一方面是这种程序在android上并不多，另外一方面是这里会破坏现有实现。我找到了一个好的路径去实现会做。

另外设计理念上不做强对抗，也就是目标如果强行做某些检测，RASP/注入检测等/某些针对性的检测，不会尝试绕过。
不过整个模块是开源的，设计思路也是公开的，你自己用frida或者修改这个模块都与我无关。

2. 协议支持

设计理念上所有主流协议都要兼容，这里的协议是广泛意义上的，应用层协议或传输层的协议等等都应该支持。
目前来说http/1、http/2、http/3、ws、mqtt等等都做了支持。
但是对于私有协议，原则上不做支持，但是应该开放扩展出来用户可以自己写插件支持（暂时还未做到）

3. 抓包对性能的影响

目标是要尽量降低到最低。
目前对于游戏来说，我实测了部分网络游戏，抓包对延迟的影响低于10ms。这里可能还没能做到无感，未来还会继续优化。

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
| **Root 透明代理** | **不占用** | 需要 | IPv4/IPv6 双栈 TCP/UDP、HTTPS + Unpinning、HTTP/3、断点/改包/脚本/Mock、TCP 字节流与 UDP 数据报、原始包 | 适合已使用系统 VPN 的设备。额外延迟受设备、网络和流量影响 |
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
- **[长会话与大正文](docs/sessions.md#长会话与大正文)**　单次抓包的存储上限默认 1 GiB，最高 4 GiB，HTTP 正文每侧最多保存 64 MiB。实时工作集最多缓存 500 条、合计 16 MiB。[导入与导出](docs/sessions.md#导入与导出)每份最多 15 万条记录，AxiomCap JSON 文件上限 8 GiB，HAR 文件上限 512 MiB。

| [定位失败与重试](docs/sessions.md#找到失败后的重试) | [跨协议追踪订单号](docs/getting-started.md#离线练习) | [业务码与响应正文对比](docs/sessions.md#对比两次用券结果) |
| :---: | :---: | :---: |
| ![同一商品查询先返回 503，随后返回 200](docs/images/retry.png) | ![在 HTTP、gRPC 和 WebSocket 消息中追踪订单 8721](docs/images/order-trace.png) | ![两次响应都是 200，业务码和优惠门槛却不同](docs/images/coupon-diff.png) |

---

### 5. 用 MCP 边抓边分析

手机在本地汇总匹配记录，AI 可以先看统计，再按需读取报文。例如，排查一次商城请求失败时，可以先找出耗时最长的失败请求，再对比同一地址的下一次响应。

- **会话统计**　`records_analyze` 返回异常统计、P50/P95 耗时和热门站点等信息，默认每组附带 3 个样本。抓包中可用 `liveHistory` 固定快照。
- **查看细节**　用同一快照的 `version` 查询字段索引、对比报文或解码 Protobuf。用 `records_body` 读取一小段原始字节，或用 [`records_body_export`](docs/mcp.md#将单条正文保存到电脑) 将已保留的正文直接存到电脑，工具只返回文件路径和元数据。
- **控制返回量**　MCP 对会话和记录查询的单份结果按约 4,000 token 估算预算，另设 6,000 字节上限。若结果带有 `mcpOmitted`，请核对省略的内容。详见[查询限制](docs/mcp.md#通过-mcp-分析大批记录)。

APK 内置 macOS Apple Silicon、Windows x64 和 Linux x64 版电脑程序。通过局域网或 ADB 转发[配对一次](docs/remote.md#首次配对)，即可使用网页、CLI 和 MCP。也可以先用[商城样例](docs/remote.md#用商城样例核对网页和-mcp)核对结果。

---

## 快速上手

从 [GitHub Releases](https://github.com/Cernit/AxiomCap/releases) 下载并安装 APK（支持 **Android 10 及以上的 arm64-v8a 设备**）。

### 方式一：0 门槛体验深度分析（无需抓包或证书）

打开底栏「分析 → 练习」，内置 3 套离线会话（商城练习、库存与重试、多协议与改包）。在商城练习中[对比两次用券结果](docs/sessions.md#对比两次用券结果)，查看业务码与响应正文差异。也可以在「数据」中[追踪订单 8721](docs/getting-started.md#离线练习)，查看它在 HTTP、gRPC 和 WebSocket 中的记录。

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
- **电脑与 AI**：[电脑配对、Web 与 MCP 配置](docs/remote.md) · [手机、网页与 MCP 功能对照](docs/features.md) · [用 MCP 边抓边分析](docs/mcp.md)
- **构建与架构**：[完整文档目录](docs/README.md) · [源码构建与发布](docs/build.md) · [反馈问题](https://github.com/Cernit/AxiomCap/issues) · [MIT 许可证](LICENSE)

---

## 其他

1. ssl unpinning

这个可以算是特色之一，是最核心的部分。
整个设计也是我提出的，不过ai帮我实现了大量细节，这一点如果人来实现相当麻烦。
在我看来证书重放是更强更好的下一代 unpinning 实现。是从问题的根源出发，也更加符合MITM。

目前已经比较完善，后续遇到问题都会修复和添加更多新特性，更底层，更隐蔽。
对于Go/Rust静态链接的tls，然后做ssl pinning，这个还在考虑中。一方面是这种程序在android上并不多，另外一方面是这里会破坏现有实现。我找到了一个好的路径去实现会做。

libUE4\.so / libUnreal\.so / libunity\.so 之类的暂时不考虑支持。
一方面和上述的一样，他们是内联了openssl之类的，hook就回退到了按符号查找。
另外一方面这些库大多数是游戏在用，很多游戏会有一定的反作弊手段，对 .text 完整性做检测等等千奇百怪的手段，这已经超过一个普通开源软件的能力范畴了。

另外设计理念上不做强对抗，也就是目标如果强行做某些检测，RASP/注入检测等/某些针对性的检测，不会尝试绕过。
不过整个模块是开源的，设计思路也是公开的，你自己用frida或者修改这个模块都与我无关。

2. 协议支持

设计理念上所有主流协议都要兼容，这里的协议是广泛意义上的，应用层协议或传输层的协议等等都应该支持。
目前来说http/1、http/2、http/3、ws、mqtt等等都做了支持。
对于私有协议，原则上不做支持，但是应该开放扩展出来用户可以自己写插件支持（暂时还未做到）

3. 抓包对性能的影响

目标是要尽量降低到最低。
目前对于游戏来说，我实测了部分网络游戏，抓包对延迟的影响低于10ms。这里可能还没能做到无感，未来还会继续优化。

4. mTLS、 keylog、插件等

mTLS 这里暂时还没完全想好，我感觉导入密钥这种不是很好的设计，面对动态下发的密钥的情况就不是很方便。keylog 也是类似的。既然有zygisk模块，我觉得可能有办法能寻找到更好的实现思路。

插件也是非常重要的一部分，甚至是希望像burpsuite插件那样强大。这里设计还未完全定下来。

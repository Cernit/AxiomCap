<p align="center">
  <img src="docs/images/logo.svg" width="76" alt="AxiomCap Logo">
</p>
<h1 align="center">AxiomCap</h1>

<p align="center">
  <strong>Android 全协议抓包、深度分析与 AI 联动调试工具</strong><br>
  免 Frida 绕过 SSL Pinning · 不占 VPN 也能抓 · 类 Burp Suite 手机端调试体验 · 一键连电脑大屏与 AI
</p>

<p align="center">
  <a href="README.md">English</a> ·
  <strong>简体中文</strong>
</p>

<p align="center">
  <a href="https://github.com/Cernit/AxiomCap/releases"><strong>下载 APK</strong></a> ·
  <a href="#核心亮点">核心亮点</a> ·
  <a href="#快速上手">快速上手</a> ·
  <a href="docs/ssl-unpinning_CN.md">SSL Unpinning</a> ·
  <a href="docs/remote_CN.md">电脑与 AI</a> ·
  <a href="docs/README_CN.md">完整文档</a>
</p>

---

大多数手机抓包工具只能占着系统 VPN 看一长串 HTTP 流水账。AxiomCap 把**抓包、HTTPS 解密、接口分析、主动改包**与**电脑 / AI 协作**整合在一起，无论手机有没有 Root，都能顺手查清一次请求从发起到返回的全过程。

## 核心亮点

### 1. 更干净的 SSL Unpinning：证书链重放

传统方案（如 Frida、Xposed）通常需要在 App 里逐个找类名、强行跳过证书校验，不仅部署繁琐，遇到代码混淆也容易失效。AxiomCap 采用**证书链重放**思路：通过一个轻量 Zygisk 模块与代理配合，在连接握手时把真实服务器的证书链原样呈给 App，让 App 自身的校验逻辑自然通过。

- **免重型框架、不怕混淆**：不依赖 Frida 或 Xposed，无需针对不同 App 找类名适配；默认仅在抓包期间生效，停止抓包即恢复正常校验，不削弱日常安全。
- **主流技术栈基本全覆盖**：支持原生 Android（OkHttp / WebView / Cronet）、Flutter、常见 C/C++ 网络库、HTTP/3 及纯 IP 连接；断点、改包、脚本等功能照常可用，未选中应用不残留，遇到异常自动熔断防闪退。
- **按需刷入，应用内一键导出**：系统证书模块（`axiomcap-ca.zip`，不依赖 Zygisk）与证书绕过模块（`axiomcap-unpin.zip`）彼此独立，支持 Magisk / KernelSU / APatch。

详细原理、覆盖范围与配置步骤见 [SSL Unpinning 指南](docs/ssl-unpinning_CN.md) · [模块源码](zygisk/)。

---

### 2. 不占 VPN 也能抓，无 Root 也能用

不想顶掉手机上正在用的 VPN，或者手头只有一台未 Root 的测试机？AxiomCap 提供三种按应用抓包的方式，按设备情况选即可，分析、改包与 AI 能力全部共用：

| 抓包方式 | 占用系统 VPN | 需要 Root | 适合场景与主要能力 |
| --- | :---: | :---: | --- |
| **Root 透明代理** | **不占用** | 需要 | 有 Root 且想保留现有 VPN 的主力方式；完整支持 HTTPS、证书绕过、HTTP/3、改包/断点与 TCP/UDP |
| **eBPF 只读旁路** | **不占用** | 仅采集端需要 | **无需安装证书**即可只读查看 HTTP/1.x、HTTP/2，适合不便装证书、只想观察流量的场景 |
| **本地 VPN** | 占用 | **无需** | **无 Root 手机开箱即用**；同样支持 HTTPS、HTTP/3、改包/断点、TCP/UDP 与原始包导出 |

Root 模式会自动适配设备的转发链路，无需手动配置网络规则。详细差异与探测说明见 [选择抓包方式](docs/getting-started_CN.md#选择抓包方式)。

---

### 3. 不止看 HTTP：覆盖常见接口到游戏 TCP / UDP

常见接口、实时推送和底层连接都在同一个会话里统一查看：

| 场景 | 支持范围 |
| --- | --- |
| **网页与常见接口** | HTTP/1.x、HTTP/2、**HTTP/3（QUIC）**、HTTPS（含纯 IP 连接） |
| **实时消息与长连接** | WebSocket / WSS、SSE 事件流、明文 MQTT |
| **gRPC 与 Protobuf** | 支持 gRPC、gRPC-Web、Connect；导入 `.proto` 文件即可自动还原字段结构（[详情](docs/grpc_CN.md)） |
| **网络与握手详情** | DNS、DoH，以及 TLS / QUIC 握手信息 |
| **游戏与自定义协议** | 直接查看 **TCP 双向内容**（支持自定义分帧）和 **UDP 收发数据**；也可按单个应用额外录制原始包并**导出 PCAPNG**（[详情](docs/packets_CN.md)） |

---

### 4. 类 Burp Suite 调试体验，手机上直接定位问题

AxiomCap 借鉴了 **Burp Suite** 的顺手工作流，把桌面端常用的改包与排查能力搬到手机上，不再只能对着海量列表肉眼翻找：

- **顺手的主动调试工具**：内置多标签**重发器（Repeater）**、请求/响应**断点拦截**、**快速改包**、**JavaScript 改写脚本**（支持离线试跑）、**报文对比**、**编码/解码工具**、**本地 Mock**（如模拟先 503 再 200）、**弱网模拟**与可扩展插件。
- **自动归类接口与耗时统计**：自动合并动态路径（例如把 `/v2/orders/8721` 和 `/v2/orders/8722` 归为 `GET /v2/orders/{id}`），按站点和接口汇总请求量、异常数、慢请求排行及耗时分布（P50 / P95）。
- **跨协议追踪一个业务值**：搜索订单号、优惠码或任意字段名，立刻列出它在 **HTTP、gRPC 和 WebSocket** 中出现过的所有位置与变化过程。
- **多维对比与失败串联**：除了对比两条报文的字段差异，还支持打时间标记对比两次操作前后的全部请求变化、对比不同会话，并自动关联失败与后续重试。
- **长时间抓包也能流畅回看**：支持大体积会话与大正文保存，同时支持导入导出 HAR 和会话文件（具体容量上限见 [长会话与大正文](docs/sessions_CN.md#长会话与大正文)）。

| [定位失败与重试](docs/sessions_CN.md#找到失败后的重试) | [跨协议追踪订单号](docs/getting-started_CN.md#离线练习) | [业务码与响应正文对比](docs/sessions_CN.md#对比两次用券结果) |
| :---: | :---: | :---: |
| ![同一商品查询先返回 503，随后返回 200](docs/images/retry.png) | ![在 HTTP、gRPC 和 WebSocket 消息中追踪订单 8721](docs/images/order-trace.png) | ![两次响应都是 200，业务码和优惠门槛却不同](docs/images/coupon-diff.png) |

---

### 5. 连上电脑大屏，还能让 AI 边抓边分析

在手机小屏上看长报文不够方便，或者想让 AI 直接帮着查 Bug？AxiomCap 原生支持**电脑网页工作区**、**命令行（CLI）**和 **AI（MCP）** 联动：

- **先看统计再查细节，省 Token 不爆上下文**：筛选、聚合统计和报文对比都在手机本地完成。AI 可以先查看接口异常和耗时概览，再按需读取关键请求或对比两次响应；遇到大体积正文还能直接保存到电脑本地文件，避免把海量原始流量塞进对话。
- **开箱即用，配对一次多端通用**　APK 已内置 macOS（Apple 芯片和 Intel）、Windows x64 和 Linux（x64 和 ARM64）客户端。Linux 版无需 glibc。通过局域网、USB（ADB）或在手机本机[配对一次](docs/remote_CN.md#首次配对)即可同时使用网页大屏、CLI 和 MCP。

想先看实际效果，可以用内置的[商城样例](docs/remote_CN.md#用商城样例核对网页和-mcp)体验网页与 AI 联动；MCP 用法与查询限制见 [用 MCP 边抓边分析](docs/mcp_CN.md)。

---

## 快速上手

从 [GitHub Releases](https://github.com/Cernit/AxiomCap/releases) 下载并安装 APK（支持 **Android 10 及以上、arm64-v8a 设备**）。

### 方式一：免抓包、免证书，先用内置练习上手

打开底栏「分析 → 练习」，内置了 3 套离线演示会话（商城练习、库存与重试、多协议与改包）。你可以直接体验[对比两次用券结果](docs/sessions_CN.md#对比两次用券结果)，或在「数据」里[跨协议追踪订单 8721](docs/getting-started_CN.md#离线练习)。

### 方式二：在手机上开始抓包

1. **选择目标应用**：在「抓包 → 目标应用 → 指定应用」勾选要调试的 App 并确认。
2. **选择抓包方式**：无 Root 设备选 **本地 VPN**（首次按系统提示授权即可）；有 Root 且不想断开现有 VPN 时，选 **Root 透明代理**。
3. **按需配置 HTTPS 解密与证书绕过**：
   - **普通 HTTPS**：在「抓包 → HTTPS 解析」导出证书——无 Root 导出 `.crt` 安装为用户证书（需目标测试包信任用户证书）；Root 设备推荐导出 `axiomcap-ca.zip` 刷入 Magisk / KernelSU / APatch 后重启（不依赖 Zygisk）。
   - **遇到 SSL Pinning**：在「抓包 → 证书固定绕过」导出独立的 `axiomcap-unpin.zip` 刷入并重启，开启开关即可直接解析明文。详见 [SSL Unpinning 指南](docs/ssl-unpinning_CN.md)。
4. **开始抓包与回看**：点击「开始抓包」，切到目标 App 操作后返回 AxiomCap 即可实时查看记录、对比和重发；点击「停止」自动保存会话。

### 方式三：连接电脑网页或接入 AI

在手机「工具 → 远程连接/AI」选择「局域网」或「ADB 转发」并开启：

- **接入 AI**：点击「复制给 AI」发送给支持终端的 AI 客户端（如 Claude Code、Codex 等），核对手机上的 6 位配对码即可让 AI 边抓边分析。
- **打开电脑网页大屏**：配对后在电脑运行 `axiomcap-mcp web`，即可在浏览器里查看和调试。

---

> **合规与安全提示**：仅用于调试已获授权的应用与服务。远程连接开启期间，已配对的电脑可读取会话、启停抓包、修改配置及重放请求，请仅配对可信设备并妥善保管本地私钥。

---

## 文档导航

- **入门与抓包**：[安装与第一次抓包](docs/getting-started_CN.md) · [SSL Unpinning 指南](docs/ssl-unpinning_CN.md) · [gRPC 与 Protobuf](docs/grpc_CN.md) · [连接内容与原始包](docs/packets_CN.md)
- **分析与调试**：[分析与保存会话](docs/sessions_CN.md) · [重发、规则、脚本与插件](docs/rules_CN.md) · [插件 API](docs/plugins_CN.md)
- **电脑与 AI**：[电脑配对、Web 与 MCP 配置](docs/remote_CN.md) · [手机、网页与 MCP 功能对照](docs/features_CN.md) · [用 MCP 边抓边分析](docs/mcp_CN.md)
- **构建与更多**：[完整文档目录](docs/README_CN.md) · [源码构建与发布](docs/build_CN.md) · [反馈问题](https://github.com/Cernit/AxiomCap/issues) · [MIT 许可证](LICENSE)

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

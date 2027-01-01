# SSL Unpinning（证书链重放）使用与原理

[项目首页](../README_CN.md) · [English](ssl-unpinning.md) · [文档目录](README_CN.md) · [HTTPS 解析](getting-started_CN.md#https-解析与证书固定绕过) · [Zygisk 模块源码](../zygisk/)

在 Android 7 及以上，系统默认不信任用户证书；即便将抓包 CA 装进系统证书库，启用了 **SSL Pinning（证书固定）** 或 Certificate Transparency（CT）校验的应用仍会拒绝 MITM 证书。

AxiomCap 提供了一套**代理与 Zygisk 双向协同的「证书链重放（Certificate Replay）」方案**，在保持极轻原生体积与严格安全边界的前提下，通杀大多数 Java 与 Native 证书固定场景，且完整保留断点、改包、脚本、本地 Mock 与 HTTP/3。

---

## 为什么是「证书链重放」而不是传统 Hook？

传统 Frida / Xposed 模块无法控制 MITM 代理，只能在目标 App 的上层代码里逐个查找 `CertificatePinner`、`TrustManager`、`HostnameVerifier`、`Cronet` 等类名并强行改写返回值。这种方式有三个天然短板：

1. **抗混淆能力弱**：类名混淆、Dex 加固、OkHttp `Interceptor` 或自研校验读取 `SSLSession.getPeerCertificates()` 后即刻失效。
2. **重型依赖与高暴露面**：通常需要 LSPlant / Frida / Xposed 等庞大注入框架，耦合 ART 私有符号，跨 Android 版本维护成本高。
3. **破坏安全边界**：无条件放行证书校验会连带通过 Canary Pin 探针（故意校验错误证书以检测劫持），甚至弱化无关连接的安全性。

**AxiomCap 的做法从根源出发**：几乎所有 SSL Pinning 失败的原因，都是目标进程在 TLS 层读到的对端证书链是 `[MITM_Leaf, AxiomCapCa]`，而不是真实上游服务器的 `[Real_Leaf, Real_Intermediate, ...]`。

```text
目标 App TLS 校验出口                    AxiomCap MITM 代理（engine/）
       │                                          │
       │  1. 发起 TLS / QUIC 握手                 │  2. 代理镜像 App ClientHello（uTLS）
       ├─────────────────────────────────────────►│     单连接预连真实上游，获取真实证书链 + SCT + OCSP
       │                                          │
       │  3. 签发 MITM 叶子证书 + 会话 HMAC 认证  │
       │◄─────────────────────────────────────────┤     携带经本会话 MAC 认证的真实上游证书包
       │                                          │     （支持扩展传输或 SHM 零自定义 OID 传输）
       ▼
Zygisk 轻量模块（zygisk/）
  · 校验本机当前抓包会话 MAC（停采/轮换即失效）
  · 在 Conscrypt JNI / OpenSSL·BoringSSL PLT / SSL_SESSION 出口原样重放真实上游链 + SCT + OCSP
  · ca_bound 模式下照常执行 App 自身的 TrustManager / verify 回调，不强行放行非法证书
```

---

## 核心特性

- **零重型 Hook 框架**：不依赖 Frida、Xposed 或 LSPlant，不碰 ART 私有内部结构，仅依靠极精简的原生 C++ 模块与轻量 ELF 扫描器。
- **默认 `ca_bound` 安全模式**：仅当对端证书携带本机当前抓包会话 HMAC 认证时才重放上游链，并**以应用自身校验真实上游链的结果为准**（抵御 Canary Pin）；停止抓包或切换直连后行为与未安装模块一致。需要兜底时也可按需切换为「宽容模式（仅抓包期间生效）」。
- **全栈 TLS 覆盖**：
  - **Java / Conscrypt**：覆盖 `X509TrustManager`、`X509TrustManagerExtensions`、OkHttp `CertificatePinner` / `Interceptor`、Retrofit / Ktor / Apollo、自定义 `HostnameVerifier`；动态 Conscrypt 路径下采用最小化特征（无需 Priority-1 Provider 注入）。
  - **Native OpenSSL / BoringSSL**：PLT 出口与 `SSL_SESSION` 映射一致重放，保留原始 verify 回调真实执行，覆盖 `libcurl`、C++ SDK 等 Native 握手后校验。
  - **Cronet / WebView**：处理系统 CA 挂载后 `X509Util.isKnownRoot` 触发的 Pinning / CT 拦截。
  - **HTTP/3（QUIC）**：同步支持 QUIC 握手与 Cronet QUIC TrustManager 协同重放。
  - **Flutter / 静态 BoringSSL**：内置 ARM64 静态 TLS 符号/特征扫描。
  - **无 SNI / 纯 IP TLS**：支持纯 IP 目标和无 SNI 握手的解密与 `ca_bound` 校验。
- **低特征与低延迟协同**：代理侧支持 **uTLS 镜像 App 原始 ClientHello 指纹**与**单连接预连**（不额外发起独立 probe 握手，降低首连开销）；支持通过共享内存（SHM）传递上游证书包，避免在证书中暴露自定义 OID；通过 SHM 实现配置实时热同步。
- **安全与稳定机制**：
  - **系统 CA 与绕过模块完全解耦**：仅需解析普通 HTTPS 时只需安装 `axiomcap-ca.zip`（纯 Shell 挂载，**不依赖 Zygisk**）；只有遇到证书固定时才需要安装 `axiomcap-unpin.zip`。
  - **未选中应用零残留卸载**：目标范围之外的进程自动卸载模块，不驻留不干扰；模块二进制不含 `PT_TLS` 与用户侧全局析构器，避免 `DLCLOSE` 卸载风险。
  - **严格 3 个应用上限**：证书固定绕过最多同时指定 **3 个应用**；超出 3 个、或选择全部应用 / 排除模式时不会生效（App 端与 Companion 双端强校验），防止全量注入拖慢系统或误伤风控/桌面进程。
  - **崩溃自动熔断（Breaker）**：若某目标应用在初始化阶段连续异常退出，自动触发该应用的熔断保护，防止闪退循环；可在设置页查看原因并一键重置。

---

## 快速配置步骤

### 前提条件

- 已获取 Root 权限（支持 **Magisk**、**KernelSU**、**APatch**）。
- 已开启 **Zygisk**（原生 Zygisk，或 **ZygiskNext** / **ReZygisk**）。
- 仅在已获授权调试的应用与测试设备上启用。

### 第一步：安装系统证书模块（`axiomcap-ca.zip`）

1. 在 AxiomCap「抓包 → HTTPS 解析」点击 **导出系统证书模块**，保存 `axiomcap-ca.zip`。
2. 在 Magisk / KernelSU / APatch 中刷入该 ZIP 并重启设备。
3. 重启后回到「抓包 → HTTPS 解析」，确认证书状态显示就绪。

> 若目标应用未启用证书固定，完成这一步即可正常解密 HTTPS，无需安装下面的绕过模块。

### 第二步：安装证书固定绕过模块（`axiomcap-unpin.zip`）

1. 在「抓包 → 证书固定绕过」点击导出 `axiomcap-unpin.zip`。
2. 在 Magisk / KernelSU / APatch 中刷入该 ZIP 并重启设备。
3. 重启后回到「抓包 → 证书固定绕过」，确认模块状态显示 **绕过模块已就绪**。

### 第三步：开启绕过并选择范围

1. 打开 **绕过证书固定** 开关（默认关闭）。
2. **作用范围**：建议保持 **跟随当前抓包目标**（也可切换为自定义应用范围）。注意绕过最多同时支持指定 **3 个应用**；若当前抓包目标是全部应用或超过 3 个，请切换为自定义应用范围选择最多 3 个应用，否则绕过不会生效。
3. **策略模式**：推荐使用默认的 **仅放行本机抓包证书（`ca_bound`）**；仅在特殊兼容性调试时切换「宽容模式」。
4. 若目标应用在开启开关或变更配置前已在后台运行，页面会直接提示并给出 **重启目标应用** 按钮，点一下即可冷启动加载最新配置。
5. 回到抓包首页，选择 **Root 透明代理**（无需 VPN）或 **本地 VPN**，确认「HTTPS 解析」已启用，点「开始抓包」。

---

## 排查与维护

| 现象 | 处理建议 |
| --- | --- |
| 模块状态提示「未检测到 Zygisk」 | 在 Root 管理器中开启 Zygisk，或安装 ZygiskNext / ReZygisk 后重启设备。 |
| 开启后仍报证书校验失败 | 确认目标应用在开启绕过后已**重新启动**；确认「HTTPS 解析」未设为全部透传，且域名未在透传名单中；在「分析 → 分析工具 → 抓包诊断」核对 TLS 失败原因。 |
| 提示应用已触发熔断 | 查看「证书固定绕过」中的熔断原因（如静态 TLS 扫描或应用层初始化异常），可在高级选项按层排查，确认后点击重置熔断。 |
| 升级 AxiomCap 后提示模块版本较旧 | 重新导出最新 `axiomcap-unpin.zip` 覆盖刷入并重启一次即可无缝升级。 |

---

## 边界与非目标

为了保持架构清晰与长期可维护性，本模块明确划定以下边界：

- **不做强反检测对抗**：不尝试绕过专门针对进程注入的 RASP、`/proc/self/maps` 扫描、GOT/PLT 或 `.text` 完整性校验、多信号综合风控。内核或挂载隐藏属于外部环境范畴（如 Shamiko / SUSFS），不在 AxiomCap 项目职责内。
- **静态私有 TLS 栈**：Go `crypto/tls`、Rust `rustls` 以及高度裁剪去符号的私有 BoringSSL 内部回调尚未纳入通用自动覆盖。
- **完全开源透明**：完整实现均公开在 [`zygisk/`](../zygisk/) 与 [`engine/upstream_cert.go`](../engine/upstream_cert.go)、[`engine/upstream_hello.go`](../engine/upstream_hello.go) 中，欢迎查阅与审阅。

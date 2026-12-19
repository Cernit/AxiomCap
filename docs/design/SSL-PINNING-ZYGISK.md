# AxiomCap 一体化 Zygisk 模块设计方案（系统 CA + SSL Pinning 绕过）

本文档为 AxiomCap 的 SSL Pinning（证书固定）解决方案提供完整的产品交互、系统架构、协议规范、安全约束与分期落地计划，供后续会话直接按里程碑实现与验收。

相关现有实现参考：

- CA 证书与现有模块导出：[DebugCa.kt](../../app/src/main/java/dev/axiomcap/DebugCa.kt)、[install-ca.sh](../../app/src/main/assets/ca/install-ca.sh)、[CertificateSettings.kt](../../app/src/main/java/dev/axiomcap/CertificateSettings.kt)
- MITM 证书签发：[engine/certificate.go](../../engine/certificate.go)
- Root 脚本与安全校验风格：[RootProxy.kt](../../app/src/main/java/dev/axiomcap/RootProxy.kt)、[root_proxy.sh](../../app/src/main/assets/root_proxy.sh)、[ManagedObserver.kt](../../app/src/main/java/dev/axiomcap/ManagedObserver.kt)
- 原生构建链路：[engine/build.sh](../../engine/build.sh)、[app/build.gradle.kts](../../app/build.gradle.kts)
- 目标应用范围与选择器：[CaptureApps.kt](../../app/src/main/java/dev/axiomcap/CaptureApps.kt)、[AppPicker.kt](../../app/src/main/java/dev/axiomcap/AppPicker.kt)
- 诊断与对比页面：[Diagnosis.kt](../../app/src/main/java/dev/axiomcap/Diagnosis.kt)、[CaptureMethodGuide.kt](../../app/src/main/java/dev/axiomcap/CaptureMethodGuide.kt)

---

## 1. 背景与目标

### 1.1 问题现状

当前 AxiomCap 具备三种抓包方式：

1. **本地 VPN / Root 透明代理（MITM）**：支持 HTTP/1.x、HTTP/2、HTTP/3 (QUIC)、断点、快速改包、JS 脚本、插件与重放，但需要目标应用信任 AxiomCap CA。现有 [DebugCa.kt](../../app/src/main/java/dev/axiomcap/DebugCa.kt#L127-L158) 导出的 Magisk/KernelSU 模块仅解决「Android 7+ 不信任用户证书」，无法解决应用主动实施的 SSL Pinning。
2. **eBPF 旁路（eCapture）**：可免证书只读查看部分 HTTPS，但限制明显——仅支持只读（无法断点、改包、Mock）、强依赖内核版本与特定 BoringSSL 内部结构偏移、不支持 HTTP/3、对非系统 TLS 库覆盖有限。

### 1.2 核心目标

为 Root + Zygisk 测试设备提供**零第三方框架依赖**（不依赖 LSPosed、Frida）的一体化方案：

1. **合二为一**：将现有「系统 CA 安装模块」升级为「系统 CA + SSL Pinning 绕过」一体化 Magisk / KernelSU / APatch Zygisk 模块，用户只需导出、刷入、**重启一次手机**。
2. **动态控制，无需重刷重启**：后续在 AxiomCap 内开关绕过、切换目标应用、甚至更新 `DebugCa`，均通过 Zygisk Companion 动态生效，仅需重启目标应用，无需重新生成 ZIP 或重启手机。
3. **保留全部 MITM 能力**：解除 Pinning 后流量继续走本地 VPN 或 Root 透明代理，HTTP/3、断点、改包、脚本、本地 Mock、弱网模拟全部可用。
4. **最小影响面与密码学边界**：
   - 未选中的进程在注入阶段立即 `dlclose` 卸载自身，零残留、不影响银行/系统/日常应用；
   - 默认采用 **CA 绑定型定向放行（`ca_bound`）**——仅当服务端下发的叶子证书经密码学验签确认由**本机 AxiomCap `DebugCa`** 签发时才放行，不会在全局或非抓包期间削弱设备的 TLS 安全性。
5. **覆盖绝大多数常见场景**：两期完成后覆盖约 80%–90% 的常见 Android 应用（系统 Conscrypt / NetworkSecurityConfig / 自带 OpenSSL & BoringSSL / Cronet & WebView / Flutter / OkHttp `CertificatePinner` / 自定义 `X509TrustManager`）。

### 1.3 明确非目标（边界）

- **不追求 100% 通杀**：不针对强 RASP / 银行 / 游戏加固的 anti-hook / `.text` 完整性检测做专门对抗；不承诺覆盖静态链接的 Go (`crypto/tls`)、Rust (`rustls`) 或完全私有加密协议。
- **不支持无 Root 设备**：无 Root 设备保持现有 `.crt` 导出与本地 VPN 体验不变，不增加干扰项。
- **不替代 eCapture**：eCapture 继续作为无 Zygisk / 免装 CA 场景的只读备选方案。
- **严禁全局弱化证书校验**：默认绝不无条件 `return OK`，不向模块 ZIP 或配置中写入 `DebugCa` 私钥。

---

## 2. 总体架构与核心决策

### 2.1 架构总览

```text
┌──────────────────────────────────────────────────────────────────────────┐
│                           AxiomCap (Android App)                         │
│  ┌─────────────────────┐  ┌──────────────────────┐  ┌─────────────────┐  │
│  │ CertificateSettings │  │ UnpinController      │  │ DiagnosisPage   │  │
│  │ 一键导出统一模块 ZIP  │  │ 通过 su+unpin_ctl.sh │  │ 展示模块状态/命中 │  │
│  │ 开关/目标/状态展示    │  │ 原子写入配置/读状态   │  │ 与失败归因建议    │  │
│  └──────────┬──────────┘  └──────────┬───────────┘  └────────▲────────┘  │
└─────────────┼────────────────────────┼───────────────────────┼───────────┘
              │ 首次导出刷入            │ su 原子读写             │ 读取状态
              ▼                        ▼                       │
┌───────────────────────────┐  ┌───────────────────────────────┴───────────┐
│ /data/adb/modules/        │  │ /data/adb/axiomcap/ (0700, root:root)     │
│   axiomcap_ca/            │  │   ├── config.v1      (App -> Companion)   │
│   ├── module.prop (v2)    │  │   ├── module.state   (启动/CA挂载状态)     │
│   ├── ca/<hash>.0         │  │   ├── status.v1      (Companion -> App)   │
│   ├── post-fs-data.sh     │  │   └── breaker.state  (每包崩溃熔断状态)    │
│   ├── service.sh          │  └───────────────────────▲───────────────────┘
│   ├── uninstall.sh        │                          │ root 读写
│   └── zygisk/             │  ┌───────────────────────┴───────────────────┐
│       ├── arm64-v8a.so    │  │ Zygisk Companion (root 进程，按需拉起)      │
│       ├── x86_64.so       │  │  - 校验配置、黑名单与熔断状态               │
│       └── armeabi-v7a.so* │  │  - 向目标进程返回精简二进制策略与 DebugCa   │
└───────────────────────────┘  │  - 接收命中计数/初始化结果/降级事件并落盘   │
                               └───────────────────────▲───────────────────┘
                                                       │ Unix Socket FD
                               ┌───────────────────────┴───────────────────┐
                               │ 目标 App 进程 (Zygisk API v4 模块)          │
                               │  1. 非目标/黑名单/熔断 -> DLCLOSE 彻底卸载  │
                               │  2. 目标进程:                              │
                               │     - Phase 1: Native Hooks (ByteHook +   │
                               │       ShadowHook) + ECDSA P-256 验签器     │
                               │     - Phase 2: Java/ART Hooks (LSPlant,   │
                               │       不兼容系统自动降级为仅 Native)        │
                               └───────────────────────────────────────────┘
```

### 2.2 已拍板的关键设计决策

| 决策项 | 选定方案 | 理由 |
| --- | --- | --- |
| **模块 ID 与向后兼容** | 复用现有 `id=axiomcap_ca`，升级 `version=2.0`、`versionCode=2` | 老用户刷入新版 ZIP 可无缝原地升级，避免两个模块同时 bind mount 系统 CA 目录冲突；未开 Zygisk 的 Root 环境会自然忽略 `zygisk/` 目录，CA 挂载完全兼容 |
| **原生二进制分发方式** | 构建期通过 NDK 编译并内置到 APK `assets/zygisk-unpin/`（与 [engine/build.sh](../../engine/build.sh) 内置 `root-tun` 保持一致），同时抽象 `ZygiskPayloadProvider` 接口 | 离线一键导出体验最好、构建期完整性可控；保留接口抽象以便未来如发商店版时切换为按需 SHA-256 下载（类似 `CollectorPackage`） |
| **ABI 支持** | 默认打包 `arm64-v8a`、`x86_64`；提供 `-Paxiom.zygisk32=true`（默认开启，仅针对 Zygisk 模块资产，不改变主 APK 的 64 位 `jniLibs`）额外产出 `armeabi-v7a.so` | 主 App 仍保持纯 64 位，但少数仅含 32 位 `.so` 的目标 App 也能正常注入 |
| **配置控制机制** | 一次刷入 + Zygisk Companion 读取 `/data/adb/axiomcap/config.v1` | 切目标、开关、CA 续期均无需重刷和重启手机；`0700 root:root` 权限避免被普通应用探测或篡改 |
| **默认放行策略** | 默认 `ca_bound`（密码学验签叶子证书确由本机 `DebugCa` 签发），提供需二次确认的限时 `permissive` 排查兜底 | 即使目标进程已注入 Hook，在停止抓包后因公网无本机 `DebugCa` 签发证书，正常 HTTPS 校验 100% 原样生效，既安全又无需每次停抓包就强杀目标 App |
| **实施节奏** | 分两期交付：**一期（Native 层 + CA 合一 + 动态控制 + 熔断诊断）** → **二期（模块内嵌入应用层 Java/ART Hook 补齐 OkHttp）** | 一期最稳、跨 Android 10–17 风险最低且能立即投入使用；二期在同一模块上增量演进，且支持优雅降级 |

---

## 3. 一体化模块打包与生命周期规范

### 3.1 模块 ZIP 目录结构

由 [DebugCa.kt](../../app/src/main/java/dev/axiomcap/DebugCa.kt)（或拆出的 `ZygiskModuleBuilder.kt`）在设备端动态打包输出 `axiomcap-module.zip`：

```text
axiomcap-module.zip
├── module.prop
├── ca/
│   └── <subjectHash>.0           # 本机 DebugCa PEM（不含私钥）
├── post-fs-data.sh               # 挂载系统/APEX CA + 初始化 /data/adb/axiomcap/ 目录
├── service.sh                    # 延迟重试 CA 挂载 + 写入 /data/adb/axiomcap/module.state
├── uninstall.sh                  # 模块卸载时清理 /data/adb/axiomcap/
└── zygisk/
    ├── arm64-v8a.so              # 16 KiB 页对齐、strip、隐藏非导出符号
    ├── x86_64.so
    └── armeabi-v7a.so            # 可选（由构建开关控制）
```

`module.prop` 内容：

```ini
id=axiomcap_ca
name=AxiomCap HTTPS & SSL Unpinning
version=2.0.0
versionCode=200
author=AxiomCap
description=Install AxiomCap system CA and scoped SSL pinning bypass for authorized debugging.
```

> 约定：`versionCode` 与二进制内置常量 `AXIOM_MODULE_VERSION_CODE = 200` 保持一致，便于 AxiomCap 检测已刷入模块是否落后于当前 App 版本并提示更新。

### 3.2 启动脚本职责

- **`post-fs-data.sh`**：
  1. 保留现有 [install-ca.sh](../../app/src/main/assets/ca/install-ca.sh) 的全部安全挂载逻辑（Android 14+ 优先 `/apex/com.android.conscrypt/cacerts`，保留原有根证书与 SELinux label，只读 tmpfs bind mount）。
  2. 初始化 `/data/adb/axiomcap` 目录（`mkdir -p`、`chown 0:0`、`chmod 0700`）。
  3. 如果 `/data/adb/axiomcap/config.v1` 不存在，不自动开启绕过（默认静默关闭，直到用户在 AxiomCap 内主动开启）。
  4. 写入 `/data/adb/axiomcap/ca_bundled.der`（或由 `ca/<hash>.0` 派生），作为未配置动态 CA 时的只读参考。
- **`service.sh`**：
  1. 复用 `install-ca.sh` 做延迟挂载重试（兼容 APEX 挂载较晚的 ROM）。
  2. 原子写入 `/data/adb/axiomcap/module.state`：记录 `module_version_code`、`ca_mounted`（0/1）、`ca_store_path`、`boot_id`（读取 `/proc/sys/kernel/random/boot_id`）。
- **`uninstall.sh`**：
  1. 删除 `/data/adb/axiomcap/` 目录及其下配置、状态和熔断记录，不留残留。

---

## 4. 运行时配置、Companion IPC 与安全协议

### 4.1 配置文件 `/data/adb/axiomcap/config.v1`

采用严格的**行式 `key=value` UTF-8 文本格式**（文件上限 32 KiB），避免在 root Companion 与目标进程中引入 JSON 解析攻击面。

```ini
version=1
generation=42
enabled=1
capture_active=1
capture_expires_at=1797676800
session_id=550e8400-e29b-41d4-a716-446655440000
mode=ca_bound
enable_native=1
enable_java=0
enable_flutter=1
ca_sha256=<64位小写hex>
ca_der_b64=<Base64编码的DebugCa X.509 DER>
scope=include
package=dev.netlab
package=com.example.demo
```

字段约束：

| 字段 | 类型与约束 | 说明 |
| --- | --- | --- |
| `version` | 固定 `1` | 协议版本，不识别时 Companion 视为关闭 |
| `generation` | 单调递增 64 位整数 | 每次配置更新递增，用于判断已运行进程是否落后于当前配置 |
| `enabled` | `0` 或 `1` | 模块绕过总开关；为 `0` 时所有应用立即 `DLCLOSE` |
| `capture_active` | `0` 或 `1` | AxiomCap 当前是否处于可控抓包（VPN / Root 代理）中 |
| `capture_expires_at` | Unix 秒时间戳 | `capture_active=1` 的软租约（如每次抓包心跳续期 +120 秒），防止 App 被系统强杀导致 `capture_active` 永久卡在 `1` |
| `mode` | `ca_bound` 或 `permissive` | 默认 `ca_bound`。`permissive` 仅在 `capture_active=1` 且未超 `capture_expires_at` 时有效 |
| `enable_native` | `0` 或 `1` | 一期 Native Hook 开关（默认 `1`） |
| `enable_java` | `0` 或 `1` | 二期 Java/ART Hook 开关（一期固定 `0`，二期默认 `1`） |
| `enable_flutter` | `0` 或 `1` | `libflutter.so` 特征匹配开关（默认 `1`，若遇到特定设备崩溃可单独关闭） |
| `ca_sha256` | `^[0-9a-f]{64}$` | 本机 `DebugCa` DER 的 SHA-256 |
| `ca_der_b64` | Base64，解码后 ≤ 8 KiB | 本机 `DebugCa` DER 公钥证书；解析失败则拒绝启用 `ca_bound` |
| `scope` | `include`、`exclude` 或 `all` | 与 [CaptureApps.kt](../../app/src/main/java/dev/axiomcap/CaptureApps.kt) 的 `AppMode` 一一对应：`include` 仅命中 `package=`（非空）；`exclude` 命中除 `package=` 和硬编码黑名单外的第三方用户应用；`all` 命中除硬编码黑名单外的全部第三方用户应用；当 `include` 为空时视为不命中任何应用（绝不退化为全部应用） |
| `package` | `^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$` | 可重复，最多 64 行，长度 ≤ 128；在 `include` / `exclude` 模式下分别表示包含或排除的包名 |

### 4.2 硬编码禁入黑名单（不可被配置覆盖）

Companion 与模块两端**同时**强制拒绝以下进程（立即 `setOption(DLCLOSE_MODULE_LIBRARY)`）：

- `preServerSpecialize`（`system_server`）一律卸载，永不驻留；
- `uid < 10000`（系统/Root/Shell/Media 等系统 UID）；
- `isolated` 进程（如 `uid >= 90000` 的沙箱渲染子进程，除非明确属于目标包 WebView 且后续按需评估，一期默认跳过非常规 App UID 区间 `uid % 100000 < 10000 || uid % 100000 >= 20000`）；
- AxiomCap 自身：`dev.axiomcap`；
- 关键系统与 Root 管理进程：`com.android.systemui`、`com.android.keychain`、`com.android.settings`、`com.topjohnwu.magisk`、`me.weishu.kernelsu`、`me.bmax.apatch`、`org.lsposed.manager`。

### 4.3 Root 控制脚本 `app/src/main/assets/unpin_ctl.sh`

遵循 [root_proxy.sh](../../app/src/main/assets/root_proxy.sh) 的安全范式（`umask 077`、仅白名单子命令、参数在 Kotlin 端和 shell 端双重正则校验、绝不拼接用户输入到 shell 命令、临时文件 + `chmod 600` + `mv` 原子替换）：

支持子命令：

1. `status`：输出模块目录存在性、`module.prop` 版本、`module.state`、`status.v1`、`breaker.state` 以及指定目标包名当前运行 PID（通过 `pidof` / `/proc` 匹配，用于提示“目标应用在开启前已启动”）。
2. `write-config`：从 `stdin` 读取受限长度（≤ 32 KiB）的 `config.v1` 内容，写入临时文件并原子替换 `/data/adb/axiomcap/config.v1`。
3. `heartbeat <active:0|1> <expires_at>`：轻量更新 `capture_active` 与 `capture_expires_at`（抓包启动、心跳、停止时调用）。
4. `reset-breaker <package|ALL>`：清除指定包名或全部熔断记录。
5. `restart-app <package>`：校验合法包名后执行 `am force-stop <package>`（仅由用户主动点按「重启目标应用」触发，不自动强杀）。

### 4.4 Zygisk Companion 二进制 IPC 协议

模块与 Companion 通过 Zygisk 提供的 `connectCompanion()` Unix socket 通信，使用定长小端序头部，超时 1000 ms，避免阻塞 App 启动：

```c
struct AxiomIpcHeader {
    uint32_t magic;    // 0x41585550 ('AXUP')
    uint16_t version;  // 1
    uint16_t op;       // 1=QUERY_POLICY, 2=REPORT_INIT, 3=REPORT_EVENT, 4=QUERY_LIVE
    uint32_t length;   // payload 字节数，上限 16384
};
```

四类操作：

1. **`OP_QUERY_POLICY (1)`**（在 `preAppSpecialize` 调用，拿到 Companion 返回后在 `postAppSpecialize` 执行 Hook）：
   - 请求：`uid`、`pid`、`abi_id`、`boot_id`、`package_name`、`process_name`、`app_data_dir`。
   - 响应：`should_hook`（0/1）、`generation`、`flags`（`mode` / `enable_native` / `enable_java` / `enable_flutter` / `capture_active`）、`ca_der_len` + `ca_der` 字节；若处于熔断状态返回 `should_hook=0, skip_reason=TRIPPED`。
   - **副作用**：当返回 `should_hook=1` 时，Companion 自动登记本次启动为「待确认初始化」（用于崩溃熔断），并刷新 `status.v1` 中的 `zygisk_alive=1` 心跳。
2. **`OP_REPORT_INIT (2)`**（`postAppSpecialize` 完成 Hook 安装后异步上报，不阻塞主线程）：
   - 请求：`package_name`、`pid`、`generation`、`native_status`、`java_status`、`flutter_status`、`error_code`。
   - 副作用：清除该包的待确认初始化计数，更新 `status.v1`。
3. **`OP_REPORT_EVENT (3)`**（低频限流上报，同进程最多每 2 秒合并上报一次，后台短连接，失败静默忽略）：
   - 请求：`package_name`、`pid`、`event_type`（`NATIVE_BYPASS`、`JAVA_BYPASS`、`FLUTTER_BYPASS`、`CA_MISMATCH_REJECT`、`FLUTTER_PATTERN_MISS`、`JAVA_DEGRADED`）、`delta_count`、`detail_code`。
4. **`OP_QUERY_LIVE (4)`**（仅用于 `permissive` 模式或 Flutter 无法读取叶子证书时的兜底校验，进程内缓存 3 秒）：
   - 响应：`capture_active`（0/1，已校验 `now < capture_expires_at`）。

---

## 5. 密码学 CA 绑定验签设计（`ca_verifier`）

### 5.1 为什么必须做真验签，而不能只看证书链里有没有 `DebugCa`

查看 [engine/certificate.go](../../engine/certificate.go#L41-L123) 可知：

- AxiomCap 的 `DebugCa` 固定为 **ECDSA P-256 (`secp256r1`) + SHA-256**，`MaxPathLenZero: true`；
- 代理在 MITM 握手时总是下发两张证书 `[leaf_der, ca.root.Raw]`，其中 `leaf_der` 由 `DebugCa` 直接使用 ECDSA P-256 + SHA-256 签发，包含精确 `DNSNames: [host]` 与 24 小时有效期。

如果只检查证书链中是否出现 `ca.root.Raw` 或比对 `Issuer == "AxiomCap Debug CA"`，局域网攻击者可以伪造一张 `Issuer` 相同并附带公开 `ca.root.Raw` 的证书骗过 Hook。因此**必须做完整的 ECDSA P-256 签名验证**。

### 5.2 自包含无外部库依赖的 Native 验签器（`zygisk/src/ca_verifier.cpp`）

不依赖目标进程里的系统 `libcrypto.so`（避免跨 Android 10–17 符号/ABI 差异，也避免与 Flutter/Cronet 静态 BoringSSL 冲突）：

1. **启动期解析 `DebugCa`**：从 Companion 返回的 `ca_der` 中提取：
   - `ca_subject_raw`（DER 编码的 Subject 原始字节，用于 O(1) 快速比对 leaf 的 Issuer）；
   - `ca_pubkey_xy`（64 字节未压缩 P-256 公钥坐标 `X || Y`）；
   - `ca_not_before` / `ca_not_after`。
2. **握手期校验 `verify_axiom_leaf(leaf_der, leaf_len, expected_sni, now_sec)`**：
   - **步骤 1（O(1) 快速拒绝）**：严格边界检查的轻量 ASN.1 DER 解析器读取 `TBSCertificate`；若 `leaf.issuer_raw != ca_subject_raw`，立即返回 `NOT_AXIOM_CA`（正常流量几乎零开销）。
   - **步骤 2（有效期校验）**：校验 `leaf.notBefore <= now_sec < leaf.notAfter`（允许 ±5 分钟时钟容差）。
   - **步骤 3（算法与密码学验签）**：确认 `signatureAlgorithm == ecdsa-with-SHA256 (OID 1.2.840.10045.4.3.2)`，计算 `SHA-256(tbs_raw)`，使用轻量免依赖库（**`micro-ecc`**，BSD-2-Clause 许可）验证 DER 解析出的 `(r, s)` 签名是否由 `ca_pubkey_xy` 签发。
   - **步骤 4（主机名 SAN 校验）**：若当前上下文可取得 `expected_sni`（非空），校验 `leaf` 的 `SubjectAlternativeName`（OID `2.5.29.17`）中存在精确匹配该主机名的 `dNSName`（与 [engine/certificate.go](../../engine/certificate.go#L108) 一致）。
   - 全部通过返回 `VERIFIED_AXIOM_CA`，否则一律返回 `NOT_AXIOM_CA` 并交回原校验逻辑处理。

> 优势：该模块为纯标准 C/C++，可在 macOS / Linux 宿主机上直接用 `engine/certificate.go` 生成的真实证书跑自动化单元测试。

---

## 6. 分期技术实现方案

### 6.1 一期（Phase 1）：一体化模块骨架 + Native 层绕过 + 动态控制与诊断

一期聚焦**高稳定、跨 Android 10–17 易维护**的核心能力，交付即可独立上线使用。

#### 6.1.1 原生 Hook 框架选型与许可证

| 组件 | 用途 | 许可证 | 说明 |
| --- | --- | --- | --- |
| **ByteHook** (`bytedance/bhook`) | PLT/GOT Hook + `dlopen` 监控 | MIT | 不改写 `.text` 段，稳定性高，天然支持后续动态加载的 `.so` |
| **ShadowHook** (`bytedance/android-inline-hook`) | 选择性 Inline Hook（仅用于去符号静态库如 `libflutter.so`） | MIT | 线程安全、支持 ARM64 / ARM32，按需启用 |
| **xDL** (`hexhacking/xDL`) | Android ELF 符号与节区遍历 | MIT | 用于精确查找加载模块、定位 `.text` / `.rodata` |
| **micro-ecc** + 轻量 SHA-256 | ECDSA P-256 验签 | BSD-2-Clause | 零外部运行时依赖，代码体积极小 |
| **Zygisk API v4 header** (`zygisk.hpp`) | 模块入口协议 | Unlicense | 兼容 Magisk Zygisk / ZygiskNext / ReZygisk |

所有第三方开源许可文本按项目约定同步登记到 [app/src/main/assets/notices/](../../app/src/main/assets/notices/)。

#### 6.1.2 Native Hook 点清单与执行逻辑

1. **BoringSSL / Conscrypt 自定义校验（覆盖系统 `SSLSocket`、`Conscrypt`、`NetworkSecurityConfig <pin-set>`、部分 Cronet）**
   - 通过 ByteHook 对以下 PLT 符号安装 Hook（自动覆盖已加载及未来 `dlopen` 的模块）：
     - `SSL_CTX_set_custom_verify`
     - `SSL_set_custom_verify`
   - 包装原始回调 `orig_cb(SSL *ssl, uint8_t *out_alert)`：
     1. 通过同库内解析的 `SSL_get0_peer_certificates`（`STACK_OF(CRYPTO_BUFFER)*`）+ `sk_num` / `sk_value` + `CRYPTO_BUFFER_data` / `CRYPTO_BUFFER_len` 取得 `leaf_der`；若同库为 OpenSSL 风格，则退回 `SSL_get_peer_cert_chain` + `i2d_X509`。
     2. 读取 `SSL_get_servername(ssl, TLSEXT_NAMETYPE_host_name)` 作为 `expected_sni`。
     3. 若为 `ca_bound` 且 `verify_axiom_leaf(...) == VERIFIED_AXIOM_CA`：标记该 `SSL*` 已通过本机 CA 验证，记录 `NATIVE_BYPASS` 计数，直接返回 `ssl_verify_ok (0)`。
     4. 若为 `permissive` 且 `OP_QUERY_LIVE` 确认 `capture_active=1`：直接返回 `ssl_verify_ok (0)`。
     5. 其余情况原样调用 `orig_cb(ssl, out_alert)`。
   - 配套 PLT Hook `SSL_get_verify_result(const SSL *ssl)`：若该 `SSL*` 在当前连接表中被标记为已通过 AxiomCap 验签，返回 `X509_V_OK (0)`；在 `SSL_free` 时清理状态表（定长 LRU/哈希表，避免内存泄漏）。

2. **OpenSSL / X509 校验（覆盖 App 自带 `libssl.so` / `libcrypto.so` / `libcurl` / C++ 客户端）**
   - PLT Hook `X509_verify_cert(X509_STORE_CTX *ctx)`、`SSL_CTX_set_verify`、`SSL_set_verify`：
     - 在 `X509_verify_cert` 中通过 `X509_STORE_CTX_get0_cert(ctx)` + `i2d_X509` 提取叶子 DER；
     - 满足 `ca_bound` 验签（或生效中的 `permissive`）时设置错误码为 `X509_V_OK` 并返回 `1`，否则走原函数。

3. **Flutter (`libflutter.so`) 专项支持（独立开关 `enable_flutter`）**
   - 通过 `dlopen` 回调监听 `libflutter.so` 加载；加载后在后台或首次触发时定位静态编译的 `ssl_crypto_x509_session_verify_cert_chain`：
     - 优先使用 **字符串交叉引用定位**（在 `.rodata` 搜索 BoringSSL `ssl_x509.cc` 相关固定字面量并反查 `.text` 引用函数）+ **ARM64 / x86_64 特征码校验**；
     - 严格校验命中唯一性：**0 命中或多处歧义命中时绝不打补丁**，仅上报 `FLUTTER_PATTERN_MISS` 供诊断提示；
     - 命中后用 ShadowHook 安装轻量 Inline Hook。由于去符号 `libflutter.so` 无法稳定依赖内部 `SSL_HANDSHAKE` 结构偏移读取叶子证书，Flutter 钩子在默认模式下**必须结合 `OP_QUERY_LIVE` 确认 `capture_active=1`** 才返回 `true`（未抓包时仍调用原函数），避免停抓包后长期放行。

4. **Cronet / Chromium 内核（`libcronet*.so`、`libsscronet.so`、`libwebviewchromium.so`）**
   - 优先由上述 `SSL_CTX_set_custom_verify` / `SSL_set_custom_verify` PLT Hook 覆盖；对于内部静态链接调用不走 PLT 的 Cronet 变体，一期提供基于导出符号与安全特征检查的扩展点，无法安全匹配时上报状态而非强行 Inline Hook。

#### 6.1.3 崩溃熔断机制（一期必备）

防止目标 App 因 Hook 冲突或版本差异陷入无限闪退：

1. Companion 为每个包维护状态 `(pending_launches, last_attempt_ts, tripped, reason)`，持久化于 `/data/adb/axiomcap/breaker.state`。
2. 当 `OP_QUERY_POLICY` 返回 `should_hook=1` 时：
   - 若距上次尝试 ≤ 60 秒且 `pending_launches >= 2`，说明连续两次未能完成 `OP_REPORT_INIT`（疑似在注入/Hook 阶段崩溃），Companion 立即将该包标记为 `tripped=1, reason=init_crash`，本次及后续直接返回 `should_hook=0, skip_reason=TRIPPED`。
   - 否则 `pending_launches++` 并写盘。
3. 目标进程在 Hook 安装完成后上报 `OP_REPORT_INIT`，Companion 将 `pending_launches` 清零。
4. 在关键阶段（例如 `libflutter.so` 扫描或二期 ART Hook 初始化）临时记录阶段标识，一旦触发熔断，AxiomCap 诊断页能清晰告知用户“已自动跳过该应用以防止闪退”，并提供一键「重置熔断」或「关闭 Flutter/应用层子开关后重试」。

---

### 6.2 二期（Phase 2）：模块内嵌应用层 Java/Kotlin Hook（补齐 OkHttp）

二期在**同一个 Zygisk `.so`** 内增量扩展应用层能力（由 `enable_java` 控制），彻底补齐一期纯 Native 无法拦截的握手后 Java 校验。

#### 6.2.1 ART Hook 引擎选型与优雅降级

- **候选方案**：优先集成 **LSPlant**（Android 10–16+ 现代 ART 兼容性最成熟）；在开始二期编码前需完成两项前置确认：
  1. **许可证合规**：LSPlant 采用 LGPL-3.0 许可，而本仓库为 MIT 许可。需确认采用动态库分离分发 + 在 `notices/` 保留 LGPL-3.0 声明与构建复现说明，或评估 Apache-2.0 替代库（如 Pine，需实测 Android 15–17 兼容性）。
  2. **Android 17 (API 37) 实机/模拟器验证**：实测目标 ART 版本上 `lsplant::Init` 是否成功。
- **硬性优雅降级要求**：
  - `lsplant::Init` 任何失败（找不到 ART 内部符号、Android 新版本结构变更等）**绝不允许崩溃**；
  - 捕获失败后立即上报 `JAVA_DEGRADED`，本进程自动退回仅运行 Phase 1 Native Hook，并在 AxiomCap 状态栏明确显示「当前系统仅启用底层绕过，应用层暂不可用」。

#### 6.2.2 两阶段 Java Hook 策略（解决 ClassLoader 时机问题）

在 `postAppSpecialize(JNIEnv* env)` 时，目标 App 的 `PathClassLoader` 尚未创建，只能看到 Boot ClassLoader。因此分为两阶段：

1. **阶段 A（Boot ClassLoader，在 `postAppSpecialize` 直接安装）**
   - **拦截标准 JDK / Android 框架入口（永不被 R8 混淆）**：
     - **`javax.net.ssl.SSLContext.init(KeyManager[], TrustManager[], SecureRandom)`**：
       将传入的每个 `X509TrustManager` 包装为代理类（若原对象实现了 `X509ExtendedTrustManager` 则保留该子类类型，确保 3 参数重载正常）：当 `chain[0]` 经 `X509Certificate.verify(debugCaPublicKey)` + 有效期校验通过时直接返回，否则委托给原 `TrustManager`。**此项无需任何字节码扫描即可自动覆盖自定义及混淆版 `X509TrustManager`**。
     - **`javax.net.ssl.HttpsURLConnection.setHostnameVerifier` / `setDefaultHostnameVerifier`**：
       当对端证书由 `DebugCa` 签发且 SAN 匹配 `hostname` 时返回 `true`，绕过塞在 `HostnameVerifier` 中的自定义 Pinning。
     - **`com.android.org.conscrypt.TrustManagerImpl.checkTrustedRecursive`** & **`android.security.net.config.NetworkSecurityTrustManager.checkPins`**：
       作为 Native 层的双保险，同样遵循 `ca_bound` 验签放行。
     - **`android.webkit.WebViewClient.onReceivedSslError(WebView, SslErrorHandler, SslError)`**：
       检查 `SslError.getCertificate()` 对应的证书是否由 `DebugCa` 签发，是则调用 `handler.proceed()`，否则走原方法。
   - **挂载应用启动钩子**：Hook `android.app.LoadedApk.makeApplication` 或 `android.app.Instrumentation.callApplicationOnCreate`，在拿到 App 的 `ClassLoader` 后触发阶段 B（每个进程仅执行一次）。

2. **阶段 B（App ClassLoader，应用初始化时安装）**
   - **Phase 2.1（标准类名，低风险高收益）**：
     - `okhttp3.CertificatePinner.check(String, List)`（OkHttp 3.x / 4.x）
     - `okhttp3.CertificatePinner.check$okhttp(String, Function0)`（OkHttp 4.x+ Kotlin 内部入口）
     - 常见开源 Pinning SDK：`com.datatheorem.android.trustkit.pinning.PinningTrustManager`、`com.appmattus.certificatetransparency.*`、`org.chromium.net.X509Util.verifyServerCertificates`
     - 所有 Hook 内部同样严格执行 `ca_bound` 验签（Java 侧直接调用 `peerCert.verify(debugCaPubKey)` + `peerCert.checkValidity()`），验证通过才跳过抛异常。
   - **Phase 2.2（可选增强：混淆版 OkHttp 特征定位）**：
     - 对已混淆的 Release APK，当标准 `okhttp3.CertificatePinner` 不存在时，提供有界的轻量 DEX 扫描器（仅查找包含特征字符串 `"Certificate pinning failure!"` 且存在 `(String, List)` 或 `(String, Function0)` 签名的方法）；
     - 扫描结果按 `(package, versionCode, apk_mtime)` 缓存至 `/data/adb/axiomcap/dexcache/`，每个 App 版本仅扫一次，单次扫描设时间上限（如 300 ms），超时直接跳过不影响启动。

---

## 7. AxiomCap 应用侧集成与交互设计

遵循 [CAPTURE-FIRST.md](CAPTURE-FIRST.md) 的极简交互原则，不新增顶层底栏或复杂向导页，自然融入现有入口：

### 7.1 「HTTPS 解析」面板（[CertificateSettings.kt](../../app/src/main/java/dev/axiomcap/CertificateSettings.kt)）

保持非 Root 用户的「导出抓包证书 (.crt)」区域完全简洁，将原「导出 Magisk / KernelSU 模块」升级为「Root 模块（系统证书 + 证书固定绕过）」区块：

1. **模块状态卡**（打开面板、回到前台或点「重新检测」时异步探测；未装 Root 或拒绝授权时静默提示，不弹报错）：
   - `未检测到模块` → 引导导出 `axiomcap-module.zip` 并在 Magisk / KernelSU 中安装重启。
   - `仅系统证书生效（未检测到 Zygisk）` → 说明 CA 已装好，若需绕过证书固定请在 Root 管理器开启 Zygisk（或安装 ZygiskNext / ReZygisk）后重启。
   - `模块版本较旧（v1.0 → v2.0）` → 提示重新导出并覆盖刷入升级。
   - `模块已就绪 · v2.0` → 展示动态控制区。
2. **动态控制区（仅模块就绪时展开）**：
   - **总开关**：「绕过证书固定」（默认关闭；首次开启弹出简明授权确认，说明作用范围与仅放行本机证书）。
   - **作用范围**：「跟随当前抓包目标（默认，直接同步 [CaptureApps](../../app/src/main/java/dev/axiomcap/CaptureApps.kt) 的指定/排除/全部范围与常用分组）」/「自定义应用范围」（复用 [AppPicker.kt](../../app/src/main/java/dev/axiomcap/AppPicker.kt)）。
   - **即时提示条**：当目标应用已在后台运行且 PID 尚未加载最新配置时，显示「目标应用需要重启后生效」并提供一键「重启目标应用」按钮。
   - **折叠高级选项**：
     - 放行策略：「仅放行本机抓包证书（推荐）」/「宽容模式（仅限本次抓包，排查兜底，需二次确认）」；
     - 子层开关：底层绕过（一期）、Flutter 绕过（一期）、应用层绕过（二期）；
     - 熔断记录：列出被自动熔断的包名与原因，支持「重置」。

### 7.2 抓包生命周期联动（[Store.kt](../../app/src/main/java/dev/axiomcap/Store.kt)、[CaptureService.kt](../../app/src/main/java/dev/axiomcap/CaptureService.kt)）

- 开始可控抓包（本地 VPN / Root 透明代理）且绕过总开关开启时：异步通过 `unpin_ctl.sh` 同步最新 `DebugCa` DER、目标包名与 `capture_active=1`（含租约时间戳）。
- 抓包运行期间：在 [CaptureService.kt](../../app/src/main/java/dev/axiomcap/CaptureService.kt) 的监控周期内低频续期 `capture_expires_at`（每 30 秒一次，仅当总开关开启时）。
- 停止抓包或异常退出时：立即将 `capture_active` 置为 `0`。
- **非阻塞原则**：`unpin_ctl.sh` 执行失败（如 Root 授权被拒）不得阻断正常 VPN / Root 代理抓包，仅在面板和诊断页展示清晰提示。
- **CA 续期联动**：当用户重新导出/续期 `DebugCa` 时，自动刷新 `config.v1` 中的 `ca_sha256` 与 `ca_der_b64`，无需重刷模块 ZIP。

### 7.3 诊断页、方式对比与功能检索

- **[Diagnosis.kt](../../app/src/main/java/dev/axiomcap/Diagnosis.kt)**：
  - 当会话存在 `TLSReason == "handshake"` 记录时，结合 `status.v1` 输出精准归因：
    1. 未开绕过或未装模块 → 快捷跳转「HTTPS 解析」面板；
    2. 目标应用未重启导致未注入 → 显示快捷「重启目标应用」入口；
    3. Native 已触发放行但握手后仍断连 → 明确提示「底层校验已通过，目标应用可能存在应用层（如 OkHttp）或自研加密库固定」；
    4. 目标应用已熔断 → 显示熔断原因与重置入口；
    5. 已成功绕过 → 展示本会话各层放行命中统计（Native / Flutter / Java）。
- **[CaptureMethodGuide.kt](../../app/src/main/java/dev/axiomcap/CaptureMethodGuide.kt)**：
  - 更新「证书固定」对比行说明：本地 VPN / Root 透明代理配合一体化 Zygisk 模块可支持常见应用并保留改包/断点/HTTP3；eCapture 仍作为只读免模块备选。
- **[Features.kt](../../app/src/main/java/dev/axiomcap/Features.kt)**：
  - 在 `Feature.HTTPS` 别名中补充 `ssl pinning 证书固定 绕过 unpin zygisk magisk kernelsu`。

---

## 8. 仓库目录与构建集成规划

### 8.1 新增/变更文件清单

```text
zygisk/                                      # 新增：Zygisk 原生模块工程（独立 CMake 构建）
├── CMakeLists.txt
├── build.sh                                 # 供 Gradle 调用，交叉编译并验证 16 KiB 对齐
├── include/
│   └── zygisk.hpp                           # Zygisk API v4 标准头文件
├── third_party/                             # 外部源码或 FetchContent 固定 commit + SHA-256
│   ├── bhook/                               # Phase 1: ByteHook (MIT)
│   ├── shadowhook/                          # Phase 1: ShadowHook (MIT)
│   ├── xdl/                                 # Phase 1: xDL (MIT)
│   ├── micro-ecc/                           # Phase 1: P-256 验签 (BSD-2-Clause)
│   └── lsplant/                             # Phase 2: ART Hook（按前置评审结论接入）
├── src/
│   ├── module.cpp                           # Zygisk 生命周期 + 黑名单 + DLCLOSE
│   ├── companion.cpp                        # Root Companion + 配置/状态/熔断管理
│   ├── protocol.h                           # 二进制 IPC 结构体定义
│   ├── config_parser.cpp                    # config.v1 严格解析器
│   ├── ca_verifier.cpp                      # 轻量 ASN.1 + SHA-256 + ECDSA P-256 验签器
│   ├── native_hooks.cpp                     # Phase 1: BoringSSL/OpenSSL/Cronet/Flutter
│   ├── flutter_scanner.cpp                  # Phase 1: libflutter.so 安全特征扫描
│   └── java_hooks.cpp                       # Phase 2: LSPlant + SSLContext/OkHttp/WebView
└── tests/                                   # 宿主机 C++ 单元测试（CTest / GoogleTest）
    ├── ca_verifier_test.cpp
    ├── config_parser_test.cpp
    └── breaker_test.cpp

app/src/main/assets/
├── ca/
│   ├── install-ca.sh                        # 增强：初始化 /data/adb/axiomcap/ 与状态写入
│   └── uninstall-module.sh                  # 新增：卸载清理脚本
└── unpin_ctl.sh                             # 新增：Root 配置与状态控制脚本

app/src/main/java/dev/axiomcap/
├── DebugCa.kt                               # 升级 module() 打包 v2 一体化模块 ZIP
├── UnpinManager.kt                          # 新增：UnpinConfig / 状态解析 / Root 同步
├── CertificateSettings.kt                   # 升级：展示模块状态、开关与范围控制
├── Diagnosis.kt                             # 增强：Pinning 归因与命中统计
├── CaptureMethodGuide.kt                    # 更新对比表说明
├── CaptureService.kt / Store.kt             # 联动 capture_active 租约与 CA 续期同步
└── Features.kt                              # 补充检索关键词

netlab/                                      # 扩展：SSL Pinning 验收场景
└── ...                                      # NetworkSecurityConfig / TrustManager / OkHttp Pinning 样例
```

### 8.2 Gradle 构建集成（[app/build.gradle.kts](../../app/build.gradle.kts)）

仿照现有 `buildEngine` 任务新增 `buildZygisk` 任务：

- 使用同一套 NDK (`ndkVersion = "28.2.13676358"`) 与 `minSdk = 29` 工具链编译；
- 所有输出 `.so` 强制开启 `-Wl,-z,max-page-size=16384`、`-fvisibility=hidden`、`-O2`/`-Os` 并 strip 调试符号（只导出 Zygisk 必需入口符号 `zygisk_module_entry` 与 `zygisk_companion_entry`）；
- 产出写入 `app/build/generated/zygiskAssets/zygisk-unpin/{arm64-v8a,x86_64[,armeabi-v7a]}.so`，挂载到 `sourceSets["main"].assets`；
- 保持构建产物完全隔离：不将任何 Zygisk `.so` 放入主 APK 的 `jniLibs/`，避免主 App 自身加载。

---

## 9. 测试与验收计划

### 9.1 宿主机自动化单元测试（无需真机，纳入常规验证）

1. **`ca_verifier_test`**（使用 `engine/certificate.go` 同款 ECDSA P-256 证书夹具）：
   - 合法 `DebugCa` 签发且 SAN 匹配的叶子证书 → `VERIFIED_AXIOM_CA`；
   - 攻击者私钥签发、但伪造相同 `Issuer` 并拼接真实 `DebugCa` 的证书链 → 必须拒绝；
   - 过期证书 / 未生效证书 → 必须拒绝；
   - SAN 主机名不匹配的证书 → 必须拒绝；
   - 截断/畸形 ASN.1 字节流与超大输入 → 必须安全拒绝且零崩溃（配合 ASan/UBSan）。
2. **`config_parser_test` & `breaker_test`**：
   - 非法包名、超限行数（>64）、非法 Base64、缺失字段、黑名单包名强行写入时的拒绝行为；
   - 连续两次未完成 `OP_REPORT_INIT` 触发熔断、超过 60 秒窗口不误熔断、`reset-breaker` 恢复。
3. **Kotlin 单元测试 / `androidTest`**：
   - 验证 `DebugCa.module()` 生成的 v2 ZIP 包含全部预期条目、`versionCode=200`、不包含私钥、且所有内嵌 `.so` 满足 16 KiB ELF 对齐；
   - 验证 `UnpinConfig` 序列化与参数注入防护；
   - 验证未 Root / 未安装模块 / 已安装未开 Zygisk / 已就绪 / 已熔断五种 UI 状态渲染正常。

### 9.2 NetLab 端到端验收场景

在 [netlab](../../netlab/) 与本地 HTTPS 测试服务中新增「证书固定」测试组，覆盖以下 6 项硬性验收：

| 序号 | 测试场景 | 预期结果（一期） | 预期结果（二期） |
| --- | --- | --- | --- |
| 1 | `NetworkSecurityConfig <pin-set>` 请求 | ✅ 抓包成功，返回 200 | ✅ 抓包成功，返回 200 |
| 2 | 自定义 `X509TrustManager`（硬编码错误 pin） | ✅ 经 Conscrypt 底层放行 | ✅ 底层 + `SSLContext.init` 双保险放行 |
| 3 | `OkHttp CertificatePinner`（绑定真实上游 pin） | ❌ 按预期握手后拒绝；诊断页准确提示「底层已放行，疑似应用层固定」 | ✅ 抓包成功，返回 200 |
| 4 | **安全负测**：换用另一张无关自签名 CA 做 MITM（`ca_bound` 模式） | ✅ 必须被目标 App 拒绝（证明未放开第三方 CA） | ✅ 必须被目标 App 拒绝 |
| 5 | **作用域负测**：不选中 `dev.netlab`，检查 `/proc/<pid>/maps` 与请求 | ✅ 进程内无模块 `.so` 映射（已 `DLCLOSE`），Pinning 保持生效 | ✅ 同左 |
| 6 | **MITM 全功能联调**：对已绕过 Pinning 的 HTTPS 接口执行 HTTP/2 + 断点改响应 + JS 脚本 + 独立重放 | ✅ 全链路正常 | ✅ 全链路正常 |

### 9.3 真机 / 模拟器兼容性验收

- 覆盖环境：Android 12、Android 15/16/17（ARM64 与 x86_64）；分别在 **Magisk Zygisk** 与 **KernelSU + ZygiskNext / ReZygisk** 下验证。
- 升级兼容验证：先刷入旧版 v1 `axiomcap-ca.zip`，再覆盖刷入 v2 `axiomcap-module.zip`，确认系统 CA 仍正常且无需先卸载旧模块。
- 熔断实测：通过调试开关模拟目标进程连续 2 次初始化失败，确认第 3 次启动自动跳过 Hook、App 正常打开，且 AxiomCap 显示熔断原因并可一键重置。
- 卸载清理验证：在 Magisk / KernelSU 中卸载模块并重启，确认 `/data/adb/axiomcap/` 与系统 CA 挂载全部清除。

---

## 10. 分期实施里程碑（供新会话直接执行）

新会话启动时，建议按以下顺序推进，每个里程碑独立可编译、可验证：

### 第一期（Phase 1：可独立发布的一体化 Native Zygisk 版本）

- **M1.1 验签器与协议基石**：搭建 `zygisk/` 目录与 `CMakeLists.txt`/`build.sh`，实现 `protocol.h`、`config_parser.cpp`、`ca_verifier.cpp`（含 `micro-ecc`），补齐宿主机 C++ 单元测试并开启 ASan 验证通过。
- **M1.2 Zygisk 模块与 Companion 骨架**：实现 `module.cpp`、`companion.cpp`（含黑名单、`DLCLOSE`、崩溃熔断与 `status.v1` 落盘），以及 `install-ca.sh` 升级与 `uninstall-module.sh`、`unpin_ctl.sh`。
- **M1.3 Native Hook 引擎**：接入 ByteHook + ShadowHook + xDL，完成 BoringSSL/Conscrypt、OpenSSL/X509、`SSL_get_verify_result` 及 `libflutter.so` 安全特征扫描与 `OP_QUERY_LIVE` 联动。
- **M1.4 Gradle 与模块打包集成**：在 `app/build.gradle.kts` 接入 `buildZygisk` 与 16 KiB 对齐检查；升级 `DebugCa.kt` 生成 v2 `axiomcap-module.zip`；补全 `app/src/main/assets/notices/`。
- **M1.5 AxiomCap UI、生命周期与诊断集成**：实现 `UnpinManager.kt`，升级 `CertificateSettings.kt`、`Diagnosis.kt`、`CaptureMethodGuide.kt`、`CaptureService.kt`、`Store.kt`、`Features.kt`。
- **M1.6 NetLab 场景与实机验收**：为 `netlab` 增加 Pinning 测试用例，完成宿主机测试、Lint、Magisk & KernelSU 实机/模拟器全量验收，并将结果记录至 [docs/validation.md](../validation.md)。

### 第二期（Phase 2：应用层 Java/ART Hook 补齐 OkHttp）

- **M2.1 ART Hook 引擎选型与兼容验证**：确认 LSPlant（含 LGPL-3.0 合规落地方式）或替代方案在 Android 10–17 的可用性，跑通优雅降级（不支持时自动退回 Phase 1 且不崩溃）。
- **M2.2 Boot ClassLoader 通用绕过**：实现 `SSLContext.init` 包装、`HttpsURLConnection` HostnameVerifier 包装、`TrustManagerImpl` / `NetworkSecurityTrustManager` 与 `WebViewClient.onReceivedSslError` 的 `ca_bound` 绕过。
- **M2.3 App ClassLoader 标准 OkHttp 绕过**：实现 `okhttp3.CertificatePinner.check` / `check$okhttp` 及常见第三方 Pinning SDK 的 `ca_bound` 绕过，并打开 `enable_java` 开关。
- **M2.4（可选增强）混淆版 OkHttp 特征定位**：实现带版本缓存与 300 ms 超时保护的轻量 DEX 签名匹配器，完成全量 NetLab 与常见第三方应用实机回归验收。

---

## 11. 风险与应对摘要

| 风险 | 影响 | 缓解措施 |
| --- | --- | --- |
| Flutter / Cronet 新版本导致特征码失效或错配 | 目标 App 绕过失效或闪退 | 严格唯一性校验（歧义即跳过不打补丁）+ 独立 `enable_flutter` 开关 + 连续 2 次失败自动熔断 |
| Android 16/17 ART 内部结构变动导致二期 Java Hook 失败 | 应用层绕过不可用 | 二期强制优雅降级为仅 Phase 1 Native Hook，绝不阻塞 App 启动，诊断页如实展示 |
| 二期引入 LSPlant 的 LGPL-3.0 许可证兼容问题 | 开源合规风险 | 在 M2.1 显式评审并通过动态链接 + `notices/` 声明满足协议要求，或改用 Apache-2.0 引擎 |
| 目标 App 在开启绕过前已启动 | 用户误以为功能失效 | `unpin_ctl.sh status` 比对目标运行 PID 与模块注入状态，UI 直接提示并提供一键重启目标应用 |
| 主 APK 体积增大或安全软件误报 | 分发受限 | 所有 `.so` strip 并隐藏符号（单架构控制在 ~200–400 KiB）；保留 `ZygiskPayloadProvider` 接口支持后续切换外置下载 |

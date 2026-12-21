# AxiomCap Zygisk SSL Unpinning 方案 A 详细重构设计（V3 轻量化代理协同架构）

本文档是 [SSL-PINNING-ZYGISK.md](SSL-PINNING-ZYGISK.md) 的演进重构方案（**方案 A**），面向直接按里程碑实施与验收。核心目标是在**将第三方原生依赖从 ~15.8 万行压缩至 <3,000 行（减少 >98%，彻底消除 LGPL-3.0 与独立动态库）**的同时，**显著提升真实 Android 应用的 SSL Pinning 覆盖率、抗混淆能力与跨 Android 版本长期稳定性**。

---

## 1. 重构动因、目标与已拍板决策

### 1.1 现行 V2 实现的结构性瓶颈

当前 `zygisk/` 自研代码（`zygisk/src/` + `zygisk/java-helper/src/`）约 **6,785 行**，却依赖了 **157,738 行**第三方代码（23:1），且产物膨胀至 ~2.56 MB（3 ABI × 2 个 `.so`）：

| 现行依赖 | 代码行数 | 许可 | 引入原因与结构性问题 |
|---|---:|---|---|
| `lsplant`（含 `dex_builder`/`slicer`/`phmap` 53.9k） | 58,653 | LGPL-3.0 | 沿用传统 Frida/Xposed 上层类名 Hook 范式；迫使拆分 `liblsplant.so` + SCM_RIGHTS 传 FD + C++23 modules；强耦合 `libart.so` 私有符号 |
| `micro-ecc` | 39,916 | BSD-2-Clause | 仅用于 P-256 验签，却拖入 2.5 万行预计算表（含未调用的 1.8 万行签名表 `comb_tables.inc`） |
| `dobby` | 24,315 | Apache-2.0 | **仅**在 `x86_64` 上给 `lsplant` 提供 inline hook |
| `shadowhook` | 18,075 | MIT | 给 `lsplant` + `libflutter.so` 1 个函数做 inline hook；自带 4,941 行 `lss` 与完整多框架 hub |
| `bhook` | 13,193 | MIT | 仅 Hook 8 个 TLS PLT 符号 + `dlopen` 监听；自带第二份 4,895 行 `lss`、hub、recorder、JNI 封装 |
| `xdl` | 2,302 | MIT | 唯一高性价比组件；其中 `.symtab`/LZMA 也主要为 `lsplant` 查 `libart.so` 私有符号服务 |

更重要的是，**上层类名打地鼠范式即使依赖 15.8 万行代码，依然漏抓大量真实场景**：
1. 混淆后的 `Appmattus CertificateTransparency`、`TrustKit`、`org.chromium.net.X509Util`、`org.conscrypt`；
2. OkHttp `Interceptor`、自定义 `HostnameVerifier`、Ktor/Retrofit/Apollo/React Native 中直接读取 `SSLSession.getPeerCertificates()` 的自研校验；
3. 字符串加密或 DexGuard 加固后的 OkHttp `CertificatePinner`；
4. Native 握手后 Pinning（如 `libcurl` 的 `CURLOPT_PINNEDPUBLICKEY`、C++ 调 `SSL_get_peer_certificate` 计算 SPKI 哈希）；
5. 除 `libflutter.so` ARM64 外的静态链接 BoringSSL（Flutter x86_64、`libconscrypt_jni.so`、C++ SDK 静态 BoringSSL）与 MbedTLS/WolfSSL；
6. **Cronet / WebView 的 `isKnownRoot == true` 陷阱**：`DebugCa` 挂载进系统证书库后，Chromium `X509Util.isKnownRoot(DebugCa)` 返回 `true`，反而主动触发 `CronetEngine.Builder.addPublicKeyPins` 与 Certificate Transparency 拦截。

### 1.2 核心架构思想：代理 + Zygisk 双向协同

传统 Frida / Xposed 模块无法控制 MITM 代理，只能在上层 App 代码里逐个拦截校验函数。**AxiomCap 同时掌控 MITM 代理（`engine/`）和 Zygisk 模块（`zygisk/`）**：

> 几乎所有 SSL Pinning 失败的根本原因，都是 App 在 TLS 层读取到的对端证书链是 `[MITM_Leaf, DebugCa]`，而非真实上游服务器的证书链 `[Real_Leaf, Real_Intermediate, ...]`。

让代理在 MITM 叶子证书的非关键 X.509 扩展中携带**经会话 MAC 认证的真实上游证书链（及 SCT/OCSP）**，并在目标进程的 TLS 证书读取出口（Conscrypt JNI + OpenSSL/BoringSSL PLT）原样回放真实上游证书链，即可在不 Hook 任何 App 业务类、不碰 ART 私有内部结构的前提下，**通杀几乎全部上层和 Native 握手后 Pinning**。

### 1.3 已拍板的关键决策

| 决策项 | V3（方案 A）拍板方案 | 理由 |
|---|---|---|
| **模块拆分与命名** | 拆分为两个独立模块：① 系统 CA 模块 `id=axiomcap_ca`（`axiomcap-ca.zip`，纯 Shell 挂载 `AxiomCapCa`，不依赖 Zygisk）；② 证书固定绕过模块 `id=axiomcap_unpin`（`axiomcap-unpin.zip`，`version=3.0.0` / `versionCode=300`，不含设备证书，独占 `/data/adb/axiomcap/`） | 不需要 SSL Unpinning 的用户可只装纯 CA 模块，零 Zygisk 依赖和注入暴露面；两者可独立启停、升级、卸载；`unpin_ctl.sh` 自动检测旧版一体化 `axiomcap_ca/zygisk` 残留冲突 |
| **ABI 策略** | **仅构建 64 位（`arm64-v8a`、`x86_64`）**，不再支持 32 位静态 BoringSSL inline hook；默认 `axiom.zygisk32=false`（若未来显式开启也仅提供 PLT Hook，零 ARM32 inline 汇编复杂度） | Google Play 2019 年起强制 64 位，Android 10+ 上 32 位 Flutter/独立进程占比极低，不为 0.001% 场景引入 1.8 万行 Thumb-2 指令重定位复杂度 |
| **第三方依赖预算** | **仅保留 `lsplt`（~600 行，Apache-2.0）+ `xdl`（~2,302 行，MIT）**，彻底移除 `lsplant`、`dobby`、`shadowhook`、`bhook`、`micro-ecc` | 第三方总行数从 157,738 降至 **<3,000 行（-98.2%）**；100% 消除 LGPL-3.0 隔离复杂度与 C++23 modules 依赖 |
| **上层 Pinning 机制** | **代理协同「真实上游证书链回放」** + **Zygisk `api->hookJniNativeMethods`** + **公开标准 `java.security.Provider`** | 彻底摆脱 ART 版本脆弱性与 R8 混淆对抗，同时扩大对自定义 Pinning、CT、`libcurl`、Cronet/WebView 的覆盖 |
| **密码学边界（`ca_bound`）** | **单会话 256-bit 随机 `session_mac_key` + `HMAC-SHA256`**（内嵌于非关键 X.509 扩展，覆盖 `leaf_spki` + `SNI` + 有效期 + 上游证书链） | ~120 行纯 C 替代 39,916 行 `micro-ecc`；抓包停止或会话轮换立即密码学失效，安全性强于静态 `DebugCa` 验签 |
| **静态 BoringSSL 支持** | 泛化为 **64 位通用静态 BoringSSL 扫描器**（ARM64 + x86_64）+ 自研 ~300 行 `dlopen` 期 fail-closed inline trampoline | 覆盖 `libflutter.so`（ARM64 + x86_64）、`libconscrypt_jni.so` 及其他静态 BoringSSL `.so` |
| **NetLab 测试夹具** | **改造 `netlab` 淘汰不可达的合成假 Pin（`sha256/AAA...=`）**，改为固定真实测试上游的 SPKI | 真实生产 App 不存在“连真实服务端都过不了的假 Pin”；改造后可做真实的“直连 200 → 仅代理拒绝 → 开启绕过 200 → 伪造 CA 拒绝”四态验收 |

### 1.4 明确非目标与诚实边界

- **不覆盖强 RASP / 反注入 / `.text` 完整性自检对抗**（银行、部分游戏加固），也不覆盖静态链接 Go (`crypto/tls`)、Rust (`rustls`) 或完全私有加密协议。
- **不支持“无真实上游且硬编码了假 Pin”的场景**：例如 Local Mock 拦截一个完全不存在的离线域名且 App 还对该域名硬编码了 OkHttp Pin，此时没有真实上游证书可回放。真实生产 App 不会硬编码与自身上游不符的 Pin。
- **不覆盖纯非 Conscrypt Java TLS 实现（如 BouncyCastle `BCJSSE`）的握手后 Pinning**：`AxiomProvider` 会覆盖其 `SSLContext`/`TrustManager`，但极罕见的自研 `SSLSession` 握手后校验不在默认覆盖范围内。
- **冷缓存首连开销**：开启 Unpin 后，每个新 `(dest_ip:port, sni)` 的首次连接需额外做一次上游 TLS 证书探测（singleflight 去重、2.5 秒上限、15 分钟缓存），后续连接 0 ms 额外开销；关闭 Unpin 或非 Root 模式下零开销。

---

## 2. 总体架构与端到端数据流

### 2.1 系统总览

```text
┌──────────────────────────────────────────────────────────────────────────────┐
│                             AxiomCap (Android App)                           │
│  ┌─────────────────────┐  ┌─────────────────────────┐  ┌──────────────────┐  │
│  │ UnpinManager        │  │ Go MITM Engine (engine/) │  │ DebugCa / UI     │  │
│  │ 生成 session_mac_key│─▶│ upstream_cert.go:        │  │ 导出 v3.0 单.so  │  │
│  │ 经 stdin 写入       │  │   探测+缓存真实上游链/SCT│  │ 模块 ZIP（仅64位）│  │
│  │ config.v1 (0600)    │  │ certificate.go:          │  │ 诊断/命中统计    │  │
│  └──────────┬──────────┘  │   签发 MITM 叶子证书     │  └──────────────────┘  │
│             │ su stdin    │   + 非关键 AxiomShadowExt│                        │
└─────────────┼─────────────│   + HMAC-SHA256 认证标签 │────────────────────────┘
              ▼             └────────────┬─────────────┘
┌───────────────────────────────┐        │ TLS 握手下发 MITM 叶子证书（含扩展）
│ /data/adb/axiomcap/ (0700)    │        ▼
│  ├── config.v1 (含 mac_key)   │   ┌──────────────────────────────────────────┐
│  ├── module.state             │   │         目标 App 进程 (Zygisk v4)        │
│  ├── status.v1                │   │                                          │
│  └── breaker.state            │   │ 1. 非目标/黑名单/熔断 -> DLCLOSE 卸载     │
└─────────────▲─────────────────┘   │ 2. Layer 1 (lsplt + dlopen 增量监听):     │
              │ root 读写           │    - BoringSSL/OpenSSL 握手校验放行       │
┌─────────────┴─────────────────┐   │    - OpenSSL/BoringSSL 读证书接口回放上游 │
│ Zygisk Companion (root)       │   │    - MbedTLS / WolfSSL PLT 放行          │
│  - 策略/黑名单/熔断判定        │◀─▶│ 3. Layer 2 (Zygisk hookJniNativeMethods):│
│  - 下发 session_mac_key       │IPC│    - Conscrypt NativeCrypto 证书/SCT回放 │
│  - OP_QUERY_LIVE 热刷新密钥    │   │ 4. Layer 3 (公开 java.security.Provider):│
│  - 聚合状态与命中事件          │   │    - SSLContext 包装 TrustManager        │
└───────────────────────────────┘   │    - AndroidCAStore -> isKnownRoot=false │
                                    │    - ApplicationConfig.mTrustManager 包装│
                                    │ 5. Layer 4 (仅 64 位, dlopen 期):         │
                                    │    - 通用静态 BoringSSL 扫描 + 轻量跳板   │
                                    └──────────────────────────────────────────┘
```

### 2.2 完整 TLS 握手与上游证书链回放时序

```text
App (OkHttp/Conscrypt/libcurl/Cronet)     AxiomCap Target Module              AxiomCap Go Engine               Real Upstream
  │                                                 │                                 │                               │
  │─── TCP + TLS ClientHello (SNI=api.ex.com) ─────▶│────────────────────────────────▶│                               │
  │                                                 │                                 │── (冷缓存时) TLS Probe ──────▶│
  │                                                 │                                 │◀── Real CertChain + SCT/OCSP ─│
  │                                                 │                                 │  签发 MITM Leaf (DebugCa)     │
  │                                                 │                                 │  嵌入 AxiomShadowExt:         │
  │                                                 │                                 │   [HMAC-SHA256 + RealChain]   │
  │◀── ServerHello + MITM Leaf + CertificateVerify ─│◀────────────────────────────────│                               │
  │  (BoringSSL 用 MITM Leaf 公钥验证签名通过)       │                                 │                               │
  │                                                 │                                 │                               │
  │── BoringSSL custom_verify / X509_verify_cert ──▶│                                 │                               │
  │                                                 │ 1. 解析 AxiomShadowExt          │                               │
  │                                                 │ 2. 校验有效期 + SNI + HMAC-SHA256│                               │
  │                                                 │    (SessionGen 变化则热刷一次IPC)│                               │
  │                                                 │ 3. 缓存 (SSL* -> RealChain/SCT) │                               │
  │◀── 返回 ssl_verify_ok (0) / 1 ──────────────────│                                 │                               │
  │                                                 │                                 │                               │
  │── OkHttp / HostnameVerifier / CT / libcurl ────▶│                                 │                               │
  │   调用 SSL_get0_peer_certificates /             │ 4. 命中验证过的 MITM 叶子证书    │                               │
  │        SSL_get_peer_certificate / SCT           │                                 │                               │
  │◀── 返回 Real CertChain + Real SCT/OCSP ─────────│                                 │                               │
  │                                                 │                                 │                               │
  │  OkHttp CertificatePinner / 混淆 Pinner /       │                                 │                               │
  │  AndroidCertificateChainCleaner / Appmattus CT /│                                 │                               │
  │  自定义 HostnameVerifier / Interceptor / libcurl │                                 │                               │
  │  全部用真实上游链自然校验通过 ✅                  │                                 │                               │
```

---

## 3. 第三方依赖裁剪与许可清单

### 3.1 彻底移除的第三方依赖与冗余模块

| 移除项 | 路径 | 节省行数 | 附带消除的复杂度 |
|---|---|---:|---|
| `lsplant`（含 `dex_builder`/`slicer`/`phmap`） | `zygisk/third_party/lsplant/` | 58,653 | 消除 LGPL-3.0、`liblsplant.so`、SCM_RIGHTS FD 传递、C++23 modules、`libart.so` 私有符号耦合 |
| `micro-ecc` | `zygisk/third_party/micro-ecc/` | 39,916 | 消除 2.5 万行预计算表与跨平台汇编宏 |
| `dobby` | `zygisk/third_party/dobby/` | 24,315 | 消除双 inline hook 引擎维护 |
| `shadowhook` | `zygisk/third_party/shadowhook/` | 18,075 | 消除 ARM32 Thumb-2 复杂度与重复 `lss` |
| `bhook` | `zygisk/third_party/bhook/` | 13,193 | 消除重复 `lss`、`bytesig`、multi-hook hub |
| DEX 扫描器与缓存 | `zygisk/src/dex_scanner.{h,cpp}`、`zygisk/tests/dex_scanner_test.cpp` | ~1,100 | 不再扫描 APK DEX 字符串，也不再写 `/data/adb/axiomcap/dexcache/` |
| 冗余 Java Hook 类 | `MethodHooker.java`、`AxiomJavaUnpin.java` 中全部 Stage B 类名 Hook | ~800 | 替换为 ~280 行公开标准 `AxiomProvider` |
| 废弃开源声明 | `app/src/main/assets/notices/` 下 `lsplant@*`、`dex_builder@*`、`parallel-hashmap@*`、`dobby@*`、`shadowhook@*`、`bhook@*`、`micro-ecc@*`、`linux-syscall-support.txt` | — | 全部替换为 `lsplt` 1 份声明 + 保留 `xDL` & `zygisk-api` |

### 3.2 重构后的全部第三方依赖（<3,000 行）

| 组件 | 路径 | 代码量 | 许可证 | 职责 |
|---|---|---:|---|---|
| **LSPlt** (`LSPosed/LSPlt`) | `zygisk/third_party/lsplt/` | ~600 行 | Apache-2.0 | 极简 Android ELF PLT/GOT Hook（支持 `DT_JMPREL`、`DT_RELA`/`DT_REL`、`DT_ANDROID_RELA`、`GNU_HASH`/`SYSV_HASH`、RELRO `mprotect`），Magisk/ZygiskNext/ReZygisk 同款核心 |
| **xDL** (`hexhacking/xDL`) | `zygisk/third_party/xdl/` | ~2,302 行（可选去掉 `xdl_lzma.c` 降至 ~1,800 行） | MIT | 跨 Android 10–17 linker namespace 的安全 `.dynsym` 符号解析与 `dl_iterate_phdr` / `PT_LOAD` 节区查询 |
| **Zygisk API v4 header** | `zygisk/include/zygisk.hpp` | 391 行 | Unlicense | 模块入口、`connectCompanion`、`exemptFd`、`hookJniNativeMethods` |

> **依赖净变化**：**157,738 行 → ~2,900 行（-98.2%）**；许可收敛为纯 **MIT / Apache-2.0 / Unlicense**；APK 内嵌资产从 6 个 `.so`（~2.56 MB）收敛为 **2 个 64 位 `.so`（`arm64-v8a.so`、`x86_64.so`，预计合计 <450 KB）**。

---

## 4. 代理协同协议：`AxiomShadowExt` 与会话 `HMAC-SHA256` 认证

### 4.1 非关键 X.509 扩展规范

- **OID**：`1.3.6.1.3.4158.1`（`iso.org.dod.internet.experimental.4158.1`，`4158` 对应 ASCII `'AX'`），DER 编码内容字节固定为 7 字节：
  ```c
  constexpr uint8_t kOidAxiomShadowExt[] = {0x2B, 0x06, 0x01, 0x03, 0xA0, 0x3E, 0x01};
  ```
- **Critical 标志**：**必须为 `false`**（DER 编码省略 `critical` BOOLEAN 字段），确保所有未注入的客户端、系统校验器与 VPN-only 模式按 RFC 5280 §4.2 静默忽略。
- **`extnValue`（OCTET STRING 内部）二进制格式（全部小端序）**：

```text
Offset  Size    Field               Constraints
------  ------  ------------------  -----------------------------------------
0       4       magic               固定 "AXSH" (0x41, 0x58, 0x53, 0x48)
4       1       version             固定 1
5       1       flags               bit0=HAS_CHAIN, bit1=HAS_SCTS, bit2=HAS_OCSP
6       2       reserved            固定 0x0000（解析器要求为 0）
8       8       session_mac_gen     uint64 LE，与 config.v1 的 session_mac_gen 一致
16      32      hmac_tag            HMAC-SHA256(session_mac_key, transcript)
48      1       chain_count         0..6（上游 DER 证书数）
49      1       reserved2           固定 0x00
50      var     certs[chain_count]  每项: uint16 LE cert_len (1..12288) + cert_der[cert_len]
...     2+var   sct_list            uint16 LE sct_len (0..4096) + RFC 6962 SCTList 字节
...     2+var   ocsp_resp           uint16 LE ocsp_len (0..8192) + DER OCSPResponse 字节
```

- **总扩展长度硬上限**：`16384` 字节（16 KiB），使整张 MITM 叶子证书保持在 18 KiB 以内（远低于 TLS 证书消息上限与 `kMaxLeafDerSize = 65536`）。当上游链超过 12 KiB 时，优先保留 `leaf` 和紧邻的 `intermediate` 证书，丢弃末尾冗余根证书；若连单张 `leaf` 都超过 12 KiB 则仅跳过嵌入上游链（保留 `HMAC` 认证头）。

### 4.2 `HMAC-SHA256` Transcript 精确定义与安全边界

令 `tail = extnValue[48 .. end]`（从 `chain_count` 到扩展末尾的全部原始字节），`transcript` 定义如下：

```text
transcript =
    "axiomcap-shadow-v1\0"                      // 19 字节域分离前缀
 || uint32_le(len(leaf_spki_raw))               // MITM 叶子证书 SubjectPublicKeyInfo 完整 TLV 长度
 || leaf_spki_raw                               // 完整 SPKI SEQUENCE TLV 原始 DER 字节
 || uint32_le(len(canonical_sni))               // 小写 ASCII dNSName 长度（与 engine/certificate.go 唯一 SAN 一致）
 || canonical_sni                               // 小写 ASCII dNSName 字节
 || int64_le(leaf_not_before_unix)              // 证书 notBefore UTC Unix 秒
 || int64_le(leaf_not_after_unix)               // 证书 notAfter UTC Unix 秒
 || uint64_le(session_mac_gen)                  // 会话密钥代次
 || uint8(flags)                                // 扩展 flags
 || uint32_le(len(tail))                        // tail 长度
 || tail                                        // 上游链 + SCT + OCSP 原文
```

**密码学安全属性（对比原 `micro-ecc` 静态 `DebugCa` ECDSA 验签）**：
1. **防伪造**：`session_mac_key` 是 32 字节密码学随机数（CSPRNG），仅存在于 AxiomCap 内存与 `0600 root:root` 的 `/data/adb/axiomcap/config.v1` 中，永不明文出机。局域网攻击者无法伪造 `hmac_tag`。
2. **防重放与跨域名替换**：`transcript` 绑定了 `leaf_spki_raw`、`canonical_sni` 和证书有效期。即使攻击者抓到合法 MITM 证书，由于没有 AxiomCap 内存中临时生成的叶子私钥，无法通过 TLS `CertificateVerify`；篡改公钥、域名、有效期或上游证书链都会使恒定时间比对（constant-time compare）失败。
3. **会话级即时吊销（比静态 CA 验签更强）**：每次开始抓包轮换新 `session_mac_key`（`session_mac_gen++`），停止抓包时将 `config.v1` 中的 `session_mac_key` 置空、`capture_active=0`。抓包一停，即使 `DebugCa` 仍在系统证书库且目标 App 未重启，旧证书也立即无法通过验证。
4. **零第三方加密代码**：`zygisk/src/ca_verifier.cpp` 仅需自包含 **~120 行纯 C 的 SHA-256 + HMAC-SHA256**（可直接复用/保留标准 FIPS 180-4 实现）+ 现有的轻量 ASN.1 DER 解析器（复用现有 `parse_x509_cert` 提取 `spki_raw`、`notBefore`、`notAfter`、`dns_sans` 和 `kOidAxiomShadowExt`），完全删除 `third_party/micro-ecc/`（-39,916 行）。

### 4.3 `engine/` 上游证书探测、缓存与签发设计

在 `engine/` 新增 `engine/upstream_cert.go`（约 180 行）并扩展 `engine/certificate.go`、[engine/network.go](../../engine/network.go)、[engine/quic.go](../../engine/quic.go)、[engine/model.go](../../engine/model.go)：

1. **`Config` 新增字段**（`engine/model.go`）：
   ```go
   UnpinMacKey []byte // 32 字节（JSON base64 传入）；为空表示未启用代理协同扩展
   UnpinMacGen uint64 // 与 config.v1 的 session_mac_gen 严格一致
   ```
   - 未开启 Unpin 时 `UnpinMacKey` 为空，`engine/certificate.go` 走完全原始路径（**零探测、零扩展、零延迟**）。

2. **上游证书探测器 `upstreamCertCache`**（`engine/upstream_cert.go`）：
   - **数据结构**：
     ```go
     type upstreamBundle struct {
         certs     [][]byte  // 真实上游 DER 证书链（leaf 在 index 0）
         sctList   []byte    // RFC 6962 SignedCertificateTimestampList（可选）
         ocsp      []byte    // DER OCSPResponse（可选）
         fetchedAt time.Time
         failed    bool      // 负缓存（短 TTL 30s，避免离线域名每次都等超时）
     }
     ```
   - **缓存策略**：Key 为 `destAddr + "|" + sni`，上限 256 条（LRU/淘汰最旧），正常 TTL **15 分钟**，失败负缓存 TTL **30 秒**。
   - **并发去重（Singleflight）**：同一 `(destAddr, sni)` 并发到达多个连接时，仅发起 **1 次**上游探测，其余连接共享结果通道。
   - **探测实现（TCP TLS）**：
     - 独立超时 `2500ms`（受父 `ctx` 取消约束）；
     - 构造 `tls.Config{ServerName: sni, MinVersion: tls.VersionTLS12, InsecureSkipVerify: true, NextProtos: []string{"h2", "http/1.1"}}`：
       - **为何探测阶段用 `InsecureSkipVerify: true`**：探测连接**绝不发送任何 HTTP 请求或用户凭据**，仅在 `VerifyConnection` 回调中提取 `cs.PeerCertificates`、`cs.SignedCertificateTimestamps`、`cs.OCSPResponse` 后立即返回哨兵错误 `errProbeCaptured` 断开连接。这样即使目标 App 连接的是自签名内网/测试服务端（App 通过自有 TrustManager/Pin 信任它），代理也能抓到真实上游证书；实际转发 HTTP 请求时，[engine/http.go](../../engine/http.go#L123) 的 `e.transport` 仍保持原有上游证书校验不变。
       - 兼容 mTLS 服务端：TLS 1.2/1.3 均在客户端发送客户端证书之前下发服务端 `Certificate`，`VerifyConnection` 在发送客户端证书前即已捕获完整上游链。
     - 将 Go 返回的 `[][]byte` 形式的 `SignedCertificateTimestamps` 打包为 RFC 6962 `SignedCertificateTimestampList`（`uint16_be(total) || repeat(uint16_be(len(s)) || s)`），与 Conscrypt `SSL_get_signed_cert_timestamp_list` 字节格式完全一致。
   - **QUIC / HTTP/3 兼容**（`engine/quic.go`）：
     - 先用同一 TCP 探测（端口通常为 443，99% HTTP/3 站点在 TCP:443 下发同一证书，且共享缓存）；TCP 不可达时降级用 `quic.DialAddr`（超时 2s）读取 `conn.ConnectionState().TLS.PeerCertificates`。
   - **跳过探测条件**：
     - 请求命中 `block` 规则时跳过（已有逻辑在 TLS 握手前已返回）；
     - 若配置了纯离线本地 Mock 且上游拨号失败，触发 30s 负缓存并下发不带上游链（但仍带合法 `HMAC` 认证头）的 `AxiomShadowExt`。

3. **证书签发与 Session Ticket 控制**（`engine/certificate.go`、`engine/network.go`）：
   - `debugCA` 新增 `certificateForFlow(ctx context.Context, destAddr string, hello *tls.ClientHelloInfo)`：
     - 叶子缓存 key 改为 `destAddr + "|" + host`（每个抓包会话重建 `debugCA`，天然隔离 `UnpinMacGen`）；
     - 若 `len(ca.macKey) == 32`：先生成叶子密钥并组装 TBS 字段，调用 `ca.upstream.lookup(ctx, destAddr, host)` 获取 `upstreamBundle`，构造 `AxiomShadowExt`（含 `HMAC-SHA256`）加入 `leaf.ExtraExtensions`，再调 `x509.CreateCertificate`。
   - 开启 Unpin 时，在 `tls.Server` 的 `tls.Config` 上设置 `SessionTicketsDisabled: true`（可选，且目标端 JNI Hook 也会从 `chain[0]` 重新解析扩展，双保险避免旧会话缓存泄露未替换的 MITM 证书）。

### 4.4 密钥同步与免重启目标应用热刷新

为解决“用户在开启抓包前就已启动目标 App，或同一目标 App 跨多次启停抓包”的体验问题：
1. `UnpinManager` 在每次 `captureActive = true` 启动可控抓包时，用 `SecureRandom` 生成 32 字节 `session_mac_key` 并单调递增 `session_mac_gen`：
   - 同步传给 Go `Engine`（`Config.UnpinMacKey`、`Config.UnpinMacGen`）；
   - 通过 `unpin_ctl.sh` 的 **`stdin`**（严禁走 CLI 参数，避免暴露在 `/proc/<pid>/cmdline`）写入 `config.v1`（`0600 root:root`）。
2. 停止抓包时，`unpin_ctl.sh` 将 `capture_active=0` 且 `session_mac_key=` 置空（或保留 gen 递增）。
3. 目标进程侧缓存当前 `(cached_mac_gen, cached_mac_key)`：
   - 正常握手：`ext.session_mac_gen == cached_mac_gen` → **0 次 IPC，纯内存 HMAC 验证（~2 µs）**。
   - 会话切换：`ext.session_mac_gen != cached_mac_gen` → 限流触发 1 次 `OP_QUERY_LIVE`（每进程最多每 2 秒 1 次，防恶意包刷 IPC），从 Companion 拉取最新的 `(capture_active, session_mac_gen, session_mac_key[32])` 后立即完成验证。
   - **效果**：用户无需每次启停抓包都强杀重启目标 App；抓包停止后 2 秒内（或密钥清空后立即）失效。

---

## 5. Zygisk 模块四层实现规范

模块入口与生命周期（[zygisk/src/module.cpp](../../zygisk/src/module.cpp)）保持原有安全基线不变：`system_server` / child zygote / 非目标 / 黑名单 / 熔断进程在 `preAppSpecialize` 立即 `DLCLOSE_MODULE_LIBRARY` 彻底卸载；保留 `exemptFd` 维持 Companion 长连接。**移除** `fetch_and_load_lsplant` 与一切 LGPL 动态加载逻辑。

### 5.1 Layer 1：Native PLT/GOT Hook（`lsplt` + 增量 `dlopen` 监听）

文件：`zygisk/src/native_hooks.cpp`、`zygisk/src/dl_monitor.cpp`

1. **Hook 引擎替换**：
   - 使用 `lsplt::MapInfo::Scan()` + `lsplt::RegisterHook(dev, inode, sym, proxy, &orig)` + `lsplt::CommitHook()` 替代 `bhook`。
   - 针对每个被 Hook 的符号，保存原函数指针（若不同 `.so` 解析到不同 TLS 实现，以 `xdl_addr` 识别调用目标所属 `fbase` 并映射到 `TlsLibSyms` 槽位，逻辑可沿用现有 `get_or_register_tls_slot`）。
2. **动态加载监听（`dl_monitor.cpp`）**：
   - 初始化时通过 `lsplt` Hook 已加载模块（含 `libart.so`、`libnativeloader.so`、`libdl.so`、App 既有 `.so`）对 `dlopen`、`android_dlopen_ext`、`__loader_dlopen`、`__loader_android_dlopen_ext` 的 PLT 调用。
   - 每次回调成功加载新 `.so` 后：
     1. 增量扫描新映射的 `(dev, inode)`，仅对新 `.so` 注册下列 TLS PLT 符号并 `CommitHook`；
     2. 仅在 64 位且 `enable_static_tls == true` 时，触发 Layer 4 静态 BoringSSL 扫描。
3. **PLT Hook 符号完整清单（三组）**：
   - **A 组：握手校验拦截（沿用并精简自 V1）**
     - `SSL_CTX_set_custom_verify` / `SSL_set_custom_verify`（BoringSSL / 系统 Conscrypt）
     - `SSL_CTX_set_verify` / `SSL_set_verify` / `X509_verify_cert`（OpenSSL / `libcurl` / C++）
     - `SSL_get_verify_result` / `SSL_free` / `SSL_CTX_free`
     - 验证通过（`AxiomShadowExt` HMAC 合法，或生效中的 `permissive`）时：将提取到的 `ShadowCertBundle`（上游链、SCT、OCSP）绑定到 `ssl` 指针表（上限 512，LRU 淘汰，`SSL_free` 时释放），并返回 `ssl_verify_ok (0)` / `1`。
   - **B 组：新增 Native 握手后证书回放（解决 `libcurl CURLOPT_PINNEDPUBLICKEY` 等）**
     - `SSL_get0_peer_certificates(const SSL *ssl)`（BoringSSL）：若 `ssl` 关联了上游链（或当前返回栈首元素携带合法 `AxiomShadowExt`），用该库自身解析的 `sk_new_null` + `CRYPTO_BUFFER_new` 构造并缓存于 `ssl` 生命周期的替代 `STACK_OF(CRYPTO_BUFFER)*`（`SSL_free` 时通过 `sk_pop_free(..., CRYPTO_BUFFER_free)` 释放）。
     - `SSL_get_peer_certificate(const SSL *ssl)` / `SSL_get1_peer_certificate(const SSL *ssl)`（OpenSSL 1.1 / 3.0，含 `libcurl`）：用同库 `d2i_X509` 返回上游叶子证书的新增引用 `X509*`（调用方负责 `X509_free`，零泄漏风险）。
     - `SSL_get_peer_cert_chain(const SSL *ssl)`（OpenSSL）：返回缓存于 `ssl` 生命周期的替代 `STACK_OF(X509)*`（`SSL_free` 时释放）。
   - **C 组：新增 MbedTLS / WolfSSL 支持**
     - `mbedtls_x509_crt_verify` / `mbedtls_x509_crt_verify_with_profile`：从 `crt->raw.{p, len}` 提取叶子 DER 走同一 `evaluate_leaf_policy`，通过时置 `*flags = 0` 并返回 `0`（注意 MbedTLS 结构体首字段稳定，仅当 `raw.len` 落在合理 DER 范围且首字节为 `0x30` 时解析，否则完全透传原函数）。
     - `wolfSSL_CTX_set_verify` / `wolfSSL_set_verify`：包装验证回调，逻辑与 OpenSSL 回调一致。

### 5.2 Layer 2：Conscrypt JNI 上游证书链回放（Zygisk 内置 `api->hookJniNativeMethods`）

文件：`zygisk/src/jni_conscrypt_hooks.cpp`（~220 行，**零第三方 Hook 库**）

1. **调用时机**：在 `postAppSpecialize` 返回前调用（Zygisk 文档规定 `api->hookJniNativeMethods` 必须在 `postAppSpecialize` 内完成）。
2. **确保 `<clinit>` 已完成**：
   - 先通过 `env->FindClass("com/android/org/conscrypt/NativeCrypto")` 定位类，再访问任意静态成员（如 `GetStaticFieldID` / `Class.forName("com.android.org.conscrypt.NativeCrypto", true, null)`）确保 `libjavacrypto.so` 已完成 `RegisterNatives`。
3. **Hook 目标方法（Android 10–17 稳定签名）**：
   ```cpp
   JNINativeMethod methods[] = {
       {"SSL_get0_peer_certificates",
        "(JLcom/android/org/conscrypt/NativeSsl;)[[B",
        reinterpret_cast<void*>(&hook_SSL_get0_peer_certificates)},
       {"SSL_get_signed_cert_timestamp_list",
        "(JLcom/android/org/conscrypt/NativeSsl;)[B",
        reinterpret_cast<void*>(&hook_SSL_get_signed_cert_timestamp_list)},
       {"SSL_get_ocsp_response",
        "(JLcom/android/org/conscrypt/NativeSsl;)[B",
        reinterpret_cast<void*>(&hook_SSL_get_ocsp_response)},
   };
   api_->hookJniNativeMethods(env_, "com/android/org/conscrypt/NativeCrypto", methods, 3);
   ```
   - 逐项检查回填后的 `methods[i].fnPtr != nullptr`，单个方法缺失仅记录告警并跳过，绝不崩溃。
4. **`hook_SSL_get0_peer_certificates` 执行逻辑**：
   - 调用原函数得到 `jobjectArray orig_chain`；
   - 若非空，先按 `(void*)ssl` 查 Layer 1 已验证的 `ShadowCertBundle` 缓存；若未命中（例如 TLS 会话恢复或未经过 PLT 钩子），读取 `orig_chain[0]` 的 DER 字节，调用 `verify_and_extract_shadow_bundle(leaf_der, /*sni=*/"")` 验证 `AxiomShadowExt` 的 `HMAC-SHA256` 与有效期；
   - 若验证通过且 `upstream_certs` 非空：
     - 将 `scts` / `ocsp` 写入 `ssl` 缓存供另外两个 JNI 钩子返回；
     - 用标准 JNI `NewObjectArray(count, byteArrayClass, nullptr)` + `NewByteArray` 构造并返回**真实上游证书链 `byte[][]`**；
     - 限流上报 `EventType::kJavaBypass`（`detail_code = kDetailConscryptShadowReplay`）。
   - 否则原样返回 `orig_chain`。
5. **覆盖效果**：
   - Conscrypt 的 `ActiveSession.getPeerCertificates()`、`OkHttp 2/3/4/5 CertificatePinner`（含任意 R8/DexGuard/字符串加密混淆）、`AndroidCertificateChainCleaner`、`HostnameVerifier`、OkHttp `Interceptor`、`Appmattus CertificateTransparency`（含 SCT 验证）、`TrustKit`、React Native、Retrofit、Ktor 全部天然获得真实上游证书链并通过校验。

### 5.3 Layer 3：公开标准 `java.security.Provider` 与 Cronet / WebView 支持（零 LSPlant）

文件：`zygisk/src/java_provider_init.cpp`（~200 行）+ `zygisk/java-helper/src/dev/axiomcap/unpin/`（精简为 4 个极简类，共 ~320 行 Java）

仍通过 `InMemoryDexClassLoader` 在内存中加载内置 Helper DEX（零落盘），但**彻底移除 `LSPlant`、`MethodHooker`、Stage B 类名反射与 `dex_scanner`**：

1. **`AxiomProvider extends java.security.Provider`**（公开 JDK API，调用 `Security.insertProviderAt(provider, 1)`）：
   - **服务 1：`SSLContext`（`TLS` / `TLSv1.2` / `TLSv1.3` / `SSL` / `Default`）**：
     - `AxiomSslContextSpi` 委托给紧随其后的真实 Provider（如 `AndroidOpenSSL` / `Conscrypt`），并在 `engineInit(km, tms, sr)` 中把自定义 `X509TrustManager` / `X509ExtendedTrustManager` 包装为 `AxiomExtendedTrustManager` / `AxiomTrustManager`（验签通过 `NativeBridge.nativeEvaluateLeaf` 走同一 `HMAC-SHA256` 校验）。
     - 对极少数不走系统 Conscrypt 的自定义 JSSE（如 `BCJSSE`）提供兜底，且永不依赖 ART 内部结构。
   - **服务 2：`KeyStore.AndroidCAStore`（根治 Cronet / WebView 的 `isKnownRoot` 陷阱）**：
     - `AxiomAndroidCaStoreSpi` 委托给真实的 `AndroidCAStore` Provider，并在**每个实例**上维护一个布尔标记 `aliasesEnumerated`：
       - `engineAliases()` 被调用时将 `aliasesEnumerated = true`（如 App 执行 `TrustManagerFactory.init(androidCaStore)` 枚举全部受信任 CA 时，`DebugCa` 照常可见）；
       - `engineGetCertificate(String alias)` 被调用时，若 `aliasesEnumerated == false` 且 `alias.startsWith("system:" + debugCaSubjectHash + ".")` 且取出的证书 SHA-256 等于本机 `DebugCa`（仅匹配这一条系统证书，零误伤）：**返回 `null`**。
     - **原理**：Chromium / Cronet / WebView 的 `X509Util.isKnownRoot(X509Certificate)`（无论是否被 R8 混淆、无论来自静态库还是 GMS Cronet 动态加载）**从不调用 `aliases()`**，而是直接拼接 `"system:" + hash + ".0"` 调用 `sSystemKeyStore.getCertificate(...)`。返回 `null` 后，`isKnownRoot(DebugCa)` 为 `false` → Chromium 的 `TransportSecurityState::CheckPublicKeyPins` 和 CT 校验器**按设计自动跳过全部 `addPublicKeyPins`、内置静态 Pin 与 Certificate Transparency 检查**，且不破坏系统 `TrustedCertificateStore` 对 `DebugCa` 的信任。

2. **WebView / Cronet + `NetworkSecurityConfig <pin-set>` 兜底（`ApplicationConfig` 轻量 JNI 包装）**：
   - 普通 Conscrypt 请求的 `NetworkSecurityConfig <pin-set>` 已被 Layer 1 拦截；只有 WebView / Cronet 的静态 BoringSSL 会经 `X509Util` 直接调用 Java `NetworkSecurityTrustManager.checkPins`。
   - **做法**：在无 App Java 栈帧的原生线程（天然豁免 Android 9–17 hidden API 限制，无需 `MakeDexFileTrusted`）或首次触发 `AxiomAndroidCaStoreSpi` 回调到 JNI 时，检查 `android.security.net.config.ApplicationConfig.getDefaultInstance()` 的 `mTrustManager` 字段（在 AOSP Android 10–17 中稳定声明为接口类型 `javax.net.ssl.X509TrustManager`），若其尚未包装，则替换为 `new AxiomExtendedTrustManager((X509ExtendedTrustManager) orig)`。
   - **安全与降级**：严格保持 `ca_bound`（仅对通过本机 `HMAC-SHA256` 验证的叶子证书放行）；若未来 Android 版本修改字段名，捕获异常静默跳过，绝不崩溃。

### 5.4 Layer 4：64 位通用静态 BoringSSL 扫描与 `dlopen` 期 Inline Trampoline（零第三方 Inline Hook）

文件：`zygisk/src/static_tls_scanner.cpp`（由 `flutter_scanner.cpp` 泛化而来）+ `zygisk/src/inline_hook_64.cpp`（~300 行，仅在 `__aarch64__` / `__x86_64__` 编译）

1. **通用静态 BoringSSL 扫描器（`static_tls_scanner.cpp`）**：
   - **扫描对象**（不再硬编码 `"libflutter.so"`）：
     - 在 `dlopen` 回调与初始化阶段，筛选位于 `/data/app/` 或 `/data/user/` 下（或基名含 `flutter` / `conscrypt` / `boringssl` / `cronet`）的非系统共享库（跳过 `/system/`、`/apex/`、`/vendor/` 下的系统库，且单库文件映射 `< 128 MiB` 才扫；去重 `fbase`）。
   - **快速预过滤（<1 ms 跳过无关 `.so`）**：
     - 先查 `.dynsym` 是否直接导出 `ssl_crypto_x509_session_verify_cert_chain`；
     - 未导出时，扫描只读 `PT_LOAD` 段是否存在精确 NUL 结尾字面量 `"ssl_client"` **和** `"ssl_server"`；绝大多数不含 BoringSSL 的业务 `.so` 在这一步毫秒级跳过。
   - **双 64 位架构交叉引用定位**：
     - **ARM64 (`arm64-v8a`)**：沿用现有且已单测验证的 `ADRP + ADD` 相邻交叉引用（距离 ≤ 128 字节）+ `ssl_x509.cc` 二次消歧 + 函数序言回溯。
     - **x86_64 (`x86_64`)**：新增 `RIP-relative LEA`（`48 8D <modrm: mod=00, rm=101> <disp32>` / `4C 8D ...`）扫描，定位相邻引用 `"ssl_client"` 与 `"ssl_server"` 的位置，向上回溯函数边界（`CC` INT3 / `C3` RET / `0F 1F` NOP 填充后的 `F3 0F 1E FA` ENDBR64 / `55 48 89 E5` / `41 57` 等标准序言），同样严格执行**唯一命中原则**（0 命中或多候选歧义绝不打桩，仅上报 `kStaticTlsPatternMiss`）。
   - **回调安全约束**：
     - `proxy_static_boringssl_verify` 沿用现有保守策略：因去符号静态 BoringSSL 不应猜测内部 `SSL_HANDSHAKE` 结构偏移，通过 `query_live_capture_active()`（3 秒缓存，查 Companion）确认 `capture_active == 1` 才返回 `true`，停抓包后自动恢复调用原函数。

2. **64 位 `dlopen` 期极简 Inline Trampoline（`inline_hook_64.cpp`，~300 行）**：
   - **前提优势**：仅在 `dlopen` 回调返回时（该 `.so` 尚未被业务/Dart 线程执行）对最多 1 个函数打一次性补丁，不需要运行时并发保护、不需要 unhook、不需要多框架 hub、不需要 ARM32 Thumb-2 指令重定位。
   - **ARM64 实现**：
     - 覆写前 4 条指令（16 字节）：`LDR X16, #8 (0x58000050)` + `BR X16 (0xD61F0200)` + `uint64_t proxy_addr`。
     - **严格白名单前导指令校验（Fail-Closed）**：逐条解码前 4 条指令——普通寄存器/栈操作指令（`PACIASP`、`BTI`、`SUB/ADD SP`、`STP/LDP`、`STR/LDR (non-literal)`、`MOV`）直接复制；支持 `ADRP`/`ADR`/`B`/`BL` 重定位；若遇到未实现的 PC 相对指令（如 `CBZ`/`CBNZ`/`TBZ`/`TBNZ`/`B.cond`/`LDR literal`），**直接返回失败并上报降级，绝不冒险改写**。
     - 跳板页采用 `mmap(MAP_PRIVATE | MAP_ANONYMOUS, PROT_READ | PROT_WRITE)` 写入后 `mprotect(PROT_READ | PROT_EXEC)`，目标代码页临时 `mprotect(RWX)` 写入后恢复 `RX`，并调用 `__builtin___clear_cache`。
   - **x86_64 实现**：
     - 覆写 ≥14 字节：`FF 25 00 00 00 00`（`JMP QWORD PTR [RIP+0]`）+ `uint64_t proxy_addr`，剩余字节用 `0x90`（NOP）填充。
     - 约 120 行精简 x86_64 序言指令长度解码器（覆盖 `ENDBR64`、`PUSH/POP r64`、`REX + MOV/SUB/ADD/LEA(非 RIP)/XOR/TEST/CMP`），遇到任何 `RIP-relative` 或未识别指令即 fail-closed 拒绝打桩。
   - **宿主机单测覆盖**：指令解码、重定位与 x86_64/ARM64 扫描器均可做成纯 C++ 逻辑，直接纳入宿主机 ASan/UBSan CTest。

---

## 6. 协议、配置与工程集成变更（V2.1 → V3.0）

### 6.1 `/data/adb/axiomcap/config.v1` 增量字段

保持行式 `key=value` UTF-8 格式与原有严格校验，仅做最小增量：

```ini
version=1
generation=42
enabled=1
capture_active=1
capture_expires_at=1797676800
session_id=550e8400-e29b-41d4-a716-446655440000
session_mac_gen=12
session_mac_key=<64位小写hex，32字节；capture_active=0 时置空>
mode=ca_bound
enable_native=1
enable_java=1
enable_static_tls=1
ca_sha256=<64位小写hex>
ca_subject_hash=<8位小写hex，对应 DebugCa.subjectHash，供 AndroidCAStore 匹配>
scope=include
package=dev.netlab
```

- **向后兼容**：`config_parser.cpp` 继续接受旧键名 `enable_flutter`（映射为 `enable_static_tls`）并容忍忽略旧键 `ca_der_b64`（不再需要传 8 KiB CA DER 做 P-256 验签，仅保留 `ca_sha256` 与 `ca_subject_hash` 用于 `AndroidCAStore` 精准识别！）。
- **安全约束**：`unpin_ctl.sh` 的 `write-config` 和新子命令 `update-session`（或统一走 `write-config`）**必须通过 `stdin` 接收配置，严禁将 `session_mac_key` 放在命令行参数中**。

### 6.2 `zygisk/src/protocol.h` 精简清单

- **升级版本号**：`kModuleVersionCode = 300`（与 `UnpinManager.UNPIN_MODULE_VERSION = "3.0.0"`、`UNPIN_MODULE_VERSION_CODE = 300` 一致）；模块目录更新为 `/data/adb/modules/axiomcap_unpin`。
- **删除的 IPC 操作**：`kGetLsplantFd (5)`、`kQueryDexCache (6)`、`kStoreDexCache (7)`、`kUpdateJavaStatus (8)` 全部删除，IPC 回归极简的 **4 个操作**：
  1. `kQueryPolicy (1)`：`QueryPolicyRespHeader` 直接携带定长 `uint64_t session_mac_gen`、`uint8_t session_mac_key[32]`、`char ca_sha256[65]`、`char ca_subject_hash[9]`（不再传输变长 `ca_der`，协议定长、零动态长度解析风险）。
  2. `kReportInit (2)`：保持不变，继续驱动崩溃熔断器（`breaker.cpp` 原样保留）。
  3. `kReportEvent (3)`：保持不变（`kNativeBypass`、`kJavaBypass`、`kFlutterBypass`/`kStaticTlsBypass`、`kCaMismatchReject`、`kStaticTlsPatternMiss`、`kJavaDegraded`）。
  4. `kQueryLive (4)`：`QueryLiveResp` 扩展携带最新的 `uint64_t session_mac_gen` 与 `uint8_t session_mac_key[32]`，同时支撑 `permissive` 租约查询、静态 BoringSSL 活体检查与**免重启密钥热刷新**。

### 6.3 构建脚本与 App 侧变更清单

1. **[app/build.gradle.kts](../../app/build.gradle.kts#L11)**：
   - 将 `axiom.zygisk32` 默认值改为 `"false"`（默认只编 `arm64-v8a` + `x86_64`）。
2. **[zygisk/build.sh](../../zygisk/build.sh)**：
   - 删除 Step 2b（`liblsplant.so` 的 CMake 构建、strip 与符号校验）及 `dest_dir/lib/` 输出；
   - 保留 16 KiB `PT_LOAD` 页对齐校验与严格 2 个导出符号校验（`zygisk_companion_entry`、`zygisk_module_entry`）。
3. **[zygisk/CMakeLists.txt](../../zygisk/CMakeLists.txt)**：
   - 删除 `axiom_uecc`、`axiom_bhook`、`axiom_shadowhook`、`dobby`、`dex_scanner.cpp`；
   - 接入 `third_party/lsplt`（~600 行）与 `third_party/xdl`（~2,302 行）；
   - `axiom_core`（宿主机 CTest 可测）包含：`config_parser.cpp`、`breaker.cpp`、`ca_verifier.cpp`（含自包含 SHA-256/HMAC-SHA256 与 `AxiomShadowExt` 解析）、`static_tls_scanner.cpp`、`inline_hook_64_decoder.cpp`（纯指令解码器，宿主机可单测）。
4. **[AxiomCapCa.kt](../../app/src/main/java/dev/axiomcap/AxiomCapCa.kt) 与 [UnpinManager.kt](../../app/src/main/java/dev/axiomcap/UnpinManager.kt)**：
   - CA 类与证书 CN 统一命名为 `AxiomCapCa`（兼容读取旧 keystore 别名 `dev.axiomcap.debug.ca`）；`AxiomCapCa.caModule()` 仅打包纯系统 CA 模块 `axiomcap-ca.zip`（`id=axiomcap_ca`，无 `zygisk/`）；
   - `UnpinManager.buildModule()` 独立打包无设备证书依赖的 `axiomcap-unpin.zip`（`id=axiomcap_unpin`、`version=3.0.0`、`versionCode=300`），`ALLOWED_MODULE_BIN_REGEX` 收紧为 `^zygisk/[a-z0-9_-]+\.so$`。
5. **[UnpinManager.kt](../../app/src/main/java/dev/axiomcap/UnpinManager.kt) & [Store.kt](../../app/src/main/java/dev/axiomcap/Store.kt)**：
   - 启动可控抓包且 Unpin 开启时，生成 32 字节 `sessionMacKey` + 递增 `sessionMacGen`，同步写入 Go `Engine` 的 `Config` 与 `config.v1`；停止抓包时清空 `sessionMacKey`；
   - 更新 `Diagnosis.kt` / `CertificateSettings.kt` 文案（将“Flutter 绕过”更准确地表述为“Flutter 及静态 TLS 绕过”，移除“应用层 DEX 扫描”相关旧提示）。

---

## 7. NetLab 真实 Pinning 改造与四态验收方案

### 7.1 为什么必须改造 NetLab 的合成假 Pin

当前 [netlab/src/main/java/dev/netlab/Transport.kt](../../netlab/src/main/java/dev/netlab/Transport.kt#L137-L157) 与 [network_security_config.xml](../../netlab/src/main/res/xml/network_security_config.xml#L8-L9) 使用了：
- 无条件抛异常的 `rejectingTm`；
- 写死 `sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=` 的假 Pin。

**在真实生产 App 中，这种“连真实服务器都无法通过”的假 Pin 并不存在**——真实 App 的 Pin 必然匹配其生产服务端叶子证书、中间 CA 或根 CA 的 SPKI，否则正常用户在无代理环境下根本无法联网。仅靠“强行屏蔽校验函数”去通过假 Pin，反而无法验证代理对真实证书链、SCT、链清洗器（`AndroidCertificateChainCleaner`）的兼容性。

### 7.2 NetLab 具体改造内容

1. **真实 HTTPS 测试源（两条路径互补）**：
   - **路径 A（零额外配置，直接跑公网/可控真实 HTTPS 源，如 `Target.Public` `https://httpbin.org`）**：上游证书本就受 Android 系统根证书信任，AxiomCap 代理（`e.transport` 使用系统根证书）与 `netlab` 均可直连；`netlab` 在用例执行前或通过内置“读取当前目标真实 SPKI”辅助函数获取该主机的真实 SPKI（或固定其公网根 CA SPKI，如 Amazon Root CA 1），避免硬编码易过期的公网叶证书。
   - **路径 B（离线确定性本地 HTTPS 测试源，扩展 [netlab/echo.py](../../netlab/echo.py) 或新增 `tools/pin_origin.py`）**：在 `tools/fixtures/netlab_pin/` 放置一套明确标注为**公开非敏感测试夹具**的测试 Root CA（`pin_root.pem`）与服务端证书（`pin_server.pem` + `pin_server.key`，SAN 包含 `pin.netlab.test`、`10.0.2.2`、`127.0.0.1`），启动本地 HTTPS 监听（如 `https://10.0.2.2:8766`）。注意：AxiomCap 的上游 `e.transport` 默认按系统根证书校验上游（`engine/http.go` 的 `originRoots`），因此离线本地自签源场景需在测试设备信任 `pin_root.pem`（或仅在 Go 单元测试/受控测试中注入 `originRoots`），避免 AxiomCap 代理自身拒绝未受信任的本地测试源。
   - 计算该测试服务端证书的**真实 SPKI SHA-256**（记作 `REAL_TEST_PIN_SHA256`）与测试 Root CA 证书（放进 `netlab/src/main/res/raw/netlab_pin_root.pem`）。
2. **改造 [netlab/src/main/res/xml/network_security_config.xml](../../netlab/src/main/res/xml/network_security_config.xml)**：
   - 对 `pin.netlab.test` 配置 `<trust-anchors><certificates src="@raw/netlab_pin_root" /></trust-anchors>` 与真实 `<pin-set>`（`REAL_TEST_PIN_SHA256` + 备份 pin）。
3. **改造 [Transport.kt](../../netlab/src/main/java/dev/netlab/Transport.kt) & [Catalog.kt](../../netlab/src/main/java/dev/netlab/Catalog.kt)**，扩展为 **5 项真实 Pinning 验收用例**：
   - `NETWORK_SECURITY_CONFIG`：`pin.netlab.test` 走真实 `<pin-set>`；
   - `CUSTOM_TRUST_MANAGER`：自定义 `X509TrustManager`，校验 `chain[0]` 的 SPKI 哈希等于目标真实 SPKI（不匹配才抛 `CertificateException`）；
   - `OKHTTP_PINNER`：OkHttp `CertificatePinner` 固定目标真实 SPKI；
   - `CUSTOM_HOSTNAME_VERIFIER`（新增）：自定义 `HostnameVerifier`，校验 `session.peerCertificates[0]` 的 SPKI 等于目标真实 SPKI；
   - `OKHTTP_INTERCEPTOR`（新增）：OkHttp `Interceptor` 在收到响应后检查 `response.handshake?.peerCertificates?.firstOrNull()` 的 SPKI（模拟高度混淆/自研应用层固定）。
   - 对于 `Target.Public`（如 `https://httpbin.org`）或用户自定义 HTTPS 目标：`netlab` 提供“直连采集当前目标真实 SPKI”或使用测试 Root/实时解析的 SPKI，无需硬编码易过期公网叶证书。
4. **重写仪器测试**：用 `PlanAUnpinTest.kt` 替换原依赖 `liblsplant.so` 的 [Phase2JavaUnpinTest.kt](../../netlab/src/androidTest/java/dev/netlab/Phase2JavaUnpinTest.kt)，在 Android 12 & 17 模拟器上实测：
   - OkHttp 4.12 `CertificatePinner` + 自定义 `HostnameVerifier` + OkHttp `Interceptor`（经上游证书回放通过，伪造无 MAC 证书被拒）；
   - `AxiomProvider` 的 `SSLContext` 包装；
   - `AxiomAndroidCaStoreSpi` 双验证：模拟 `X509Util.isKnownRoot` 直接 `getCertificate("system:<hash>.0")` 返回 `null`，而 `TrustManagerFactory.init(AndroidCAStore)` 枚举后仍正常包含 `DebugCa`；
   - `ApplicationConfig.mTrustManager` 包装后 `NetworkSecurityConfig <pin-set>` 严格遵守 `ca_bound`。

### 7.3 四态硬性验收矩阵

| 状态 | 操作 | 5 项 Pinning 样本预期 |
|---|---|---|
| **态 1：直连无代理** | 关闭 AxiomCap 抓包，直连本地测试 HTTPS 源 | 全部 **200 OK**（证明 Pin 配置真实有效） |
| **态 2：MITM 代理 + 关闭绕过** | 开启 AxiomCap 抓包（系统 CA 已装），总开关 OFF | 全部 **握手/Pin 校验失败**（证明 Pinning 真实拦截了 MITM） |
| **态 3：MITM 代理 + 开启绕过** | 开启 AxiomCap 抓包 + 总开关 ON（`ca_bound`） | 全部 **200 OK**，且 HTTP/2、断点改响应、JS 脚本、重放全链路正常 |
| **态 4：安全负测 & 作用域负测** | (a) 换用无关自签名 CA MITM；(b) 取消选中 `dev.netlab` | (a) 全部 **拒绝**；(b) `/proc/<pid>/maps` 无模块映射且 Pinning 保持拦截 |

---

## 8. 目标目录结构与分阶段实施里程碑

### 8.1 重构后 `zygisk/` 目录结构

```text
zygisk/
├── CMakeLists.txt
├── build.sh                                  # 仅编单 .so，默认 64 位，验 16 KiB 对齐与 2 导出符号
├── zygisk.map.txt
├── include/
│   └── zygisk.hpp                            # Zygisk API v4 (Unlicense)
├── third_party/                              # 合计 <3,000 行，零 LGPL
│   ├── lsplt/                                # ~600 行 (Apache-2.0)
│   └── xdl/                                  # ~2,302 行 (MIT)
├── src/
│   ├── module.cpp                            # Zygisk 生命周期 + 黑名单 + DLCLOSE + JNI Hook 注册
│   ├── companion.cpp                         # Root Companion + 策略/熔断/密钥热刷/事件聚合
│   ├── protocol.h                            # 精简为 4 个 IPC Op，定长响应头
│   ├── ipc_io.h
│   ├── config_parser.{h,cpp}                 # config.v1 解析（含 session_mac_key/gen）
│   ├── breaker.{h,cpp}                       # 崩溃熔断器（复用）
│   ├── ca_verifier.{h,cpp}                   # 自包含 SHA-256 + HMAC-SHA256 + ASN.1 + AxiomShadowExt
│   ├── dl_monitor.{h,cpp}                    # lsplt 驱动的 dlopen 增量监听
│   ├── native_hooks.{h,cpp}                  # Layer 1: BoringSSL/OpenSSL/MbedTLS/WolfSSL + 证书回放
│   ├── jni_conscrypt_hooks.{h,cpp}           # Layer 2: Conscrypt NativeCrypto JNI 回放
│   ├── java_provider_init.{h,cpp}            # Layer 3: InMemoryDex + AxiomProvider + ApplicationConfig
│   ├── static_tls_scanner.{h,cpp}            # Layer 4: 64 位通用静态 BoringSSL 扫描器 (ARM64 + x86_64)
│   └── inline_hook_64.{h,cpp}                # Layer 4: 64 位 dlopen 期安全 inline trampoline (~300 行)
├── java-helper/
│   ├── build_dex_header.sh
│   └── src/dev/axiomcap/unpin/
│       ├── NativeBridge.java                 # 仅 3 个 JNI 方法：evaluateLeaf / reportEvent / ensureAppConfigWrapped
│       ├── AxiomProvider.java                # SSLContext + AndroidCAStore (isKnownRoot=false)
│       ├── AxiomTrustManager.java            # X509TrustManager / X509ExtendedTrustManager 包装
│       └── AxiomHostnameVerifier.java        # 默认 HostnameVerifier 包装
└── tests/
    ├── ca_verifier_test.cpp                  # HMAC-SHA256 + AxiomShadowExt 编解码与篡改/重放负测
    ├── config_parser_test.cpp
    ├── breaker_test.cpp
    ├── static_tls_scanner_test.cpp           # ARM64 + x86_64 静态 BoringSSL 定位单测
    └── inline_hook_64_test.cpp               # ARM64 + x86_64 前导指令解码与 fail-closed 单测
```

### 8.2 分阶段实施里程碑（可直接按序执行）

每个里程碑独立可编译、独立有自动化单测闭环：

| 里程碑 | 核心交付内容 | 退出与验证标准 |
|---|---|---|
| **M3.1 代理协同与扩展协议** | `engine/upstream_cert.go` + `engine/certificate.go`（`AxiomShadowExt` + `HMAC-SHA256`）+ `engine/network.go` / `quic.go` / `model.go`；`zygisk/src/ca_verifier.cpp` 替换为自包含 SHA-256/HMAC-SHA256（删除 `micro-ecc`） | Go 侧 `go test ./...` 通过（含真实证书生成、上游探测 singleflight/超时/负缓存、mTLS 捕获、扩展非关键校验）；宿主机 CTest（ASan+UBSan）通过 `ca_verifier_test`（跨语言复用 Go 生成的真实带扩展 DER 夹具） |
| **M3.2 依赖替换与 Layer 1/4 原生重构** | 引入 `third_party/lsplt`；删除 `bhook`、`shadowhook`、`dobby`、`lsplant`、`dex_scanner`；实现 `dl_monitor.cpp`、`native_hooks.cpp`（含握手后证书回放 + MbedTLS/WolfSSL）、`static_tls_scanner.cpp`（ARM64 + x86_64）、`inline_hook_64.cpp`；默认 `axiom.zygisk32=false` | `zygisk/third_party/` 总行数 <3,000；宿主机 CTest（ASan+UBSan）通过 5 个 C++ 测试；`zygisk/build.sh` 成功产出 64 位 `arm64-v8a.so` 与 `x86_64.so` 且通过 16 KiB 对齐与 2 导出符号检查 |
| **M3.3 Layer 2/3（JNI 回放 + `AxiomProvider`）与协议精简** | 实现 `jni_conscrypt_hooks.cpp`、`java_provider_init.cpp`、`java-helper/` 4 个极简类；精简 `protocol.h`、`companion.cpp`、`module.cpp`（含 `OP_QUERY_LIVE` 密钥热刷新）；更新 `UnpinManager.kt`、`Store.kt`、`DebugCa.kt`、`unpin_ctl.sh`、`notices/` | `./gradlew :app:testDebugUnitTest :app:assembleDebug` 全部通过；APK 内不含 `liblsplant.so`；`notices/` 无残留废弃声明 |
| **M3.4 NetLab 真实 Pin 改造与模拟器仪器验证** | 改造 `netlab` 5 项真实 Pin 用例 + 本地确定性 HTTPS 测试源；编写并运行 `PlanAUnpinTest.kt`（Android 12 + Android 17 模拟器） | 全部 JVM/宿主/Android 12 & 17 仪器测试通过（含 OkHttp 真实 Pin、混淆/Interceptor、Cronet `isKnownRoot=false`、篡改 MAC 负测） |
| **M3.5 真机/Zygisk 端到端联调（如具备 Root 环境）** | 在 Magisk Zygisk / KernelSU + ZygiskNext 刷入 v3.0 ZIP，跑通 §7.3 四态验收矩阵 + 常见第三方 App（OkHttp 混淆、Cronet/WebView、Flutter ARM64） | 四态矩阵全部通过，停抓包免重启目标 App 即时恢复校验，卸载清理无残留 |

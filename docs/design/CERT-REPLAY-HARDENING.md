# Zygisk 证书重放机制隐蔽性加固设计

> 状态：设计修订稿（未实施，已对齐 `main` / V3 303 代码基线）
> 适用范围：`engine/`（Go MITM 引擎，运行于 `dev.axiomcap` 进程内）、`zygisk/`（Zygisk 模块 + Companion，当前 `kModuleVersionCode = 303`、`kIpcVersion = 2`、SHM 零 FD 通道）、`zygisk/java-helper/`（编译为内存字节数组 `kJavaHooksDex`）、`app/`（`UnpinManager`、`AxiomCapCa` 等）
> 关联文档：[SSL-PINNING-ZYGISK.md](SSL-PINNING-ZYGISK.md)、[SSL-PINNING-ZYGISK-V2.md](SSL-PINNING-ZYGISK-V2.md)

---

## 1. 背景与当前代码基线（V3 303）

### 1.1 现行实现（已落地能力）

AxiomCap 当前采用「代理 + Zygisk 双向协同」的证书重放架构（V3 303）：

1. **代理侧（`engine/`，始终通过 JNI 加载于 `dev.axiomcap` 普通 App 进程内，无论是 VPN 还是 Root TPROXY 模式）**：
   - `engine/upstream_cert.go`：`upstreamCertCache` 对每个 `(destAddr, sni)` 发起独立 TLS/QUIC probe 抓取上游证书链 + SCT + OCSP（正缓存 15 分钟，负缓存 30 秒）；
   - `engine/certificate.go`：将上述内容与 `HMAC-SHA256` 认证标签打包为非关键 X.509 扩展 `AxiomShadowExt`（OID `1.3.6.1.3.4158.1`，magic `AXSH`，含域名与 `IP/no-SNI` 的 `kShadowFlagIpTarget` 支持），签发 MITM 叶子证书并缓存于 `ca.leaves`（正常 24h，探测失败降级叶子 30s）；签发时经 `Bridge.signCertificate` → `AxiomCapCa.signDigest` 调用 Android Keystore 做 ECDSA 签名；
   - `engine/http.go`：已禁用 Go 默认 `User-Agent` 注入，HTTP/1.1 默认 `DisableKeepAlives: true`，HTTP/2 每下游连接建独立 `http.Transport`；`engine/http3.go` 基于 `quic-go v0.66.0` 已支持 `http3.Transport.Dial`。
2. **模块与 Companion（`zygisk/`）**：
   - **零 FD 共享内存通道**：`module.cpp` 在 `preAppSpecialize` 建立 `LivePolicyShm`（RO，memfd 名 `axiom_live`）与 `TelemetryShm`（RW，memfd 名 `axiom_telem`）后即关闭 `companion_fd`，不再常驻 `exemptFd` socket；
   - **Layer 1（Native PLT）**：`native_hooks.cpp` 已覆盖 `SSL_CTX_set_custom_verify` / `SSL_set_custom_verify`（**已实现先缓存上游链再调用应用 `orig_cb`，且 `ca_bound` 下以 `orig_cb` 返回值为准**）、`SSL_CTX_set_verify` / `SSL_set_verify`（含 `cb == NULL` 默认校验）、`SSL_CTX_set_cert_verify_callback`、`X509_verify_cert`、`SSL_get0_peer_certificates`、`SSL_get_peer_certificate` / `get1` / `get0`、`SSL_get_peer_cert_chain`、`SSL_get0_verified_chain`、`X509_STORE_CTX_get0_chain`、MbedTLS（含 `mbedtls_ssl_get_peer_cert` 回放）、WolfSSL（含 `wolfSSL_get_peer_certificate` 回放）以及 `dlclose` 清理；
   - **Layer 2（Conscrypt JNI）**：`jni_conscrypt_hooks.cpp` 既通过 Zygisk `hookJniNativeMethods` hook 系统 `com/android/org/conscrypt/NativeCrypto`，也实现了动态扫描内嵌 `org.conscrypt` / GMS `ProviderInstaller` 的 JNI 方法注册表；
   - **Layer 3（Java Provider & AppConfig）**：`java_provider_init.cpp` 通过 `InMemoryDexClassLoader` 内存加载 `kJavaHooksDex`，注册 Priority-1 `AxiomProvider`（`SSLContext`、`TrustManagerFactory`、`KeyStore.AndroidCAStore`），全局替换 `HttpsURLConnection.setDefaultHostnameVerifier(AxiomHostnameVerifier)`，并同步反射包装 `ApplicationConfig.mTrustManager`；
   - **Layer 4（64 位静态 BoringSSL）**：`static_tls_scanner.cpp` 仅定位并 fail-closed inline hook 内部函数 `ssl_crypto_x509_session_verify_cert_chain`（未定位 `SSL_CTX_set_custom_verify`）。

### 1.2 仍存在的可观测暴露面（本文处理范围）

| 编号 | 检测面 | V3 303 现状缺口 |
|---|---|---|
| D1 | 验证回调 / 自定义 TrustManager 看到 MITM 链或未被调用 | `AxiomTrustManager` 命中 HMAC 后直接 `return`（且 `X509TrustManagerExtensions` 3 参重载返回 MITM 链），不调用 `delegate`；Native 侧 `openssl_verify_cb_trampoline` 与 `cert_verify_cb_trampoline` 命中后直接 `return 1` 跳过原回调；`SSL_SESSION_get0_peer` 等 session getter 未覆盖；若默认吞掉真实上游链的拒绝还会暴露 **Canary Pin（故意配错 pin 探测放行）** |
| D2 | Provider / 类名 / HostnameVerifier / memfd 字符串暴露 | `Security.getProviders()[0]` 出现 `AxiomCapUnpin`；全局默认 `HostnameVerifier` 被替换为 `AxiomHostnameVerifier`；`dev.axiomcap.unpin.*` 与日志 tag 明文存在；`/proc/self/maps` 暴露 `/memfd:axiom_live (deleted)` 与 `/memfd:axiom_telem (deleted)` |
| D3 | 额外上游探测连接 | `engine/upstream_cert.go` 独立 probe 只做 TLS 握手立即断开、不发 HTTP，每 `(destAddr, sni)` 每 15 分钟一次（负缓存 30s） |
| D4 | 重放证书与实际转发连接不一致 | probe 证书为 15 分钟快照且 `ca.leaves` 缓存 24h，实际转发另拨连接；CDN / 多证书 / 轮换场景下两者可能不同 |
| D5 | 首连时序异常 | 冷缓存首连额外多一次上游 TLS 握手（最多 2.5s） |
| D6 | SCT / OCSP / 会话缓存一致性 | SCT/OCSP 来自独立 probe 连接；且 `conscrypt_replay_sct_list` / `ocsp` 在 `ssl_bundles` 未命中时无叶子回查，握手期 `TrustManagerImpl` 查 SCT/OCSP 可能读空 |
| D7 | 证书中的自定义 OID 扩展 | 任何绕过重放钩子直接读取 MITM 叶子的路径可见 OID `1.3.6.1.3.4158.1`、`AXSH` magic 及内嵌上游链 |
| D8 | 上游 TLS 指纹变化（服务端侧检测） | 代理用 Go `crypto/tls` 拨号，JA3/JA4 与 App 原始 ClientHello 不同 |

**明确不在本文范围内**（见 §2.3）：hook 痕迹 / `.text` 完整性 / `/proc/self/maps` 中的 `libaxiom_unpin.so` 等本地反注入检测；Go `crypto/tls`、Rust `rustls` 等私有 TLS 栈；去符号静态 BoringSSL 内部私有回调/getter。

---

## 2. 目标与非目标

### 2.1 目标

消除或显著降低 D1–D8 的被动与主动可检测性，同时**守住现有功能、性能与安全边界**：

1. **安全边界不倒退（抗 Canary Pin）**：重放链仅在「本机代理本会话签发并经 HMAC 验证」的前提下生效（停抓包/轮换即失效）；当存在真实上游链且处于 `ca_bound` 模式时，**默认以应用自己校验真实上游链的结果为准**（应用拒绝真实上游链时不得强行放行），仅在无上游链或 `permissive` 模式下回退旧 bypass。
2. **回调与出口全链路一致**：App 的 `X509TrustManager`、OpenSSL/BoringSSL verify 回调及所有证书/SCT/OCSP/Session 读取 API 拿到**同一份真实上游链**，且应用自己的校验回调真实执行。
3. **单连接模型与首连性能**：正常转发不再发起独立 probe 连接，证书/SCT/OCSP 来自实际承载请求的上游连接；同时避免 per-connection Keystore TEE 签名排队与 `su` fork，使首连延迟回到与直连同一量级。
4. **最小化进程内特征**：默认主路径（动态 Conscrypt）移除 Priority-1 自定义 `SSLContext`/`TMF` Provider，停止全局替换 `HostnameVerifier`，消毒类名、日志 tag 与 `memfd` 名称。
5. **上游 TLS 指纹镜像**：在安全扩展白名单前提下，用 uTLS 镜像 App 原始 ClientHello，并通过 `x/net/http2` 正确承载 HTTP/2。
6. **配置向后兼容与独立回滚**：不破坏未升级旧模块（303）对 `config.v1` 的解析；所有阶段独立开关、可单独回滚。

### 2.2 验收基线

- 现有 Go 单测（`cd engine && go test ./...`）与 Zygisk C++ 宿主机单测（`zygisk/tests`）全绿；
- 内置「检测探针 App」（§10）中 D1–D8（含 Canary Pin 负测、零外联回归、并发冷启动压测）达到本文约定标准；
- 关闭抓包或切到直连后，目标 App TLS 行为与未装模块一致。

### 2.3 非目标（明确不做）

- **N1 hook 痕迹类检测**：`/proc/self/maps` 中的模块 `.so` / 匿名跳板页、GOT/PLT 改写、JNI 函数表指针、inline hook 修改 `.text`；仅能在内核/挂载侧（如 SUSFS/Shamiko）缓解。
- **N2 私有 TLS 栈与静态去符号库内部回调**：Go `crypto/tls`、Rust `rustls`、无符号静态 BoringSSL（如 Flutter Dart 层自研 pinning）内部被内联的 getter / `custom_verify`。
- **N3 强 RASP 多信号综合风控**与 **N4 原始 TLS 握手密文前字节比对**（注意：即使完成设计 D 移除自定义 OID，N4 仍可通过 `Issuer: CN=AxiomCapCa` 识别 MITM 叶子）。
- **N5 ART 方法 inline hook**：不重新引入 LSPlant，也不尝试用 `inline_hook_64` 直接 patch ART Java 方法入口（详见 §5.3）。

---

## 3. 总体架构与分期对应关系

统一分期编号（全文 §3 / §9 / §11 / §14 严格一致）：

| 阶段 | 对应设计 | 解决检测面 | 核心内容 |
|---|---|---|---|
| **Phase 1** | 设计 A（Java + Conscrypt 一致性）+ 设计 B（轻量化消毒与去 Provider 化） | D1(Java/Canary)、D2、D6(SCT/OCSP) | `AxiomTrustManager` 喂上游链 & 默认 `fallback=0`、补齐 `X509TrustManagerExtensions` 返回值与 SCT/OCSP miss 回查；停止全局 `HostnameVerifier`、消毒日志/类名/`memfd`；动态 Conscrypt 下验证并启用 `minimal` 去 Priority-1 Provider 模式 |
| **Phase 2** | 设计 C（合并探测与转发）+ 设计 E（uTLS 指纹镜像）联动 | D3、D4、D5、D6、D8 | 在 `GetConfigForClient` 建立上游预连接（先确定上游 ALPN 再约束下游）、设计兼容 `*tls.Conn` 与 `*utls.UConn` 的双协议 RoundTripper（H2 走 `x/net/http2.Transport.NewClientConn`）、优化 `ca.leaves` 与 Keystore 私钥缓存、接入白名单 uTLS 镜像、支持 QUIC `http3.Transport.Dial` |
| **Phase 3** | 设计 A（Native OpenSSL 影子 ctx 与 Session getter） | D1(Native OpenSSL)、D6(Session) | `cert_verify_cb_trampoline` / `openssl_verify_cb_trampoline` 改为按 `store_ctx` 去重并由 `orig_x509_verify_cert(shadow)` 真实驱动原回调；新增 `SSL_SESSION` 映射与 `SSL_SESSION_get0_peer` 重放 |
| **Phase 4（可选）** | 设计 D（移除证书内 OID 扩展） | D7 | `engine/` 写 `dev.axiomcap` 私有目录 + Companion 搬运至按包名隔离的只读 `BundleShm`（零 `su` fork、零 `exemptFd` socket），待评估 ROI 后实施 |

目标态数据流：

```text
App ──ClientHello──▶ engine/ (dev.axiomcap 进程内)
                         │ 1. hello() 复用 TeeReader + 跨 Record 重组，提取原始 ClientHello 规格
                         │ 2. GetConfigForClient 回调：
                         │    a. 按白名单 uTLS 镜像拨号上游（或直连/代理/QUIC），校验上游策略对齐配置
                         │    b. 从同一连接提取 upstreamBundle (chain/SCT/OCSP) + 真实 negotiatedALPN
                         │    c. 按 (dest, sni, bundleHash) 复用或签发 MITM 叶子（减少 Keystore TEE 签名）
                         │    d. 动态返回收窄 NextProtos 后的下游 *tls.Config，并将预连接写入 per-flow 槽位
                         ▼
App ◀──ServerHello+Cert──│
                         │ 3. 下游握手完成后：
                         │    - 上游 ALPN=h2       → x/net/http2.Transport.NewClientConn(uconn)
                         │    - 上游 ALPN=http/1.1 → http.Transport(H1-only, DialTLSContext 消费槽位)
                         │    - QUIC/H3            → http3.Transport.Dial 消费 per-conn 槽位
                         ▼
目标进程 (Zygisk 模块, 零 FD SHM):
  - Native BoringSSL / OpenSSL verify 回调 → 先缓存上游链，再用真实上游链驱动原回调
  - 动态 Conscrypt 主路径 → 直接收到上游链，无需 Priority-1 SSLContext/TMF Provider
  - Java AxiomTrustManager (AppConfig / full 降级) → 喂上游链给 delegate，默认不吞掉真实链拒绝
  - 所有 getter (Conscrypt JNI / OpenSSL / BoringSSL / Session / MbedTLS / WolfSSL) → 同源上游链
```

---

## 4. 设计 A：验证回调与 TrustManager 输入重放

### 4.1 核心原则与安全语义（防 Canary Pin）

把「验证通过后直接吞掉」改为「**在验证边界提供经本会话 HMAC 认证的真实上游链，让应用自己的校验逻辑完整跑一遍，并尊重其对真实上游链的判定**」：

1. **有合法上游链（`!bundle.upstream_certs.empty()`）**：
   - 将上游链喂给应用回调 / `delegate` 执行；
   - `delegate` / 回调通过 → 放行；
   - `delegate` / 回调拒绝 → **`ca_bound` 模式下默认直接抛出/返回拒绝**（`replay_delegate_fallback=0`），与当前 `native_hooks_logic.h` 中 BoringSSL `custom_verify` 的严格策略保持一致。仅当开启 `permissive` 模式或显式配置 `replay_delegate_fallback=1`（排障用）时才覆盖放行并记录 `kReplayDelegateRejected`。
   - **安全与隐蔽性理由**：若真实上游链被应用拒绝，说明直连环境下应用本就会拒绝该连接。若默认强行放行，不仅破坏 `ca_bound` 安全承诺，更会让反检测代码通过发送一条**故意配错 SPKI Pin 的探针请求（Canary Pin）**立即识破 Unpin Hook。
2. **无上游链（离线 Local Mock / 上游失败降级叶子）**：
   - 无法喂真实链；按既有规则处理（`ca_bound` 下正常校验通过或依现有 `isAxiomVerified` 策略处理；`permissive` 下放行）。

### 4.2 Java 侧（`AxiomTrustManager` 与 `X509TrustManagerExtensions`）

改造 [AxiomTrustManager.java](../../zygisk/java-helper/src/dev/axiomcap/unpin/AxiomTrustManager.java) 的全部 4 个 `checkServerTrusted` 入口：
- `checkServerTrusted(X509Certificate[] chain, String authType)`
- `checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)`
- `checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)`
- `Extended.checkServerTrusted(X509Certificate[] chain, String authType, String host)`（`List<X509Certificate>` 返回值，供 `android.net.http.X509TrustManagerExtensions` / OkHttp `AndroidCertificateChainCleaner` / Cronet / WebView 使用）

执行流程：

```java
// 伪代码（四重载共享核心 helper）
X509Certificate[] upstream = ReplayChain.forLeaf(chain, host); // 经 NativeBridge.nativeReplayChain 验 HMAC 并还原
if (upstream == null) {
    // 降级：无上游链（离线/非本机证书）
    if (isAxiomVerified(chain, host)) return Arrays.asList(chain);
    return invokeDelegate(chain, authType, extra);
}
if (isReenteringSameLeaf(chain[0])) {
    return invokeDelegate(chain, authType, extra);
}
pushActiveLeaf(chain[0]);
try {
    List<X509Certificate> cleaned = invokeDelegate(upstream, authType, extra);
    NativeBridge.nativeReportEvent(EVENT_JAVA_BYPASS, DETAIL_REPLAY_DELEGATE_OK);
    return (cleaned != null && !cleaned.isEmpty()) ? cleaned : Arrays.asList(upstream);
} catch (CertificateException e) {
    if (shouldFallbackOnDelegateReject(chain, host)) {
        // 仅 permissive 或显式 replay_delegate_fallback=1 时触发
        NativeBridge.nativeReportEvent(EVENT_REPLAY_DELEGATE_REJECTED, ...);
        return Arrays.asList(upstream); // 严禁返回 MITM chain！
    }
    throw e;
} finally {
    popActiveLeaf();
}
```

关键细节：

1. **`X509TrustManagerExtensions` 返回值不得泄漏 MITM 链**：存在上游链时，无论 `delegate` 正常返回还是 fallback 放行，3 参数方法返回的 `List<X509Certificate>` 必须是 **`delegate` 清洗后的 `upstream` 链（或 `Arrays.asList(upstream)`）**，绝不能沿用现行 `return Arrays.asList(chain)` 把 MITM 链交给上层 `CertificateChainCleaner` / Cronet（仅当 `upstream == null` 无上游链的离线 Mock / 降级路径下，才按上述伪代码返回 `Arrays.asList(chain)` 以免破坏上层非空链契约）。
2. **握手期 SCT / OCSP 一致性（解决 `TrustManagerImpl` CT 校验脱节）**：
   - 当 `delegate`（如 Android `TrustManagerImpl`）收到 `upstream` 后，内部会经 `socket.getHandshakeSession()` 调用 Conscrypt JNI `SSL_get_signed_cert_timestamp_list` / `SSL_get_ocsp_response` 做 Certificate Transparency / OCSP 校验；
   - 现行 `jni_conscrypt_hooks.cpp` 的 `conscrypt_replay_sct_list` / `conscrypt_replay_ocsp_response` 仅查 `lookup_shadow_bundle_for_ssl(ssl)`，未命中时直接返回空！若此前未经过 Layer 1 PLT 钩子，`ssl_bundles` 为空，导致 `delegate` 拿到真实上游链却读不到 SCT 而校验失败；
   - **修复**：`conscrypt_replay_sct_list` / `conscrypt_replay_ocsp_response` 在 `lookup_shadow_bundle_for_ssl` 未命中时，主动通过原函数 `orig_get0_peer_certs(env, clazz, ssl_addr, native_ssl)` 取出 `orig_chain[0]` 现场验证并填充 `ssl_bundles` 后再返回 SCT/OCSP（或若原生 `SSL*` 可直接取得则在 `nativeReplayChain` 同时补填缓存）。
3. **精细化防重入保护**：
   - 不使用全局粗粒度布尔 `ThreadLocal`（避免 `delegate` 内部同步发起 OCSP/CRL 等嵌套 HTTPS 请求时误跳过重放）；
   - 改为 `ThreadLocal<IdentityHashMap / Deque<X509Certificate>>` 记录当前正在校验的 `chain[0]` 对象身份：仅当内层嵌套的 `AxiomTrustManager` 再次遇到同一上游链对象（或其已替换产物）时直接透传给内层 `delegate`，既防死循环又避免内层对真实上游链误报 `kCaMismatchReject`。
4. **Java 侧证书对象缓存**：`NativeBridge` 新增 `byte[][] nativeReplayChain(byte[] leafDer, String host)`（返回经 HMAC 验证的 `upstream_certs` DER 数组，失败返回 `null`）；Java 侧按 `SHA-256(leafDer)` 做 64 项有界 LRU 缓存 `X509Certificate[]`，按上游原始顺序 `[leaf, intermediate..., root?]` 传入。

### 4.3 Native 侧验证回调

#### 4.3.1 BoringSSL `SSL_CTX_set_custom_verify` / `SSL_set_custom_verify`（现状已就绪，保持不倒退）

- `native_hooks.cpp`（L945–L990）与 `native_hooks_logic.h`（L58–L92）**已经实现**：先验 HMAC 并将上游链写入 `ssl_bundles`，再调用 `orig_cb(ssl, out_alert)`，严格透传 `ssl_verify_retry`，`ca_bound` 下以 `orig_cb` 返回值为准，仅 `permissive` 覆盖失败。
- 本设计**保留该严格逻辑**，仅在 `replay_delegate_fallback=1` 显式排障开启时允许覆盖拒绝，并验证 `orig_cb` 内部调 `SSL_get0_peer_certificates` / `SSL_get0_peer_scts` 等全部返回同一份上游链。

#### 4.3.2 OpenSSL `SSL_CTX_set_verify` / `SSL_set_verify` 与 `SSL_CTX_set_cert_verify_callback`（Phase 3）

两类回调在现行 `native_hooks.cpp` 中命中后直接 `return 1` 跳过应用回调，需要改为使用影子 `X509_STORE_CTX` 真实执行原回调。**必须规避三个经典 OpenSSL 陷阱**：

1. **禁止手动伪造 depth 回调循环**：OpenSSL 1.1/3.x 与 BoringSSL 并未普遍导出 `X509_STORE_CTX_set_current_cert` / `X509_STORE_CTX_set_error_depth`。正确做法是：
   - 用 `xdl` 解析辅助函数（**注意：这些函数是供我们构造 shadow 调用的，绝不能加入 PLT hook 目标表**！）：`X509_STORE_CTX_new`、`X509_STORE_CTX_free`、`X509_STORE_CTX_init`、`X509_STORE_CTX_set_verify_cb`、`X509_STORE_CTX_get0_store`、`X509_STORE_CTX_get0_param`、`X509_STORE_CTX_get_error`、`X509_STORE_CTX_set_error`、`X509_STORE_CTX_set_ex_data`、`X509_VERIFY_PARAM_inherit`、`sk_new_null`/`sk_push`/`sk_pop_free`/`d2i_X509`/`X509_free`；
   - 由上游链 DER 构造 `up_leaf`（`X509*`）与 `up_untrusted`（`STACK_OF(X509)*`，含中间证书）；
   - 创建 `shadow = X509_STORE_CTX_new()`，用原 `store = X509_STORE_CTX_get0_store(orig_ctx)` 执行 `X509_STORE_CTX_init(shadow, store, up_leaf, up_untrusted)`；
   - 若 `X509_STORE_CTX_get0_param` 与 `X509_VERIFY_PARAM_inherit` 可用，继承原校验参数（含主机名、用途、标志）；
   - 将原 `SSL*` 写入 `shadow` 的 `SSL_get_ex_data_X509_STORE_CTX_idx()` 槽位，使回调内通过 `SSL*` 读证书/SNI 同样命中重放；
   - **对于 `SSL_CTX_set_verify` / `SSL_set_verify`**：若存在 `orig_cb`，执行 `X509_STORE_CTX_set_verify_cb(shadow, orig_cb)`，然后调用一次**原始** `orig_x509_verify_cert(shadow)`（绝不调 `proxy_X509_verify_cert`，防止死递归）——由 OpenSSL 自身按完整链、逐层 depth、正确的 `current_cert`/`error_depth`/`preverify_ok` 驱动 `orig_cb`！
   - **对于 `SSL_CTX_set_cert_verify_callback`**：直接调用 `orig_entry.cb(shadow, orig_entry.arg)`（典型如 Conscrypt `cert_verify_callback`、Boost.Asio、gRPC C++、libcurl 自定义校验）。
2. **按 `store_ctx` 去重，防止 depth 回调风暴**：
   - `openssl_verify_cb_trampoline(preverify_ok, orig_ctx)` 会被 OpenSSL 在同一 `orig_ctx` 上按链深度多次调用（3 级链调用 3 次）。若每次回调都新建 `shadow` 跑 `orig_x509_verify_cert(shadow)`，会导致 `orig_cb` 被重复执行 N² 次！
   - **修复**：在线程局部或有界表中记录 `(orig_ctx -> {done, shadow_ok, shadow_err})`：同一 `orig_ctx` 仅在首次进入时跑一次完整 `shadow` 校验并缓存结果，后续同 `orig_ctx` 的 depth 回调直接返回缓存结果（或在单 `.so` 未内联 `X509_verify_cert` 时优先直接在 `proxy_X509_verify_cert` 单次入口接管，并用重入守卫避免 `openssl_verify_cb_trampoline` 重复执行）。
3. **写回错误码与降级约束**：
   - 将 `shadow` 的最终结果与 `X509_STORE_CTX_get_error(shadow)` 写回 `orig_ctx`（成功写 `X509_V_OK`，失败保持 `shadow` 错误码）；若处于 `ca_bound` 且 `orig_cb` 拒绝真实上游链，按 §4.1 原则返回失败；
   - **已知局限（OpenSSL 自定义 `ex_data`）**：OpenSSL 没有公开 API 可遍历复制所有 `CRYPTO_EX_DATA` 槽位，因此只能显式复制 `SSL` 槽位。若缺失上述任意关键符号或 `shadow` 初始化失败，则整条路径回退旧 bypass（绝不给回调传递半真半假状态），并上报事件；对于少数依赖私有自定义 `X509_STORE_CTX` `ex_data` 的应用回调，作为文档化残余限制（必要时可通过配置回退）。

#### 4.3.3 MbedTLS / WolfSSL（现状已覆盖 getter）

- `native_hooks.cpp` 已实现 `mbedtls_ssl_get_peer_cert`（构造并缓存上游 `mbedtls_x509_crt` 链）与 `wolfSSL_get_peer_certificate`（`d2i` 返回上游叶子），本设计只需在测试中纳入一致性校验；
- 对 WolfSSL `wolfssl_verify_cb_trampoline` 的回调透传评估成本后作为低优先级项，保持现有稳定性优先。

#### 4.3.4 静态 BoringSSL（`static_tls_scanner.cpp`）

- 现状仅定位并 inline hook `ssl_crypto_x509_session_verify_cert_chain`（1 个函数），并未定位 `SSL_CTX_set_custom_verify`。
- 去符号静态库中 `SSL_get0_peer_certificates`、`SSL_CTX_set_custom_verify` 通常体积小、无唯一字符串交叉引用且常被 LTO 内联，难以可靠扫描与 16 字节 inline hook。因此**静态 BoringSSL 内部私有回调/getter 明确列为 N2 残余边界**，不强行扩展不稳定扫描器；内嵌 `org.conscrypt` / GMS Conscrypt 继续由现行 `jni_conscrypt_hooks.cpp` 的 JNI 方法表扫描覆盖。

### 4.4 证书读取 / 验证 API 一致性矩阵

目标：对同一 `SSL*` / `SSLSession`，所有出口返回**逐字节一致**的真实上游链与同源 SCT/OCSP：

| 层 | API | V3 303 现状 | 改造动作 |
|---|---|---|---|
| Conscrypt JNI | `SSL_get0_peer_certificates` | 已重放（含叶子回查） | 保持 |
| Conscrypt JNI | `SSL_get_signed_cert_timestamp_list` / `SSL_get_ocsp_response` | 仅查 `ssl_bundles`，miss 返回原值 | **Phase 1**：miss 时从 `orig_get0_peer_certs[0]` 回查并填充缓存，确保握手期 `TrustManagerImpl` 可读到 SCT/OCSP |
| BoringSSL/OpenSSL | `SSL_get0_peer_certificates` / `SSL_get_peer_certificate` / `get1` / `get0` / `SSL_get_peer_cert_chain` / `SSL_get0_verified_chain` / `X509_STORE_CTX_get0_chain` | 均已重放 | 保持；补 `SSL_get0_peer_scts`（若目标库导出） |
| OpenSSL/BoringSSL Session | `SSL_get_session` / `SSL_get1_session` → `SSL_SESSION_get0_peer` / `SSL_SESSION_get0_peer_certificates` / `SSL_SESSION_free` | 未覆盖 | **Phase 3**：PLT hook `SSL_get_session`/`get1_session` 建立 `session* -> bundle` 映射，`SSL_SESSION_free` 清理，在 `SSL_SESSION_get0_peer*` 返回上游证书（**严禁原地改写 `SSL_SESSION` 内部结构体或破坏 `i2d_SSL_SESSION`**） |
| OpenSSL Verify | `SSL_CTX_set_verify` / `SSL_set_verify` / `SSL_CTX_set_cert_verify_callback` | 命中即跳过原回调 | **Phase 3**：`shadow` ctx + `orig_x509_verify_cert(shadow)` / `orig_cb(shadow, arg)` + 按 `store_ctx` 去重 |
| BoringSSL Verify | `SSL_CTX_set_custom_verify` / `SSL_set_custom_verify` | 已先缓存再调 `orig_cb` | 保持严格 `ca_bound`，补充一致性测试 |
| Java | `AxiomTrustManager` 四重载 & `X509TrustManagerExtensions` | 跳过 delegate、3 参返回 MITM 链 | **Phase 1**：喂上游链、返回 cleaned `upstream`、默认 `fallback=0` |
| Java | `HttpsURLConnection.getDefaultHostnameVerifier()` | 被全局替换为 `AxiomHostnameVerifier` | **Phase 1**：停止全局替换 |
| MbedTLS / WolfSSL | `mbedtls_ssl_get_peer_cert`、`wolfSSL_get_peer_certificate` | 已重放 | 保持并纳入一致性测试 |

---

## 5. 设计 B：去除可观测的 Provider / 类名 / 字符串 / memfd 特征

### 5.1 目标检测项

```java
Security.getProviders()                                         // 不应出现 AxiomCapUnpin（且不破坏 AndroidNSSP/AndroidOpenSSL 顺位与服务）
SSLContext.getDefault().getProvider().getName()                 // 应为原版 AndroidOpenSSL
TrustManagerFactory.getInstance("PKIX").getTrustManagers()[0]   // 应为原版 RootTrustManager / TrustManagerImpl
HttpsURLConnection.getDefaultHostnameVerifier()                 // 应为系统默认实现
/proc/self/maps                                                 // 不应出现 /memfd:axiom_live 或 /memfd:axiom_telem
已加载类名 / Logcat / 注入 DEX 字符串                           // 不应出现 dev.axiomcap / AxiomCap / AxiomProvider 等特征串
```

### 5.2 为什么不能“同名替换 `AndroidOpenSSL`”与“用 `inline_hook_64` 做 ART Hook”

修订前草案曾提出「短期 `removeProvider("AndroidOpenSSL")` 同名替换 + 长期基于 `inline_hook_64` 做 ART 方法 hook」，经对照 Android JCA 与 ART 机制，**两条路径均不可行**：

1. **不能同名替换 `AndroidOpenSSL`**：
   - Android 7+ 上排第 1 的是 **`AndroidNSSP`**（提供 `TrustManagerFactory.PKIX`），`AndroidOpenSSL` 排第 2；而 **`KeyStore.AndroidCAStore` 属于独立 Provider `"AndroidCAStore"`**，不在 `AndroidOpenSSL` 中。
   - 若原地替换 `AndroidOpenSSL`：一方面 `TrustManagerFactory.getInstance("PKIX")` 会被第 1 位的 `AndroidNSSP` 截走而失效；另一方面 `AndroidOpenSSL` 承载 60+ 种 JCA 算法（`Cipher`、`MessageDigest`、`Mac`、`Signature` 等），且 OkHttp/Conscrypt 内部会做 `Conscrypt.isConscrypt(provider)` / `instanceof OpenSSLProvider` 检查，替换极易引起应用加解密崩溃或异常降级。
2. **不能用 `inline_hook_64` 直接 hook ART Java 方法**：
   - `SSLContext.init` 等是 ART 托管方法（`ArtMethod`），运行在解释器（所有未编译方法共享全局 `art_quick_to_interpreter_bridge`）/ JIT / `boot.oat`（可能已被调用方内联）三态之间，且遵循 ART Quick ABI 而非 AAPCS64；无法靠原生指令 trampoline 安全替换入口点。这正是 V3 移除 5.8 万行 `lsplant` 的根本原因。

### 5.3 修正方案：Native Conscrypt 前置重放 + 零 Priority-1 Provider + 全面字符串消毒

#### 5.3.1 核心路径去 Priority-1 Provider（`java_provider_mode=auto|minimal|full`，默认 `auto`）

利用 Android 10–17 上系统 Conscrypt 的真实调用链：**无需 ART hook 即可在主流设备上彻底移除 Priority-1 `SSLContext`/`TrustManagerFactory` Provider**：

1. **原理**：
   - Android 系统 Conscrypt 的 `/apex/com.android.conscrypt/lib64/libjavacrypto.so` 动态链接 `libssl.so`（`plt_hook.cpp` 已覆盖 `/apex/` 下的 `libjavacrypto.so`）；
   - 当 Layer 1 的 `custom_verify_trampoline`（已就绪）与 `cert_verify_cb_trampoline`（Phase 3 放行调用原回调）配合 `SSL_get0_peer_certificates` / `X509_STORE_CTX_get0_chain` 回放真实上游链时，Conscrypt 原生侧在回调 Java `verifyCertificateChain` **之前**拿到的就已经是真实上游链；
   - 因此，App 无论是使用默认 `SSLContext`、自定义 `X509TrustManager`、还是显式指定 `"AndroidOpenSSL"`/`"Conscrypt"` Provider，其 `X509TrustManager.checkServerTrusted` **天然直接收到真实上游链**，不再需要 Priority-1 `AxiomProvider` 劫持 `SSLContext` 和 `TrustManagerFactory`！
2. **运行时自动探测（`auto` 模式）**：
   - `postAppSpecialize` 中执行完 `apply_native_tls_plt_hooks()` 后，检查 `libjavacrypto.so` 的 PLT 表是否成功 patch 到 `SSL_CTX_set_custom_verify` / `SSL_CTX_set_cert_verify_callback` 与 `SSL_get0_peer_certificates`：
     - **命中（主流 Android 10–17 设备）→ 启用 `minimal` 模式**：
       - **不安装** Priority-1 的 `SSLContext` / `TrustManagerFactory` Provider；`Security.getProviders()` 中 `AndroidNSSP`（#1）与 `AndroidOpenSSL`（#2）完全原封不动；
       - 保留无 Provider 的 JNI 反射包装 `ApplicationConfig.mTrustManager`（供 Cronet/WebView `<pin-set>`，包装内按 §4.2 喂上游链）；
       - 针对 Cronet/WebView 的 `X509Util.isKnownRoot` 陷阱：仅对单服务的 **`KeyStore.AndroidCAStore`** Provider 评估原地代理（`AndroidCAStore` 仅提供 1 个 `KeyStore` 服务，不涉及 `AndroidNSSP`/`AndroidOpenSSL` 与 60+ 加密算法，且仅当 `ca_sha256` 非空且进程加载了 Cronet/WebView 或配置开启时启用；并静默保存原 `AndroidCAStore` Provider 实例作为 delegate）。
     - **未命中（极少数 ROM 静态链接 `libjavacrypto.so`）或用户显式配置 `full`（针对 `BCJSSE` / 静态打包 `org.conscrypt` 自定义 TM）→ 自动回退 `full` 消毒模式**：安装经过名称消毒的 Provider，并记录降级事件。
   - **时序说明**：Phase 1 先完成 Java `AxiomTrustManager` 输入重放与字符串/memfd 消毒；在 Phase 3 补齐 `cert_verify_cb_trampoline` 后（或实机确认 Android 10–17 `libjavacrypto.so` 全部走 `SSL_CTX_set_custom_verify` 后）立即把默认模式切为 `auto`（`minimal` 优先）。

#### 5.3.2 停止全局替换 `HostnameVerifier`（Phase 1）

- 移除 `AxiomProvider.java` 中的 `ensureDefaultHostnameVerifierWrapped()`，不再调用 `HttpsURLConnection.setDefaultHostnameVerifier(...)`；
- 重放链本身携带真实上游 SAN，正常域名与 Conscrypt 路径主机构验天然通过；MITM 叶子本身亦已复制目标域名/上游 SAN（含 `IP/no-SNI` 的 `copyUpstreamSANs`），不再需要全局篡改 `HostnameVerifier`。

#### 5.3.3 全面类名 / 字符串 / memfd 名称消毒（Phase 1）

1. **`memfd` 名称消毒**（[module.cpp](../../zygisk/src/module.cpp#L102-L103)）：
   - 将 `create_memfd_page("axiom_live")`、`create_memfd_page("axiom_telem")` 改为中性系统风格或随机短名（如 `"jit-cache"` 易混淆，建议随机无语义短名如 `"m0"`/`"m1"` 或空串 `""`，实测确认 Android 内核允许空串/短名，使 `/proc/self/maps` 不再出现 `/memfd:axiom_*`）。
2. **Helper DEX 类名与方法名构建期混淆**（[build_dex_header.sh](../../zygisk/java-helper/build_dex_header.sh) & [java_provider_init.cpp](../../zygisk/src/java_provider_init.cpp#L355-L357)）：
   - 当前 Helper DEX 是直接编译并嵌入 `kJavaHooksDex` 字节数组（内存加载，无外部文件资产）；
   - 构建脚本通过 R8/构建期重命名去除 `dev.axiomcap.unpin.*`、`AxiomProvider`、`AxiomTrustManager`、`NativeBridge` 等字面量，并自动生成对应 C++ 名称常量头文件供 `java_provider_init.cpp` 引用；
   - **诚实残余**：通过 `InMemoryDexClassLoader` 加载的包装类（`ApplicationConfig.mTrustManager` 包装类、或 `full` 模式下的 Provider 类），若被主动检查 `obj.getClass().getClassLoader()` 会发现不是 boot `ClassLoader`（`null`）；但在 `minimal` 模式下，`SSLContext`/`TMF`/`HostnameVerifier` 均无包装类，只有 Cronet/WebView 的 `ApplicationConfig.mTrustManager` 路径存在该残余。
3. **Native 日志与字符串池消毒**：
   - 中性化 `LOG_TAG` / `JC_TAG` / `JP_TAG` / `ST_TAG` / `PLT_TAG`，Release 构建默认关闭 `LOGI`/`LOGW`（仅保留错误码走 `TelemetryShm`），清除 `.rodata` 中的 `"AxiomCap"`、`"AxiomUnpin"` 等标识串。

---

## 6. 设计 C：合并上游探测与转发（单连接模型，与设计 E 联动）

### 6.1 核心修正：预连接放在 `GetConfigForClient`，而非 `GetCertificate`

Go `crypto/tls` 服务端握手顺序为：`GetConfigForClient` → 协商 ALPN（基于返回的 `Config.NextProtos`）→ `GetCertificate`。

若按初稿在 `GetCertificate` 阶段拨号上游，此时下游 ALPN 已经按静态 `[]string{"h2", "http/1.1"}` 决定完毕，一旦上游只支持 `http/1.1`（或反之）就会引发上下游 ALPN 错配。**因此必须改为在 `GetConfigForClient` 内完成预连接与签发**：

1. 入口处已由 `hello()`（[network.go](../../engine/network.go#L68-L77)）拿到原始 ClientHello 字节（含 SNI、ALPN、完整扩展列表）；
2. `tls.Server` 的 `GetConfigForClient(h)` 回调执行：
   - 按流配置（直连 / 上游 HTTP Proxy CONNECT / `noSNIIP`）调用 `dialUpstreamTLS(ctx, plan)`（若开启 `upstream_mirror` 则走 §8 uTLS 镜像握手，否则标准 `crypto/tls`）；
   - 提取 `upstreamBundle`（`PeerCertificates`、`SignedCertificateTimestamps`、`OCSPResponse`）与上游实际协商结果 `upALPN`（`"h2"` 或 `"http/1.1"` 或 `""`）；
   - 依据 `bundle` 获取或签发 MITM 叶子证书（见 §6.3 缓存策略）；
   - 将 `{conn, isUTLS, upALPN, bundle, target, proxy, createdAt}` 放入本流专属 `upstreamPreconnect` 槽位（带空闲回收定时器 `preconnect_idle_ms`）；
   - 返回克隆的下游 `*tls.Config`：`Certificates: []tls.Certificate{*leaf}`、`NextProtos` 动态收窄为与 `upALPN` 及客户端 offer 兼容的协议（例如上游协商 `"h2"` 且客户端 offer `"h2"` → `[]string{"h2"}`；上游协商 `"http/1.1"` 或空 → `[]string{"http/1.1"}`）、`SessionTicketsDisabled: ca.hasShadowMac()`。

### 6.2 与设计 E（uTLS）联动的双协议转发抽象

> **关键 Go 约束**：Go 标准库 `net/http.Transport` 拿到 `DialTLSContext` 返回的 `net.Conn` 后，通过类型断言 `(*crypto/tls.Conn)` 读取 ALPN 决定是否走 HTTP/2。**`*utls.UConn` 不是 `*crypto/tls.Conn`**，直接塞进 `http.Transport.DialTLSContext` 会导致所有上游协商 `h2` 的连接被误当 HTTP/1.1 发送而 100% 失败！

因此，设计 C 的 `preconnect` 抽象从 Phase 2 第一天起就按上游协议与连接类型分流，避免后续接入 uTLS 返工：

1. **上游已协商 `h2`（无论 `*tls.Conn` 还是 `*utls.UConn`）**：
   - 使用 `golang.org/x/net/http2.Transport`（`engine/go.mod` 已依赖）对预连接直接调用 `h2Tr.NewClientConn(preconn)`，包装为一个 `singlePreconnectRoundTripper`：
     - 首次及后续并发流直接复用该 `*http2.ClientConn`（**同时彻底根治多流首包并发触发多次 `DialTLSContext` 的竞态**！）；
     - 仅当该 `ClientConn` 不可用（`CanTakeNewRequest() == false` 或已关闭）时，才回退调用新拨号（同样经 `dialUpstreamTLS` + `NewClientConn`，并记录 `preconnect_miss` 计数）；
     - 下游连接结束时 `defer` 关闭该 `ClientConn` 及 fallback 池。
2. **上游已协商 `http/1.1`（或空 ALPN）**：
   - 构造**仅启用 HTTP/1.1** 的 `http.Transport`（`protos.SetHTTP1(true); protos.SetHTTP2(false)`），`DialTLSContext` 一次性原子消费槽位返回预连接（标准 `http.Transport` 在纯 H1 模式下接受任意 `net.Conn`，兼容 `*utls.UConn`）；
   - 重放模式下放开上游 `DisableKeepAlives: false`，使同一条下游 HTTP/1.1 连接上的多条请求复用同一上游连接；
   - **修复泄漏**：在 `network.go` 的 HTTP/1.1 `serve` 退出路径补齐 `defer tr.CloseIdleConnections()`（对齐现有 `serveH2`），同时在 `preconnect` 槽位被 `DialTLSContext` 消费后移交关闭所有权（避免 101 WebSocket 升级 `tunnelUpgrade` 后被槽位定时器误关）。
3. **QUIC / HTTP/3（`engine/quic.go` & `engine/http3.go`）**：
   - `quic-go v0.66.0` 的 `http3.Transport` **已原生支持 `tr.Dial`**（`http3.go:55-58`）；
   - 注意 `inspectQUIC` 中单个 UDP 4-tuple 上可能 `Accept` 多条并发 `quic.Conn`（`quic.go:195-217`），因此预连接必须以**按单条下游握手配对的队列/映射**存储（不可用单值槽位互相覆盖），在 `serveHTTP3` 的 `tr.Dial` 中消费对应 `*quic.Conn`；若上游 H3 拨号失败再按现行逻辑降级并计数。

### 6.3 `ca.leaves` 缓存与 Android Keystore TEE 签名优化（避免 D5 回退）

现状 [certificate.go](../../engine/certificate.go#L236-L243) 缓存叶子 24h，且每次新签叶子都会通过 [AxiomCapCa.kt](../../app/src/main/java/dev/axiomcap/AxiomCapCa.kt#L252-L265) 执行完整的 `AndroidKeyStore.load` + `getKey` + KeyMint/TEE `NONEwithECDSA` 签名。若每条新连接无条件重签叶子，冷启动并发 30 条 TLS 连接将在 TEE HAL 串行排队，反而击穿 D5！

**修正方案**：
1. **按上游内容指纹复用已签叶子**：
   - 在 `GetConfigForClient` 完成上游预连接拿到 `bundle` 后，计算 `bundleHash = SHA256(chain_ders || sct || ocsp)`；
   - `ca.leaves` 的 key 改为 `(proxy, destAddr, target, macGen, bundleHash)`：
     - 若上游返回的证书链/SCT/OCSP 与缓存一致（99% 场景），**直接复用已签 MITM 叶子（0 次 Keystore 签名，0 次 ECDSA keygen），但依然复用当次新建立的上游预连接**——同时满足 D3（无探测连接）、D4（证书与本连接 100% 一致）、D5（零额外签名开销）！
     - 若 CDN 轮换了证书/SCT/OCSP，则 `bundleHash` 变化，自动重签一张匹配当次连接的新叶子并更新缓存。
2. **缓存 `AxiomCapCa` 的 `PrivateKey` 句柄**：
   - 在 `AxiomCapCa.kt` 中按 `publicKeyHash` 缓存已取出的 `PrivateKey` 引用（CA 轮换时失效），避免每次签名重复执行 `KeyStore.getInstance("AndroidKeyStore").load(null)` 与 `getKey()` Binder IPC。

### 6.4 上游校验策略与“零上游外联”边界

1. **私有 CA / 自签上游不倒退**：
   - 正常域名上游仍用 `e.originRoots` 校验（保护实际转发不降级）；
   - 若 `e.originRoots` 校验失败但上游实际发回了证书（例如内网私有 CA / 自签测试服务端），**在 `VerifyConnection` 回调里仍先捕获 `bundle`** 供降级或诊断；同时对 `isIPTarget` / `noSNIIP` 严格沿用 `http.go:124-131` 的 `InsecureSkipVerify: true` 语义，保证 IP 直连行为一致。
2. **`block` / 本地 Mock / 请求断点暂停与预连接的边界**：
   - 域名级 `block` 规则在 `network.go:244`（TLS 握手前）已拦截，不会触发预连接；
   - **路径级 `block` / 本地 `provider` Mock / 弱网断连 / 请求断点 `abort` / 脚本改写 Host** 发生在 TLS 握手之后（`http.go:367-535`）。若在 `GetConfigForClient` 阶段已提前拨通上游，就会产生一次“只握手不发 HTTP 请求”的空连接（或断点暂停超 10s 后预连接被回收重拨）：
     - **缓解策略**：在 `GetConfigForClient` 前检查当前配置：若该 `flow.Host` 命中已启用的「本地 Responder / Mock 规则或脚本」，**跳过预连接**（回退到原有延迟按需拨号 + 缓存叶子，确保本地 Mock 100% 零上游外联）；
     - 将默认 `preconnect_idle_ms` 设为 `30000`（30s），且当该连接上有请求进入手动断点 `pause()` 时暂停预连接空闲回收计时，防止断点放行后重拨。

---

## 7. 设计 D：重放载荷收敛与可选移除证书内 OID 扩展

### 7.1 SCT / OCSP / 会话一致性（随 Phase 2 落地）

- 合并预连接后，同一条下游连接对应的证书链、SCT、OCSP 来自**同一次上游握手**；
- 保持下游 `SessionTicketsDisabled: ca.hasShadowMac()` 与上游禁用 `ClientSessionCache`，避免会话恢复引入旧链；
- 正常路径不再使用 15 分钟 `upstreamCertCache`（仅保留给跳过预连接的本地 Mock / 离线降级路径，且正缓存 TTL 缩短为 60s）。

### 7.2 移除 `AxiomShadowExt` 自定义 OID（Phase 4，可选）

> **ROI 说明**：绕过 hook 直接读到 MITM 叶子（N4）时，仅凭 `Issuer: CN=AxiomCapCa` 和短期叶子即可识别 MITM，移除自定义 OID 无法防住 N4。因此本项归为 **Phase 4（可选）**，且**严禁使用 per-connection `su` fork 或恢复常开 `exemptFd` socket**。

#### 7.2.1 修正后的零 fork + 零 FD 传输架构

1. **写入端（`engine/` 直接写 `dev.axiomcap` 私有目录，零 `su`、零 fork、VPN/Root 统一）**：
   - `engine/` 运行在 `dev.axiomcap` 进程内，对 `context.noBackupFilesDir/unpin/bundles/`（`0700 dev.axiomcap:dev.axiomcap`）有直接原生写权限，无需 root 即可原子落盘（临时文件 + `rename`，耗时 ~50 µs）；
   - 路径格式：`<app_bundle_dir>/<session_mac_gen>/<target_pkg>/<serial_hex>.bin`（`flow.App` 在 `network.go` 握手前已确定；若 `flow.App` 为空则不写）；
   - `config.v1` 中由 `UnpinManager` 写入 `bundle_dir=<path>`，Companion 严格校验路径前缀为 `/data/user/0/dev.axiomcap/` 或 `/data/data/dev.axiomcap/`，打开时使用 `O_NOFOLLOW` 防止符号链接逃逸。
2. **搬运与读取端（扩展现有 `memfd` 为进程专属只读 `BundleShm`，零 `exemptFd` socket）**：
   - `preAppSpecialize` 在建立 `LivePolicyShm` + `TelemetryShm` 时，额外建立第 3 块 `memfd`——**`BundleShm`**（默认 512 KiB = 32 个 16 KiB 定长槽位，Target App `PROT_READ` 只读映射，Companion `PROT_READ|PROT_WRITE`，memfd 名称同样中性化；建立后照常 `close(companion_fd)`，**100% 保持零 FD 架构**）；
   - 每个槽位结构：
     ```cpp
     struct BundleShmSlot {
       std::atomic<uint64_t> seq;        // 偶数稳定、奇数写入中（单槽位 seqlock）
       uint64_t session_mac_gen;
       uint8_t leaf_serial[16];          // canonical 16B 正整数序列号
       uint8_t flags;                    // 与现行 kShadowFlag* 位定义一致（u8）
       uint8_t reserved[3];
       uint32_t payload_len;             // <= 16000（不含头与 HMAC，留足余量）
       uint8_t hmac_tag[32];
       uint8_t payload[16000];           // 原 AXSH tail 字节（chain + sct + ocsp）
     };
     ```
   - Companion 复用现有 `shm_watcher_loop` 的 `inotify` 线程监听 `<bundle_dir>/<gen>/<pkg>/`，一旦有新文件落盘，立即读入并按环形游标写入匹配 `slot.package_name == pkg` 的目标进程 `BundleShm`（天然按 App 隔离，不跨 App 泄漏域名），写入后立即 `unlink` 磁盘临时文件；
   - 目标进程 `ShadowVerifier::verify_leaf_from_shm(leaf_der, ...)` 从 MITM 叶子解析 `serial` + `spki_raw` + `SAN` + `notBefore` + `notAfter`，纯内存扫描 `BundleShm` 匹配 `(session_mac_gen, leaf_serial)`（~1 µs，零 IPC 阻塞；若恰逢 Companion 搬运微秒窗口未命中，短退避重试 3 次 × 5ms 后降级并记 `kBundleLookupMiss`）；
   - 停止抓包或 `session_mac_gen` 轮换时，Companion 清零各进程 `BundleShm` 并清理旧 `gen` 目录，瞬时失效。

#### 7.2.2 序列号规范与 HMAC Transcript 修正

1. **16 字节 Canonical 序列号**：生成 16 字节 CSPRNG 后强制 `b[0] = (b[0] & 0x3F) | 0x40`（恒为正数且最高非零字节恒在 `0x40..0x7F`），确保 Go `big.Int.Bytes()` 与 ASN.1 DER `INTEGER` 内容字节严格 16 字节 1:1 恒等（无前导 `0x00` 符号位补齐歧义）。
2. **校验数据源与 Transcript**：
   - 磁盘文件与 `BundleShm` **只存 `tail`（上游链 + SCT + OCSP）+ `flags (u8)` + `gen (u64)` + `leaf_serial (16B)` + `hmac_tag (32B)`**，不再冗余存放 `leaf_spki`/SAN/有效期；
   - 模块校验时**强制从 MITM 叶子证书自身解析** `leaf_spki`、canonical SAN（含 `kShadowFlagIpTarget` 的 IP 逻辑）、`notBefore`、`notAfter` 与 `leaf_serial`，使用新域分离前缀 `"axiomcap-shadow-v2\0"` 将 `leaf_serial` 纳入 HMAC transcript，杜绝跨叶子错配；
   - 注意与 §6.3 缓存的配合：当 `bundle_transport=shm` 时，由于叶子本身不含 bundle，复用同一叶子只需同时保证其 `serial` 仍在 `BundleShm` 或在缓存命中时刷新槽位（或当 bundle 未变时复用同一 `(leaf, serial)` 且 Companion 跳过重复写入）。
3. **兼容回退**：`bundle_transport=ext|shm`（Phase 4 落地前固定 `ext`；落地后可灰度切 `shm`，保留 `ext` 回退开关）。

---

## 8. 设计 E：上游 ClientHello 指纹镜像（uTLS）

### 8.1 目标与已知残余

对齐优先级：
1. TLS 版本（`supported_versions` / `legacy_version`）、cipher suites 及顺序（含 GREASE）；
2. 安全扩展列表及顺序（含 GREASE 位置）；
3. `supported_groups`、`ec_point_formats`、`signature_algorithms`、`key_share` 组选择、`psk_key_exchange_modes`；
4. ALPN 列表及顺序、SNI 存在性（IP/no-SNI 保持缺失）；
5. **诚实残余**：
   - HTTP/1.1 与 HTTP/2 头部顺序/大小写（Go `http.Header` 是 map，不保留原始顺序与大小写，JA4H 存在差异；现行 `http.go:86-88` 已禁用默认 `User-Agent` 注入）；
   - HTTP/2 帧指纹（`SETTINGS`、`WINDOW_UPDATE`、优先级、HPACK）；
   - TLS 1.3 PSK / 会话恢复差异；
   - HTTP/3 / QUIC 路径（`dialPreconnectQUIC` / `h3TransportWithPreconnect`）仍使用 Go 标准 `crypto/tls` 与 `quic-go` Transport Parameters，未做 uTLS/QUIC 指纹镜像；
   - uTLS 尚未实现的最新前沿扩展。

### 8.2 实现方案（含安全白名单与 H2 集成）

1. **复用并强化原始 ClientHello 采集**：
   - 复用 `engine/network.go:68-77` 中 `hello()` 的 `io.TeeReader` 缓存缓冲，扩展 `clientHello` 结构保存重组后的完整 Handshake ClientHello 报文；
   - **跨 TLS Record 重组**：后量子 `X25519MLKEM768` 等 ClientHello 经常超过单条 record / MTU，必须按 5 字节 TLS Record 头逐条重组 `HandshakeType == 1 (ClientHello)` 完整载荷，再解析结构化 `clientHelloSpec`。
2. **安全扩展白名单重建（严禁对未知扩展用 `GenericExtension` 盲透传！）**：
   - 现代 Android（Conscrypt / BoringSSL / Cronet）ClientHello 常见有状态/协商型扩展，盲透传必然导致握手失败（`decode_error` / `unexpected_message` / `unsolicited_extension`）：
     - **`key_share` (0x0033)**：必须由 uTLS 生成**代理自己的密钥对**；仅镜像 uTLS 支持的 curve/group（如 `X25519`、`P256`、`X25519MLKEM768` 若版本支持），不支持的 group 必须从 `supported_groups` 与 `key_share` 中成对剔除；
     - **`compress_certificate` (0x001b)**：仅当 uTLS 注册并支持对应算法（Brotli/Zlib）的 `UtlsCompressCertExtension` 时镜像，否则主动剥离；
     - **`application_settings` / ALPS (0x4469 / 0x44cd)**：仅当 uTLS 显式支持对应 ALPS 扩展且协议匹配时镜像，否则剥离；
     - **`pre_shared_key` (0x0029)、`early_data` (0x002a)、`session_ticket` (0x0023 内容)**：属于客户端本地会话状态，必须剥离（`session_ticket` 改为空扩展 `SessionTicketExtension{}`）；
     - **`encrypted_client_hello` (0xfe0d)**：按 uTLS 对 GREASE ECH 的支持决定使用专用 `GREASEEncryptedClientHelloExtension` 或剥离，严禁盲透传；
     - **`padding` (0x0015)**：使用 `UtlsPaddingExtension` 按重组后的 ClientHello 动态重算，严禁复用原字节长度；
     - 其余未在白名单内的未知扩展**一律主动剥离并记录统计**，绝不走 `GenericExtension` 盲透传。
3. **与 Go 1.26.3 及设计 C 集成**：
   - 依赖引入前验证 `github.com/refraction-networking/utls` 与 `go 1.26.3` 编译、Android `arm64-v8a` / `x86_64` cgo 交叉编译及 `.so` 体积增量（纳入依赖与许可证审查）；
   - 按 §6.2 规范：上游协商 `h2` 时通过 `x/net/http2.Transport.NewClientConn(uconn)` 转发，绝不把 `*utls.UConn` 交给标准库 `http.Transport` 跑 H2；
   - 构造或握手失败时自动降级到标准 `crypto/tls` 并记录 Go 侧指标 `hello_mirror_fallback`（不再把该事件塞进 Zygisk `protocol.h`）。

---

## 9. 实施分期

统一按以下 4 个阶段推进（与 §3 严格一致），每阶段独立开关与回滚：

| 阶段 | 内容 | 依赖 | 风险/收益 |
|---|---|---|---|
| **Phase 1** | 设计 A（Java `AxiomTrustManager` 四重载 + `X509TrustManagerExtensions` 返回 `upstream` + 默认 `replay_delegate_fallback=0` + `conscrypt_replay_sct_list`/`ocsp` miss 回查 + 精细防重入）+ 设计 B（停止全局 `HostnameVerifier`、消毒 `memfd` 名称/日志/Helper 类名、为 `java_provider_mode=auto|minimal|full` 打基础） | 无 | **低风险、高收益**（立刻消除 D1-Java/Canary、大部分 D2、握手期 D6） |
| **Phase 2** | 设计 C（`GetConfigForClient` 预连接、双协议 RoundTripper 抽象、`ca.leaves` 按 `bundleHash` 复用、`AxiomCapCa` 私钥缓存、HTTP/1.1 `CloseIdleConnections` 修复、Mock/断点边界、QUIC `tr.Dial` 多连接队列）+ 设计 E（`hello()` 跨 Record 重组 + 白名单 uTLS 镜像 + `x/net/http2.Transport.NewClientConn`） | 无（内部先 C 抽象再接 E） | **中风险、最高收益**（消除 D3、D4、D5、D6、D8） |
| **Phase 3** | 设计 A 续（OpenSSL `shadow` `X509_STORE_CTX` + `orig_x509_verify_cert(shadow)` + `store_ctx` 去重、`cert_verify_cb_trampoline` 放行原回调、`SSL_SESSION` 映射与 `SSL_SESSION_get0_peer` 重放）+ 开启 Phase 1 的 `java_provider_mode=auto`（动态 Conscrypt 彻底去 Priority-1 Provider） | Phase 1 | **中高风险**（消除 D1-Native OpenSSL 与 D2 残余 Provider） |
| **Phase 4（可选）** | 设计 D（去 `AxiomShadowExt` OID：`engine/` 写私有目录 + Companion 搬运至按包名隔离的只读 `BundleShm`、16B Canonical 序列号、v2 HMAC transcript） | Phase 2 | **中风险、低 ROI**（仅消除 D7，仍受 `AxiomCapCa` Issuer 限制，按需决定是否实施） |

---

## 10. 测试与验收方案

### 10.1 检测探针 App（`netlab/` 或 `app/src/androidTest/`）

| 检测项 | 探针动作 | 通过标准 |
|---|---|---|
| D1-Java（正向） | 自定义 `X509TrustManager` 记录 `checkServerTrusted` 收到的 `chain[0]` 与调用次数；握手后读 `SSLSession.getPeerCertificates()[0]` 与 `X509TrustManagerExtensions` 返回链 | 回调必然被调用；三处 DER 逐字节一致；真实上游 SPKI Pin 通过 |
| D1-Canary（负向） | 探针故意配置不匹配的假 SPKI Pin（模拟反检测 Canary Pin）连接真实上游 | `ca_bound` 默认配置下**必须拒绝**（不可被 fallback 误放行）；`permissive` 下才放行 |
| D1-Native | OpenSSL `SSL_CTX_set_cert_verify_callback` / `SSL_CTX_set_verify` 与 BoringSSL `SSL_CTX_set_custom_verify` 在回调中记录链与调用次数；握手后比对 `SSL_get_peer_certificate` / `SSL_SESSION_get0_peer` | 回调被调用且次数符合链深度（无 N² 重复）；回调链与各 getter 一致；假 Pin 拒绝 |
| D2 | 枚举 `Security.getProviders()`、`SSLContext.getDefault().getProvider()`、`TrustManagerFactory.getInstance("PKIX").getTrustManagers()[0]`、默认 `HostnameVerifier`、读 `/proc/self/maps` | 无 `AxiomCap` / `axiom_live` / `axiom_telem` / `AxiomHostnameVerifier`；动态 Conscrypt `auto` 模式下 `AndroidNSSP`(#1) 与 `AndroidOpenSSL`(#2) 原样保留 |
| D3（正常 + 零外联） | 测试上游统计 `accept()` 次数与每连接是否收到 HTTP 请求；分别测试正常 H1/H2/H3、命中本地 Mock、命中域名级 `block` | 正常请求恰好 1:1（无空握手）；域名级 `block` 与已知 Mock 域名上游 `accept() == 0` |
| D4 | 测试上游在两次连接间轮换证书（或两套不同叶子证书），比对 App 读到的重放链与服务端当次实际下发的证书 | 每次连接均一致；`ca.leaves` 在证书轮换后按新 `bundleHash` 重签 |
| D5（冷启动 + 并发压测） | 测量单连冷启动延迟，以及**并发 30 条新 TLS 连接**冷启动总耗时（验证 Keystore 私钥缓存与 `bundleHash` 复用） | 无额外上游 TLS 握手开销；并发 30 连接无 Keystore 严重串行卡顿 |
| D6 | 测试上游下发带 SCT/OCSP 的证书，在 `TrustManagerImpl` 握手校验期与握手后分别读取 SCT/OCSP；复测会话复用 | 握手期与握手后 SCT/OCSP 完整且与当次连接一致 |
| D7（Phase 4） | 未 hook 路径直接解析 MITM 叶子扩展 | 不含 OID `1.3.6.1.3.4158.1` 与 `AXSH` magic |
| D8 | 本地指纹服务对比直连与经代理的上游 ClientHello（JA3/JA4/ALPN/扩展顺序），并覆盖含 ML-KEM / `compress_certificate` / ALPS 的真实 Android 客户端 | 主字段一致；白名单剥离有状态扩展后无握手失败，H2 正常转发 |

### 10.2 功能回归

- Go 引擎单测：`cd engine && go test ./...` 全绿；新增单连接计数、ALPN 对齐、uTLS H2 转发、HTTP/1.1 keep-alive 关闭清理、QUIC 多连接预连接、`bundleHash` 叶子缓存复用单测；
- Zygisk C++ 宿主机单测（`zygisk/tests`）：新增 `BundleShm` seqlock、16B Canonical 序列号与 v2 transcript、未知 `config.v1` 键兼容策略、`store_ctx` 去重状态机单测；
- 真实 App 回归：OkHttp `CertificatePinner`、Appmattus CT、自定义 `TrustManager`、Cronet/WebView（含 `<pin-set>` 与 `isKnownRoot`）、内嵌 `org.conscrypt` / GMS `ProviderInstaller`、Flutter、HTTP/3、私有 CA 测试服务端、断点暂停与放行、停抓包免重启恢复。

---

## 11. 配置项、协议与遥测分层（严格隔离 Go 与 Zygisk）

### 11.1 配置分层与向后兼容

> **兼容约束**：现行 `zygisk/src/config_parser.cpp:365` 对 `config.v1` 中的未知 key 会 **fail-closed 返回 `kBadConfig`**。因此：
> 1. **仅 Go 引擎使用的参数绝不写入 `config.v1`**，直接放入 Go `engine.Config`；
> 2. **写入 `config.v1` 的新字段**必须由 `UnpinManager` 依据 `status.installedVersionCode >= 新版本号` 门控下发，同时新版 `config_parser.cpp` 同步支持新键、`unpin_ctl.sh` 更新 `BEGIN_CONFIG_META` 过滤项、`LivePolicyShm` 同步扩展热更新字段。

- **Go `engine.Config` 新增（不下发给 Zygisk）**：
  - `UpstreamPreconnect bool`（默认随 shadow mac 启用）
  - `UpstreamMirror bool`（默认随 shadow mac 启用）
  - `PreconnectIdleMs int`（默认 `30000`）
  - `BundleTransport string`（`"ext"` | `"shm"`，Phase 4 启用）
  - `BundleDir string`（Phase 4，`dev.axiomcap` `noBackupFilesDir/unpin/bundles`）
- **`config.v1` & `LivePolicyShm` 新增（版本门控下发）**：
  - `replay_delegate_fallback=0`（默认 `0`；仅排障时置 `1`）
  - `java_provider_mode=auto`（`auto` | `minimal` | `full`）
  - `bundle_transport=ext`（Phase 4 支持 `shm`）
  - `bundle_dir=...`（Phase 4，Companion 强制校验位于 `dev.axiomcap` 私有目录且 `O_NOFOLLOW`）

### 11.2 遥测与协议分层

- **Go `engine/` 侧诊断指标**（不放进 `zygisk/src/protocol.h`）：
  - `preconnect_hit`、`preconnect_miss`、`upstream_handshake_failed`、`quic_probe_fallback`、`hello_mirror_ok`、`hello_mirror_fallback`、`leaf_keystore_sign_count`；
- **Zygisk 模块侧（`protocol.h` + `shm_ipc.h` 同步扩展）**：
  - Bump `kModuleVersionCode`（`303 → 304+`）与 `kShmVersion`（或在 `TelemetryShm` 保留区向后兼容扩展原子计数器）；
  - 仅新增**模块侧真实发生的事件**：`kReplayDelegateOk`、`kReplayDelegateRejected`、`kBundleLookupMiss`、`kJavaProviderFallback`，同步扩展 `TelemetryShm` 字段、`TelemetryCursor`/`TelemetryDelta` 以及 legacy `pending_events` 数组长度；
  - 若 Phase 4 启用 `BundleShm`，扩展 `AttachShmReq` / `kAttachShm` 传递第 3 个只读 `memfd`（保持零常驻 socket，不新增阻塞型 `kQueryBundle` socket 帧）。

---

## 12. 风险、局限与回滚

| 风险 | 说明 | 缓解 |
|---|---|---|
| `ca_bound` 默认不吞掉真实链拒绝导致“假 Pin 测试 App”失败 | 极少数本地调试 App 硬编码了连真实上游都过不了的合成假 Pin | 属预期行为（亦是 V3 已定原则）；排障时可临时切 `permissive` 或 `replay_delegate_fallback=1` |
| 影子 `X509_STORE_CTX` 缺少应用自定义 `ex_data` | OpenSSL 无法通用遍历复制全部 `ex_data` 槽位，回调读私有槽位可能拿 `NULL` | 仅在完整解析所需符号后启用；发生初始化失败或配置回退时切回旧 bypass；上线前覆盖主流 OpenSSL 客户端（libcurl/gRPC/Boost.Asio） |
| `libjavacrypto.so` 在个别厂商 ROM 上静态链接 BoringSSL | PLT hook 未命中 `libjavacrypto.so`，`minimal` 模式无法前置替换 Conscrypt 链 | `auto` 模式在 `postAppSpecialize` 运行时检测 PLT 命中情况，未命中自动回退 `full` 消毒模式 |
| 路径级 `block` / 本地 Mock 提前建上游连接 | 预连接发生在 HTTP 请求解析之前 | 对已知命中本地 Mock/Responder 规则的域名跳过预连接；断点暂停期间冻结预连接空闲超时 |
| `*utls.UConn` 与 Go 1.26.3 / 新 TLS 扩展兼容 | uTLS 可能滞后 Go 版本或不支持最新扩展 | 仅镜像白名单安全扩展、主动剥离有状态/未知扩展；H2 走 `x/net/http2.Transport.NewClientConn`；任何失败自动回退标准 `crypto/tls` |
| 并发冷启动 Keystore TEE 签名排队 | 取消 15 分钟 probe 缓存后若每连接重签叶子会打爆 Keystore | `ca.leaves` 按 `bundleHash` 复用已签叶子 + 缓存 `PrivateKey` 句柄 |
| Phase 4 `BundleShm` 写入到搬运微秒级竞态 | 目标进程握手极快时 Companion `inotify` 尚未搬入 | 3 × 5ms 短退避重试 + 兼容开关 `bundle_transport=ext` 一键回退 |

**回滚**：各阶段均具备配置开关（`UpstreamPreconnect=false`、`UpstreamMirror=false`、`java_provider_mode=full`、`replay_delegate_fallback=1`、`bundle_transport=ext`），可即时回退至现行 V3 303 行为而无需降级 Zygisk 模块。

---

## 13. 残余检测面（本设计完成后仍存在）

1. **N1 hook 痕迹**：`/proc/self/maps` 中的模块 `.so` / 跳板页、GOT/PLT 改写、JNI 函数表指针、`.text` 完整性校验；模块内不可解；
2. **N2 私有 TLS 栈与静态去符号库**：Go `crypto/tls`、Rust `rustls`、Flutter Dart 层等静态 BoringSSL 内部自研 pinning 回调；
3. **N4 原始握手字节与环境 CA 痕迹**：即使 Phase 4 去掉 OID 扩展，绕过 hook 读到 MITM 叶子仍能看到 `Issuer: CN=AxiomCapCa`；系统根证书库、Root/Zygisk 本身痕迹不在本文范围；
4. **`InMemoryDexClassLoader` 类加载器残余**：`minimal` 模式下仅在 Cronet/WebView 的 `ApplicationConfig.mTrustManager` 包装类或 `AndroidCAStore` 代理类上存在，普通 Conscrypt 的 `SSLContext`/`TMF`/`HostnameVerifier` 无此残余；
5. **服务端高阶指纹**：HTTP/2 帧指纹（`SETTINGS`/`WINDOW_UPDATE`/HPACK）、HTTP Header 顺序/大小写（JA4H，受限于 Go `http.Header` map）、HTTP/3 / QUIC 路径（仍使用 Go `crypto/tls` + `quic-go` Transport Parameters，未做 uTLS 镜像）、TLS 1.3 PSK 会话恢复差异、多连接行为关联分析；
6. **极端 OpenSSL 回调与长连接轮换**：依赖私有 `X509_STORE_CTX` `ex_data` 的回调、HTTP/1.1 上游中途断开重连且恰好遭遇 CDN 证书轮换、未预知路径级 `block` 产生的单次空握手。

---

## 14. 变更清单（按文件）

- **Phase 1（Java 重放 + 消毒）**：
  - `zygisk/java-helper/src/dev/axiomcap/unpin/AxiomTrustManager.java`：四重载 + `X509TrustManagerExtensions` 喂上游链、返回 `upstream`、按 `chain[0]` 防重入、LRU 缓存
  - `zygisk/java-helper/src/dev/axiomcap/unpin/AxiomProvider.java`：停止全局 `HostnameVerifier`；支持 `minimal`（仅可选单服务 `AndroidCAStore` 代理）/ `full` 模式
  - `zygisk/java-helper/src/dev/axiomcap/unpin/NativeBridge.java` + `zygisk/src/java_provider_init.cpp`：新增 `nativeReplayChain`、运行时探测 `libjavacrypto.so` PLT 状态决定 `auto` 模式、加载构建期消毒类名
  - `zygisk/java-helper/build_dex_header.sh`：类名/字符串构建期消毒与 C++ 映射头文件生成
  - `zygisk/src/jni_conscrypt_hooks.cpp`：`conscrypt_replay_sct_list` / `ocsp` 补齐 miss 回查
  - `zygisk/src/module.cpp`：消毒 `axiom_live` / `axiom_telem` memfd 名称与日志 tag
- **Phase 2（单连接预连接 + uTLS）**：
  - `engine/preconnect.go`（新）：per-flow 槽位、双协议 RoundTripper（`x/net/http2.Transport.NewClientConn` + H1 `http.Transport`）、空闲回收与断点暂停协同
  - `engine/upstream_hello.go`（新）：ClientHello 跨 Record 重组、安全扩展白名单与 uTLS 镜像
  - `engine/upstream_cert.go`：新增 `dialUpstreamTLS`；保留精简 cache（60s）给本地 Mock/离线降级
  - `engine/network.go`：`hello()` 保留原始字节；TLS MITM 迁至 `GetConfigForClient` 接入预连接与动态 `NextProtos`；HTTP/1.1 退出路径补 `defer tr.CloseIdleConnections()`
  - `engine/http.go`：`transportWithOptions` 支持消费 H1 预连接与重放模式 keep-alive；断点与预连接计时联动
  - `engine/certificate.go` & `app/.../AxiomCapCa.kt`：`ca.leaves` 按 `bundleHash` 复用；缓存 `PrivateKey` 减少 Keystore IPC
  - `engine/quic.go` & `engine/http3.go`：基于 `tr.Dial` 的按连接队列预连接
- **Phase 3（OpenSSL 影子 ctx + Session getter）**：
  - `zygisk/src/native_hooks.cpp`：`openssl_verify_cb_trampoline` / `cert_verify_cb_trampoline` 改为 `shadow` + `orig_x509_verify_cert(shadow)` + `store_ctx` 去重；新增 `SSL_get_session` / `SSL_SESSION_free` 映射与 `SSL_SESSION_get0_peer*` 重放
  - `zygisk/src/config_parser.cpp` / `protocol.h` / `shm_ipc.h` / `companion.cpp` / `app/.../UnpinManager.kt` / `app/src/main/assets/unpin_ctl.sh`：版本门控配置项与 `TelemetryShm` 新计数器
- **Phase 4（可选，去 OID 扩展）**：
  - `engine/certificate.go` & `engine/upstream_cert.go`：16B Canonical 序列号、v2 HMAC transcript、写 `dev.axiomcap` 私有目录
  - `zygisk/src/shm_ipc.h` / `module.cpp` / `companion.cpp` / `ca_verifier.cpp`：`BundleShm` 只读环形共享内存、`inotify` 按包名搬运与清理、`verify_leaf_from_shm`
- **测试**：
  - `engine/*_test.go`（`cd engine && go test ./...`）、`zygisk/tests/*`、`netlab/` 或 `app/src/androidTest/` 检测探针（含 Canary Pin 与并发压测）

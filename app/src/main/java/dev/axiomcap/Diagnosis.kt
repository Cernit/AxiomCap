package dev.axiomcap

import android.net.InetAddresses
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONArray

internal data class HttpsPolicy(
    val bypass: Boolean = false,
    val only: List<String> = emptyList(),
    val exclude: List<String> = emptyList(),
) {
    val summary get() = when {
        bypass -> "全部透传"
        only.isEmpty() && exclude.isEmpty() -> "自动尝试"
        else -> (if (only.isEmpty()) "自动尝试" else "仅 ${only.size} 项") + " · 透传 ${exclude.size} 项"
    }

    fun toJson() = json("Bypass" to bypass, "Only" to JSONArray(only), "Exclude" to JSONArray(exclude))

    companion object {
        fun read(raw: String?) = if (raw == null) HttpsPolicy() else runCatching {
            val data = Json(raw)
            val policy = HttpsPolicy(data.getBoolean("Bypass"), data.getJSONArray("Only").pluginStrings(), data.getJSONArray("Exclude").pluginStrings())
            Bridge.invoke("validateTLS", "Config" to json("TLS" to policy.toJson()))
            policy
        }.getOrElse { HttpsPolicy(bypass = true) }

        fun parseLines(text: String) = text.lineSequence().map { it.trim().lowercase().removeSuffix(".") }
            .filter { it.isNotBlank() }.distinct().toList()
    }
}

@Composable
internal fun HttpsScopeEditor(app: CapApp) {
    val policy = app.httpsPolicy
    var editing by rememberSaveable { mutableStateOf(false) }
    InfoRow("HTTPS 解析范围", policy.summary, color = Active, icon = Glyph.ListFilter) { editing = !editing }
    if (!editing) return
    val revision = remember { app.workspace.revision("https") }
    var only by remember(policy) { mutableStateOf(policy.only.joinToString("\n")) }
    var exclude by remember(policy) { mutableStateOf(policy.exclude.joinToString("\n")) }
    var bypass by remember(policy) { mutableStateOf(policy.bypass) }
    var error by remember { mutableStateOf("") }
    Column(Modifier.gutter()) {
        Segments(listOf("按域名尝试解析", "全部透传"), if (bypass) 1 else 0) { bypass = it == 1 }
    }
    if (!bypass) {
        Note("每行一个域名。*.example.test 匹配下级域名，不包含 example.test。域名来自握手信息，不按 IP 猜测。")
        Section("仅尝试这些域名", "留空表示全部")
        Entry(only, Modifier.fillMaxWidth().gutter(), "api.example.test", true, description = "仅尝试解析的域名", minRows = 2) {
            if (it.length <= 32768) only = it
        }
        Section("始终加密透传", "排除优先")
        Entry(exclude, Modifier.fillMaxWidth().gutter(), "*.example.test", true, description = "始终透传的域名", minRows = 2) {
            if (it.length <= 32768) exclude = it
        }
    }
    Note("所有抓包目标共用。保存后仅影响本地 VPN 和 Root 代理的新连接。透传时无法使用 HTTP 断点、改写和本地应答。")
    if (error.isNotEmpty()) Note(error, true)
    HLine(Modifier.gutter().padding(bottom = 12.dp)) {
        Act("取消", Modifier.weight(1f), Style.Alt) { editing = false }
        Act("保存范围", Modifier.weight(1.5f), enabled = !app.busy) {
            runCatching {
                val next = if (bypass) policy.copy(bypass = true)
                    else HttpsPolicy(false, HttpsPolicy.parseLines(only), HttpsPolicy.parseLines(exclude))
                app.updateHttpsPolicy(next, revision)
            }.onSuccess { editing = false }.onFailure { error = it.message ?: "请检查域名" }
        }
    }
}

private val reasons = linkedMapOf(
    "handshake" to ("调试握手失败" to "检查目标应用是否信任抓包证书，以及双方的协议支持。仅凭失败无法判断是否有证书固定。"),
    "ca" to ("抓包证书未就绪" to "抓包开始时没有可用证书。请检查证书状态，安装后重新开始抓包。"),
    "owner" to ("归属应用未知" to "系统未能确认套接字归属，已保持加密透传。"),
    "sni" to ("未取得有效服务器名" to "握手中没有可用的域名，无法按域名解析。"),
    "alpn" to ("未匹配支持的协议" to "客户端未提供可接管的 HTTP 协议，保留原始连接。"),
    "scope" to ("不在解析范围" to "域名不在本次尝试解析的名单内。"),
    "excluded" to ("域名已排除" to "按 HTTPS 解析范围保持加密透传。"),
    "bypass" to ("已选择全部透传" to "本次连接未参与 HTTPS 解析。"),
    "target" to ("不属于所选应用" to "套接字的可见归属和目标不匹配。"),
)

// A historical result describes this exchange, independently of today's policy.
@Composable
internal fun HttpsResult(x: Json) {
    val reason = x.str("TLSReason")
    val (label, color) = when {
        reason == "handshake" -> "握手失败" to Danger
        reason in reasons || reason == "readonly" -> "加密透传" to Muted
        reason.isNotBlank() -> "未解析" to Muted
        !x.str("Protocol").startsWith("HTTPS/") || x.isNull("Request") -> return
        x.str("Source") in listOf(HAR_SOURCE, JSON_SOURCE, "离线明文") -> "已导入明文" to Body
        x.str("Parent").isNotEmpty() -> return
        x.optBoolean("ReadOnly") -> "旁路已还原" to Green
        else -> "解析成功" to Green
    }
    InfoRow("HTTPS 解析", label, color = color)
    reasons[reason]?.let { Note(it.first + " · " + it.second, reason == "handshake") }
}

internal fun Json.passthroughHost(policy: HttpsPolicy): String? {
    if (policy.bypass || optBoolean("ReadOnly") || str("Parent").isNotEmpty() ||
        str("Source") in listOf(HAR_SOURCE, JSON_SOURCE, "离线明文") ||
        !str("Protocol").startsWith("HTTPS/") && str("TLSReason") !in reasons) return null
    val host = str("Host").lowercase().removeSuffix(".")
    if (host.isBlank() || InetAddresses.isNumericAddress(host) ||
        policy.exclude.any { it == host || it.startsWith("*.") && host.endsWith(it.drop(1)) }) return null
    return host
}

@Composable
internal fun ConfirmPassthrough(app: CapApp, host: String, close: () -> Unit) {
    Confirm("透传此域名？", "所有应用到 $host 的新连接将保持加密，不再处理其中的 HTTP 断点、改写和本地应答。可在「HTTPS 解析范围」中移除。", "加入透传", close) {
        app.work {
            app.updateHttpsPolicy(app.httpsPolicy.copy(exclude = app.httpsPolicy.exclude + host))
            app.message = "已加入透传，重新连接后生效"
        }
    }
}

internal fun legacyDiagnosis(source: List<Json>): Map<String, List<Json>> {
    val rows = source.filter { it.str("Parent").isEmpty() }
    val parsed = rows.filter { it.http() }
    val tls = rows.filter { it.str("TLSReason").isNotEmpty() }
    return mapOf(
        "captured" to rows, "parsed" to parsed, "tls" to tls,
        "https" to parsed.filter { it.str("Protocol").startsWith("HTTPS/") },
        "http" to parsed.filter { it.str("Protocol").startsWith("HTTP/") },
        "failure" to rows.filter { it.isFailure() && it.str("TLSReason") != "handshake" },
        "unknownApp" to rows.filter { it.str("App").isEmpty() },
        "partial" to rows.filter { it.optBoolean("Partial") },
        "skipped" to rows.filter { r -> r.str("Note").contains("跳过") ||
            r.optJSONArray("ScriptRuns")?.objects()?.any { it.str("Result").contains("跳过") } == true },
    ).filterValues { it.isNotEmpty() } + tls.groupBy {
        it.str("TLSReason").takeIf { key -> key in reasons || key == "readonly" } ?: "otherTLS"
    }
}

@Composable
internal fun DiagnosisPage(nav: WorkspaceNavigator) {
    val app = nav.app
    val session = app.viewedSession
    val loaded = app.viewedRows
    val groups = remember(loaded) { app.analysis(loaded).diagnosis() }
    val rows = groups["captured"].orEmpty()
    val current = session.isNotEmpty() && app.session == session && app.filterSession.isEmpty()
    val live = current && app.debug
    val setup = if (current) app.captureSetup else app.setup
    val parsed = groups["parsed"].orEmpty()
    val tls = groups["tls"].orEmpty()
    val handshake = groups["handshake"].orEmpty().size
    val incomplete = groups["partial"].orEmpty()
    val unpin = app.unpin
    val effectiveUnpinApps = unpin.config.effectiveApps(setup.apps)
    LaunchedEffect(session, handshake) {
        if (current && setup.capabilities.controlsTraffic && (unpin.config.enabled || handshake > 0)) {
            unpin.probeStatus(effectiveUnpinApps.packages)
        }
    }
    fun preview(group: List<Json>) {
        val refs = group.map { PreviewRef(it.str("ID"), initialTab = 0) }
        if (refs.isNotEmpty()) app.previewInOrder(refs.first(), refs)
    }
    Page("抓包诊断", nav::back) {
        LazyColumn {
            if (current) item {
                Section(setup.backendLabel, if (live) "正在抓包" else "已停止")
                InfoRow("抓包目标", setup.scope)
                if (setup.capabilities.controlsTraffic) {
                    InfoRow("开始时的证书", if (setup.https) "就绪，按范围尝试解析" else "未就绪", icon = Glyph.LockKeyhole) { nav.push(WorkspacePage.CERTIFICATE) }
                    InfoRow("当前 HTTPS 范围", app.httpsPolicy.summary, color = Active) { nav.push(WorkspacePage.CERTIFICATE) }
                    if (live) app.rootCoverage?.status?.takeIf { it.isNotBlank() }?.let { Note(it, true) }
                } else {
                    Note("旁路仅能显示成功还原的 HTTP。跳过 ${app.skippedEvents} 个范围外、无法识别或未配对的事件。")
                }
            }
            item {
                Section("已加载的采集记录", "${rows.size} 条")
                Metrics("HTTP 请求" to parsed.size.toString(), "加密透传" to (tls.size - handshake).toString(), "握手失败" to handshake.toString())
                Note("按整个已加载会话统计，不含独立重放。HTTP 按请求计，握手和透传按连接记录计，不能据此计算解密率。")
                if (live && rows.isEmpty())
                    Note("请在目标应用新建连接，检查抓包目标和网络状态。缓存命中、已有长连接或未覆盖的协议可能不会产生新记录。", true)
                if (current && app.dropped > 0) Note("内存已移出本会话 ${app.dropped} 条记录。", true)
                if (app.filteredRows.size < loaded.size) Note("当前列表条件隐藏了 ${loaded.size - app.filteredRows.size} 条记录。")
            }
            if (current && setup.capabilities.controlsTraffic) {
                val uStatus = unpin.status
                val tripped = uStatus?.trippedBreakers.orEmpty()
                val stalePkgs = uStatus?.staleRunningPackages(
                    effectiveUnpinApps.packages,
                    maxOf(unpin.config.generation, uStatus.configGeneration),
                    unpin.config.enabled,
                ).orEmpty()
                val hasPinningContext = handshake > 0 || (uStatus != null &&
                    (uStatus.totalBypassHits > 0 || tripped.isNotEmpty() || uStatus.totalFlutterMiss > 0 || uStatus.javaDegraded))
                if (hasPinningContext) item {
                    Section("证书固定绕过诊断")
                    if (uStatus != null && uStatus.totalBypassHits > 0) {
                        Metrics(
                            "底层放行" to uStatus.totalNativeBypass.toString(),
                            "静态 TLS 放行" to uStatus.totalFlutterBypass.toString(),
                            "应用层放行" to uStatus.totalJavaBypass.toString(),
                        )
                    }
                    when {
                        tripped.isNotEmpty() -> {
                            val first = tripped.first()
                            Notice(
                                text = "目标应用 ${first.pkg} 已自动熔断（${first.reasonLabel}），本次未注入绕过。",
                                tone = Tone.RED,
                                icon = Glyph.ShieldAlert,
                            )
                            InfoRow("重置熔断并重试", first.pkg, color = Active) {
                                app.work {
                                    unpin.resetBreaker(first.pkg)
                                    unpin.probeStatus(effectiveUnpinApps.packages)
                                }
                            }
                        }
                        handshake > 0 && (!unpin.config.enabled || uStatus?.state != UnpinModuleState.READY) -> {
                            val detail = if (uStatus?.state == UnpinModuleState.PROBE_FAILED && uStatus.error.isNotBlank()) {
                                "检测到 $handshake 次握手失败，且绕过模块状态检测失败（${uStatus.error}）。请在「证书固定绕过」检查 Root 授权并重新检测。"
                            } else {
                                "检测到 $handshake 次握手失败。若目标应用使用了证书固定，可在「证书固定绕过」查看模块状态。"
                            }
                            Notice(
                                text = detail,
                                tone = Tone.GOLD,
                                icon = Glyph.ShieldAlert,
                                click = { nav.push(WorkspacePage.UNPIN) },
                            )
                        }
                        handshake > 0 && stalePkgs.isNotEmpty() -> {
                            val pkg = stalePkgs.first()
                            Notice(
                                text = "目标应用 $pkg 在开启绕过前已启动，尚未加载最新配置。请重启目标应用后重连。",
                                tone = Tone.GOLD,
                                icon = Glyph.ListRestart,
                            )
                            InfoRow("重启目标应用", pkg, color = Active) {
                                app.work {
                                    val r = unpin.restartApp(pkg)
                                    if (r.isSuccess) app.message = "已停止 $pkg，请重新打开测试"
                                    unpin.probeStatus(effectiveUnpinApps.packages)
                                }
                            }
                        }
                        handshake > 0 && uStatus != null && uStatus.javaDegraded -> {
                            Notice(
                                text = "当前系统仅启用底层绕过，应用层暂不可用。目标应用若使用 OkHttp CertificatePinner 或自定义 TrustManager，握手后可能被拒绝。",
                                tone = Tone.GOLD,
                                icon = Glyph.ShieldAlert,
                                click = { nav.push(WorkspacePage.UNPIN) },
                            )
                        }
                        handshake > 0 && uStatus != null && (uStatus.totalNativeBypass > 0 || uStatus.totalFlutterBypass > 0) -> {
                            val detail = if (!unpin.config.enableJava) {
                                "底层校验已通过放行，但握手后仍断连。请在「证书固定绕过」高级选项中开启「应用层绕过」以覆盖 OkHttp CertificatePinner。"
                            } else {
                                "底层校验已通过放行，但握手后仍断连。目标应用可能存在自定义应用层固定、强混淆或自研加密库。"
                            }
                            Notice(
                                text = detail,
                                tone = Tone.GOLD,
                                icon = Glyph.ShieldAlert,
                                click = { nav.push(WorkspacePage.UNPIN) },
                            )
                        }
                    }
                    if (uStatus != null && uStatus.javaDegraded && handshake == 0) {
                        Note("当前系统仅启用底层绕过，应用层暂不可用。", true)
                    }
                    if (uStatus != null && uStatus.totalFlutterMiss > 0) {
                        Note("检测到静态 BoringSSL（如 libflutter.so）特征未唯一匹配，已自动跳过打补丁以防闪退。可在「证书固定绕过」查看模块状态。", true)
                    }
                    if (uStatus != null && uStatus.totalCaMismatch > 0) {
                        Note("已按本机证书绑定策略拒绝 ${uStatus.totalCaMismatch} 次非 AxiomCap 签发证书的放行请求。")
                    }
                }
            }
            items(reasons.keys.toList()) { key ->
                val group = groups[key].orEmpty()
                if (group.isNotEmpty()) {
                    val reason = reasons.getValue(key)
                    InfoRow(reason.first, "${group.size} 条", color = if (key == "handshake") Gold else Active) { preview(group) }
                    Note(reason.second)
                }
            }
            item {
                Section("记录明细", "点击逐条浏览")
                for ((title, group) in listOf(
                    "已解析 HTTPS" to groups["https"].orEmpty(),
                    "已解析明文 HTTP" to groups["http"].orEmpty(),
                    "连接或上游异常" to groups["failure"].orEmpty(),
                    "未确认应用归属" to groups["unknownApp"].orEmpty(),
                    "截断或不完整" to incomplete,
                    "断点或扩展跳过" to groups["skipped"].orEmpty(),
                )) {
                    if (group.isNotEmpty()) InfoRow(title, "${group.size} 条", color = Active) { preview(group) }
                }
                if (incomplete.isNotEmpty()) Note("流式传输、正文预览上限或连接中断都可能导致内容不完整，点记录核对具体状态。")
            }
        }
    }
}

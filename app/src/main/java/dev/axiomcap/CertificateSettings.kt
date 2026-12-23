package dev.axiomcap

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal fun CapApp.httpsHint(): String {
    val https = setup.https
    return when {
        certificate == null -> "正在检测抓包证书…"
        debug && captureSetup.https != https -> "证书状态已变化，重新开始抓包后生效。"
        httpsPolicy.bypass -> "当前设置为全部透传。只展示连接信息。"
        https -> "证书已就绪。仅在目标应用信任且协议与范围匹配时，才能解析新连接。"
        else -> "HTTPS 加密透传，只显示连接信息。安装有效证书后，下次抓包时自动解析。"
    }
}

private enum class CertificateExportKind { CRT, CA_MODULE, UNPIN_MODULE }

private class CertificateExporter(private val app: CapApp) {
    var saving by mutableStateOf(false)
        private set
    private var result by mutableStateOf<Result<String>?>(null)

    fun export(uri: Uri?, kind: CertificateExportKind, recheck: () -> Unit) {
        if (uri == null) return
        saving = true
        app.work {
            try {
                withContext(Dispatchers.IO) {
                    when (kind) {
                        CertificateExportKind.CRT -> {
                            AxiomCapCa.export { ca ->
                                val bytes = ca.pem()
                                checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "无法写入文件" }
                                    .use { it.write(bytes) }
                            }
                        }
                        CertificateExportKind.CA_MODULE -> {
                            AxiomCapCa.export { ca ->
                                val bytes = ca.caModule(app)
                                checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "无法写入文件" }
                                    .use { it.write(bytes) }
                            }
                        }
                        CertificateExportKind.UNPIN_MODULE -> {
                            val bytes = UnpinManager.buildModule(app)
                            checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "无法写入文件" }
                                .use { it.write(bytes) }
                        }
                    }
                }
                result = Result.success(
                    when (kind) {
                        CertificateExportKind.CRT -> "已导出 AxiomCapCa 公开证书（.crt）。"
                        CertificateExportKind.CA_MODULE -> "已导出系统证书模块（v${AxiomCapCa.CA_MODULE_VERSION}）。"
                        CertificateExportKind.UNPIN_MODULE -> "已导出证书固定绕过模块（v${UnpinManager.UNPIN_MODULE_VERSION}）。"
                    }
                )
            } catch (ex: Exception) {
                result = Result.failure(ex)
            } finally {
                saving = false
                recheck()
            }
        }
    }

    @Composable
    fun Feedback() {
        result?.let {
            if (it.isFailure) Note("导出失败 · ${it.exceptionOrNull()?.message.orEmpty()}", true)
            else Note(it.getOrThrow())
        }
    }
}

@Composable
internal fun CertificateSheet(app: CapApp, close: () -> Unit) {
    Sheet(Feature.HTTPS.title, close) { CertificateSettings(app) }
}

@Composable
private fun CertificateSettings(app: CapApp) {
    val exporter = remember(app) { CertificateExporter(app) }
    var checking by remember { mutableStateOf(false) }
    fun recheck() {
        if (checking) return
        checking = true
        app.work {
            try {
                app.refreshCertificate()
            } finally {
                checking = false
            }
        }
    }
    LaunchedEffect(Unit) { recheck() }

    val crt =
        rememberLauncherForActivityResult(CreateDocument("application/x-x509-ca-cert")) {
            exporter.export(it, CertificateExportKind.CRT, ::recheck)
        }
    val caZip =
        rememberLauncherForActivityResult(CreateDocument("application/zip")) {
            exporter.export(it, CertificateExportKind.CA_MODULE, ::recheck)
        }

    Note(app.httpsHint())
    HttpsScopeEditor(app)
    DividerLine()
    Column(Modifier.heightIn(min = 124.dp)) {
        CertificateDetails(app.certificate, checking, ::recheck)
    }
    exporter.Feedback()
    Act("导出抓包证书", Modifier.gutter().fillMaxWidth(), Style.Alt, !exporter.saving) {
        crt.launch("axiomcap-ca.crt")
    }
    Gap(8)
    Act("导出系统证书模块", Modifier.gutter().fillMaxWidth(), Style.Alt, !exporter.saving) {
        caZip.launch("axiomcap-ca.zip")
    }
    Note("无 Root 可在系统设置中将 .crt 安装为 CA 证书；Root 设备可刷入 axiomcap-ca.zip 将 AxiomCapCa 安装到系统证书库（不依赖 Zygisk），重启一次即可生效。")
}

@Composable
internal fun UnpinSheet(app: CapApp, close: () -> Unit) {
    Sheet(Feature.UNPIN.title, close) { UnpinSettings(app) }
}

@Composable
private fun UnpinSettings(app: CapApp) {
    var confirmEnable by remember { mutableStateOf(false) }
    var confirmPermissive by remember { mutableStateOf(false) }
    var pickingScope by remember { mutableStateOf(false) }

    val unpin = app.unpin
    val captureApps = app.methodSetup.apps
    val effectiveApps = unpin.config.effectiveApps(captureApps)

    fun recheck() {
        if (!unpin.checking) app.work { app.refreshUnpinStatus(captureApps) }
    }
    LaunchedEffect(Unit) { recheck() }

    fun saveUnpin(next: UnpinConfig) {
        app.work {
            val res = app.updateUnpinConfig(next, captureApps)
            if (res.isSuccess) {
                unpin.probeStatus(next.effectiveApps(captureApps).packages)
            } else {
                app.message = res.exceptionOrNull()?.message ?: "同步绕过配置失败"
            }
        }
    }

    val exporter = remember(app) { CertificateExporter(app) }
    val unpinZip =
        rememberLauncherForActivityResult(CreateDocument("application/zip")) {
            exporter.export(it, CertificateExportKind.UNPIN_MODULE, ::recheck)
        }

    exporter.Feedback()
    UnpinModuleSection(
        status = unpin.status,
        config = unpin.config,
        captureApps = captureApps,
        checking = unpin.checking,
        saving = exporter.saving,
        syncIssue = unpin.syncIssue,
        captureWithoutHttps = app.debug && app.captureSetup.capabilities.controlsTraffic && !app.captureSetup.https,
        onExportModule = { unpinZip.launch("axiomcap-unpin.zip") },
        onRecheck = ::recheck,
        onToggleEnabled = { enable ->
            if (enable) confirmEnable = true else saveUnpin(unpin.config.copy(enabled = false))
        },
        onToggleFollowCapture = { follow ->
            saveUnpin(unpin.config.copy(followCaptureApps = follow))
        },
        onPickCustomScope = { pickingScope = true },
        onSelectMode = { mode ->
            if (mode == UnpinPolicyMode.PERMISSIVE && unpin.config.mode != UnpinPolicyMode.PERMISSIVE) {
                confirmPermissive = true
            } else {
                saveUnpin(unpin.config.copy(mode = mode))
            }
        },
        onToggleNative = { saveUnpin(unpin.config.copy(enableNative = it)) },
        onToggleJava = { saveUnpin(unpin.config.copy(enableJava = it)) },
        onToggleFlutter = { saveUnpin(unpin.config.copy(enableFlutter = it)) },
        onRestartPackage = { pkg ->
            app.work {
                val r = unpin.restartApp(pkg)
                if (r.isSuccess) {
                    app.message = "已停止 $pkg，重新打开即可加载最新配置"
                    unpin.probeStatus(effectiveApps.packages)
                } else {
                    app.message = r.exceptionOrNull()?.message ?: "重启应用失败"
                }
            }
        },
        onResetBreaker = { target ->
            app.work {
                val r = unpin.resetBreaker(target)
                if (r.isSuccess) {
                    app.message = if (target == "ALL") "已重置全部熔断记录" else "已重置 $target 的熔断状态"
                    unpin.probeStatus(effectiveApps.packages)
                } else {
                    app.message = r.exceptionOrNull()?.message ?: "重置熔断失败"
                }
            }
        },
    )
    Gap(6)

    if (confirmEnable) {
        val scopeLabel = effectiveApps.summary
        Confirm(
            title = "开启证书固定绕过？",
            detail = "仅对已授权测试的应用（当前范围：$scopeLabel）生效。默认仅在服务端证书携带本机 AxiomCapCa 会话认证时放行，不弱化其他连接校验。目标应用需在开启后重新启动。",
            yes = "确认开启",
            close = { confirmEnable = false },
        ) {
            saveUnpin(unpin.config.copy(enabled = true))
        }
    }

    if (confirmPermissive) {
        Confirm(
            title = "启用宽容模式？",
            detail = "宽容模式仅在 AxiomCap 正在抓包期间临时放宽目标应用的底层证书校验，用于排查特殊证书链问题；停止抓包后自动失效。请仅在可信测试网络和授权应用中使用。",
            yes = "确认启用",
            close = { confirmPermissive = false },
        ) {
            saveUnpin(unpin.config.copy(mode = UnpinPolicyMode.PERMISSIVE))
        }
    }

    if (pickingScope) {
        UnpinTargetPicker(
            app = app,
            initial = unpin.config.customApps,
            close = { pickingScope = false },
        ) { picked ->
            saveUnpin(unpin.config.copy(followCaptureApps = false, customApps = picked))
        }
    }
}

@Composable
internal fun UnpinModuleSection(
    status: UnpinStatus?,
    config: UnpinConfig,
    captureApps: CaptureApps,
    checking: Boolean,
    saving: Boolean,
    syncIssue: String,
    captureWithoutHttps: Boolean = false,
    onExportModule: () -> Unit,
    onRecheck: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleFollowCapture: (Boolean) -> Unit,
    onPickCustomScope: () -> Unit,
    onSelectMode: (UnpinPolicyMode) -> Unit,
    onToggleNative: (Boolean) -> Unit,
    onToggleJava: (Boolean) -> Unit,
    onToggleFlutter: (Boolean) -> Unit,
    onRestartPackage: (String) -> Unit,
    onResetBreaker: (String) -> Unit,
) {
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    val state = status?.state ?: UnpinModuleState.NO_ROOT
    val versionText = status?.installedVersion?.ifBlank { UnpinManager.UNPIN_MODULE_VERSION } ?: UnpinManager.UNPIN_MODULE_VERSION

    Section("Zygisk 模块") {
        Link("重新检测", click = onRecheck)
    }

    when {
        checking && status == null -> Note("正在检测 Root 与 Zygisk 绕过模块状态…")
        state == UnpinModuleState.NO_ROOT -> {
            Note("仅在目标应用启用 SSL 证书固定时需要。在 Root + Zygisk 设备刷入独立的 axiomcap-unpin.zip 并重启后，可在此按范围动态开关绕过；不需要绕过时无需安装。")
            val err = status?.error.orEmpty()
            if (err.isNotBlank()) Note(err, true)
        }
        state == UnpinModuleState.PROBE_FAILED -> {
            val detail = status?.error?.takeIf { it.isNotBlank() } ?: "未获得 Root 权限或执行失败"
            Notice(
                text = "绕过模块状态检测失败 · $detail。请在 Magisk / KernelSU / APatch 中确认已授予 AxiomCap Root 权限后点击「重新检测」。",
                tone = Tone.GOLD,
                icon = Glyph.ShieldAlert,
            )
        }
        state == UnpinModuleState.NOT_INSTALLED -> {
            Notice(
                text = "未检测到绕过模块（仅在遇到证书固定时需要安装）。导出 axiomcap-unpin.zip 并在 Magisk / KernelSU / APatch 中刷入后重启一次设备。",
                tone = Tone.NEUTRAL,
                icon = Glyph.Package,
            )
        }
        state == UnpinModuleState.ZYGISK_MISSING -> {
            Notice(
                text = "已安装绕过模块，但未检测到 Zygisk。请在 Root 管理器开启 Zygisk（或安装 ZygiskNext / ReZygisk）后重启设备。",
                tone = Tone.GOLD,
                icon = Glyph.ShieldAlert,
            )
        }
        state == UnpinModuleState.OUTDATED -> {
            val oldVer = status?.installedVersion?.ifBlank { "旧版本" } ?: "旧版本"
            Notice(
                text = "绕过模块版本较旧（$oldVer → v${UnpinManager.UNPIN_MODULE_VERSION}）。重新导出 axiomcap-unpin.zip 覆盖刷入并重启即可无缝升级。",
                tone = Tone.GOLD,
                icon = Glyph.Upload,
            )
        }
        state == UnpinModuleState.READY -> {
            Notice(
                text = "绕过模块已就绪 · $versionText" + if (status?.zygiskAlive == true) "（Zygisk 已连接）" else "（等待目标应用启动）",
                tone = Tone.GREEN,
                icon = Glyph.ShieldCheck,
            )
        }
    }

    if (syncIssue.isNotBlank()) Note(syncIssue, true)

    if (state == UnpinModuleState.READY) {
        val effective = config.effectiveApps(captureApps)
        val currentGen = maxOf(config.generation, status?.configGeneration ?: 0L)
        val staleByReason = status?.classifyStalePackages(
            targetPackages = effective.packages,
            currentGen = currentGen,
            enabled = config.enabled,
        ).orEmpty()
        val unhookedPkgs = staleByReason[StaleReason.UNHOOKED].orEmpty()
        val configChangedPkgs = staleByReason[StaleReason.CONFIG_CHANGED].orEmpty()
        val stalePkgs = (unhookedPkgs + configChangedPkgs).distinct().sorted()

        HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 56.dp)) {
            Column(Modifier.weight(1f)) {
                Label("绕过证书固定", size = 15, bold = true)
                Gap(2)
                Label(
                    if (config.enabled) "已开启 · ${config.mode.label}" else "默认关闭，未选中应用零残留卸载",
                    size = 13,
                    color = Muted,
                )
            }
            Toggle(config.enabled, "绕过证书固定", enabled = !saving, change = onToggleEnabled)
        }
        DividerLine()

        if (config.enabled) {
            if (captureWithoutHttps) {
                Note("当前抓包会话未启用 HTTPS 解析，重新开始抓包后绕过生效。", true)
            }
            Section("作用范围", effective.summary)
            Box(Modifier.gutter()) {
                Segments(
                    listOf("跟随当前抓包目标", "自定义应用范围"),
                    if (config.followCaptureApps) 0 else 1,
                ) { idx ->
                    if (idx == 0) onToggleFollowCapture(true) else onPickCustomScope()
                }
            }
            if (!config.followCaptureApps) {
                InfoRow("自定义范围", config.customApps.summary, color = Active, click = onPickCustomScope)
            }
            if (effective.mode == AppMode.INCLUDE && effective.packages.isEmpty()) {
                Note("当前指定应用为空，不会对任何应用生效。", true)
            }

            if (stalePkgs.isNotEmpty()) {
                val firstPkg = stalePkgs.first()
                val staleText = when {
                    unhookedPkgs.isNotEmpty() && configChangedPkgs.isNotEmpty() ->
                        "目标应用需要重启后生效（${unhookedPkgs.joinToString("、")} 在开启或选中前已启动；${configChangedPkgs.joinToString("、")} 绕过层配置已变更）。"
                    unhookedPkgs.isNotEmpty() ->
                        "目标应用需要重启后生效（${unhookedPkgs.joinToString("、")} 在开启或选中前已启动）。"
                    else ->
                        "绕过层配置已变更，需重启目标应用后生效（${configChangedPkgs.joinToString("、")}）。"
                }
                Notice(
                    text = staleText,
                    tone = Tone.GOLD,
                    icon = Glyph.ListRestart,
                )
                Act(
                    if (stalePkgs.size == 1) "重启目标应用（$firstPkg）" else "重启目标应用（$firstPkg 等 ${stalePkgs.size} 个）",
                    Modifier.gutter().fillMaxWidth(),
                    Style.Alt,
                    icon = Glyph.RotateCcw,
                ) { onRestartPackage(firstPkg) }
                Gap(6)
            }

            if (status?.javaDegraded == true && config.enableJava) {
                Notice(
                    text = "当前系统仅启用底层绕过，应用层暂不可用（${status.degradedJavaPackages.joinToString("、")} 已自动降级，不影响应用启动）。",
                    tone = Tone.GOLD,
                    icon = Glyph.ShieldAlert,
                )
            }

            val ipcDegradedPkgs = status
                ?.ipcDegradedPackages(effective, config.enabled)
                .orEmpty()
                .filterNot { it in stalePkgs }
            if (ipcDegradedPkgs.isNotEmpty()) {
                val firstIpcPkg = ipcDegradedPkgs.first()
                Notice(
                    text = "后台通信连接已断开（${ipcDegradedPkgs.joinToString("、")}），静态 TLS、宽容模式与密钥热刷新已降级，重启目标应用即可恢复。",
                    tone = Tone.GOLD,
                    icon = Glyph.ShieldAlert,
                )
                Act(
                    if (ipcDegradedPkgs.size == 1) "重启以恢复连接（$firstIpcPkg）" else "重启以恢复连接（$firstIpcPkg 等 ${ipcDegradedPkgs.size} 个）",
                    Modifier.gutter().fillMaxWidth(),
                    Style.Alt,
                    icon = Glyph.RotateCcw,
                ) { onRestartPackage(firstIpcPkg) }
                Gap(6)
            }

            val tripped = status?.trippedBreakers.orEmpty()
            if (tripped.isNotEmpty()) {
                for (entry in tripped) {
                    Notice(
                        text = "已自动熔断跳过 ${entry.pkg}（${entry.reasonLabel}），以防止应用闪退。",
                        tone = Tone.RED,
                        icon = Glyph.ShieldAlert,
                    )
                    InfoRow("重置熔断 · ${entry.pkg}", "重置", color = Active) {
                        onResetBreaker(entry.pkg)
                    }
                }
            }

            HLine(
                Modifier.fillMaxWidth().clickable { showAdvanced = !showAdvanced }.gutter().heightIn(min = 50.dp)
            ) {
                Label("高级选项", Modifier.weight(1f), 14, Body)
                IconLine(if (showAdvanced) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 16)
            }
            if (showAdvanced) {
                Section("放行策略")
                Box(Modifier.gutter()) {
                    Segments(
                        listOf("仅放行本机证书", "宽容模式"),
                        if (config.mode == UnpinPolicyMode.CA_BOUND) 0 else 1,
                    ) { idx ->
                        onSelectMode(if (idx == 0) UnpinPolicyMode.CA_BOUND else UnpinPolicyMode.PERMISSIVE)
                    }
                }
                Note(
                    if (config.mode == UnpinPolicyMode.CA_BOUND)
                        "使用单会话 256 位随机密钥 HMAC-SHA256 认证与真实上游证书链回放，停止抓包后立即密码学失效，公网连接校验完全不受影响。"
                    else
                        "宽容模式仅在 AxiomCap 抓包租约有效期间临时生效，用于排查特殊握手问题。",
                    warning = config.mode == UnpinPolicyMode.PERMISSIVE,
                )
                HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 52.dp)) {
                    Column(Modifier.weight(1f)) {
                        Label("底层绕过（BoringSSL / OpenSSL / MbedTLS / WolfSSL）", size = 14)
                        Label("覆盖系统 Conscrypt、libcurl 握手后证书回放及常见原生 TLS 库", size = 12, color = Muted)
                    }
                    Toggle(config.enableNative, "底层绕过", change = onToggleNative)
                }
                DividerLine()
                HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 52.dp)) {
                    Column(Modifier.weight(1f)) {
                        Label("Flutter 及静态 TLS 绕过", size = 14)
                        Label("覆盖 64 位 libflutter.so 及静态链接 BoringSSL，唯一特征匹配且抓包进行中时生效", size = 12, color = Muted)
                    }
                    Toggle(config.enableFlutter, "Flutter 及静态 TLS 绕过", change = onToggleFlutter)
                }
                DividerLine()
                HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 52.dp)) {
                    Column(Modifier.weight(1f)) {
                        Label("应用层绕过（Conscrypt 回放 / Provider / Cronet / WebView）", size = 14)
                        Label("通过代理协同上游证书回放与标准 java.security.Provider 覆盖 OkHttp、自定义校验、Cronet 与 WebView", size = 12, color = Muted)
                    }
                    Toggle(config.enableJava, "应用层绕过", change = onToggleJava)
                }
                if (tripped.isNotEmpty()) {
                    InfoRow("熔断记录", "重置全部（${tripped.size}）", color = Active) {
                        onResetBreaker("ALL")
                    }
                }
            }
        }
        Gap(8)
    }

    Act("导出证书固定绕过模块", Modifier.gutter().fillMaxWidth(), Style.Alt, !saving) {
        onExportModule()
    }
    Note("导出独立的 axiomcap-unpin.zip（不含证书，仅需刷入一次）。与系统证书模块互不影响，可随时在 Magisk / KernelSU / APatch 中单独停用或卸载。")
}

@Composable
private fun CertificateDetails(state: CertificateStatus?, checking: Boolean, recheck: () -> Unit) {
    val ca = state?.ca
    val location = state?.location
    val status = when {
        checking || state == null -> "检测中…"
        location == CaLocation.ABSENT -> "未安装抓包证书"
        else -> state.location.title
    }
    HLine(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp)) {
        Label(status, Modifier.weight(1f), size = 15, bold = true)
        Link("重新检测", click = recheck)
    }
    if (ca == null) {
        Note("首次导出时生成证书，有效期 99 年。导出的文件不含私钥。")
    }
    ca?.let {
        val now = System.currentTimeMillis()
        val expiry = it.certificate.notAfter.time
        val expired = expiry <= now
        val future = it.certificate.notBefore.time > now
        val date = stamp(expiry, "yyyy-MM-dd HH:mm")
        val advice =
            when {
                future -> "证书尚未生效，请检查系统时间。"
                expired -> "已于 $date 过期，请重新导出并安装。"
                location == CaLocation.USER -> "仅用户证书，目标应用可能不信任。有效期至 $date"
                location == CaLocation.DIFFERENT -> "请更新已安装的证书。当前证书有效期至 $date"
                else -> "有效期至 $date"
            }
        Label(advice, Modifier.gutter(), 13, color = if (expired || future) Danger else Muted)
        if (it.legacyLifetime && !expired && !future) Note("重新导出并安装，即可换用有效期为 99 年的证书。")
        if (it.legacySubject && !expired && !future) Note("重新导出并安装，即可换用 AxiomCapCa 证书。")
        Gap(5)
        HLine(Modifier.gutter()) {
            Label("SHA-256", size = 12, color = Muted)
            SelectionContainer {
                Label(
                    it.fingerprint.chunked(32).joinToString("\n"),
                    size = 12,
                    color = Body,
                    mono = true,
                )
            }
        }
        Gap(14)
    }
}

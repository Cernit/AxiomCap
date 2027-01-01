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
        certificate == null -> uiText(R.string.checking_capture_certificate)
        debug && captureSetup.https != https -> uiText(R.string.certificate_status_changed_restart_capture_to)
        httpsPolicy.bypass -> uiText(R.string.all_traffic_passes_through_only_connection)
        https -> uiText(R.string.certificate_ready_new_connections_require_app)
        else -> uiText(R.string.encrypted_https_passthrough_shows_connection_details)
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
                                checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { uiText(R.string.cant_write_file) }
                                    .use { it.write(bytes) }
                            }
                        }
                        CertificateExportKind.CA_MODULE -> {
                            AxiomCapCa.export { ca ->
                                val bytes = ca.caModule(app)
                                checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { uiText(R.string.cant_write_file) }
                                    .use { it.write(bytes) }
                            }
                        }
                        CertificateExportKind.UNPIN_MODULE -> {
                            val bytes = UnpinManager.buildModule(app)
                            checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { uiText(R.string.cant_write_file) }
                                .use { it.write(bytes) }
                        }
                    }
                }
                result = Result.success(
                    when (kind) {
                        CertificateExportKind.CRT -> uiText(R.string.exported_axiomcapca_public_certificate_crt)
                        CertificateExportKind.CA_MODULE -> uiText(R.string.exported_system_ca_module_v, AxiomCapCa.CA_MODULE_VERSION)
                        CertificateExportKind.UNPIN_MODULE -> uiText(R.string.exported_pinning_module_v, UnpinManager.UNPIN_MODULE_VERSION)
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
            if (it.isFailure) Note(uiText(R.string.export_failed, it.exceptionOrNull()?.message.orEmpty()), true)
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
    val policy = app.httpsPolicy
    if (!policy.bypass) {
        DividerLine()
        HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 52.dp)) {
            Label(uiText(R.string.auto_passthrough_rejected_tls), Modifier.weight(1f), size = 15, bold = true)
            Toggle(
                checked = policy.autoBypass,
                desc = uiText(R.string.auto_passthrough_rejected_tls),
                enabled = !app.busy && !app.workspace.saving,
            ) { enabled ->
                app.work {
                    runCatching {
                        app.updateHttpsPolicy(app.httpsPolicy.copy(autoBypass = enabled))
                    }.onFailure {
                        app.message = it.message ?: uiText(R.string.couldnt_save_settings)
                    }
                }
            }
        }
        Note(uiText(R.string.auto_passthrough_rejected_tls_note))
    }
    DividerLine()
    Column(Modifier.heightIn(min = 124.dp)) {
        CertificateDetails(app.certificate, checking, ::recheck)
    }
    exporter.Feedback()
    Act(uiText(R.string.export_ca_certificate), Modifier.gutter().fillMaxWidth(), Style.Alt, !exporter.saving) {
        crt.launch("axiomcap-ca.crt")
    }
    Gap(8)
    Act(uiText(R.string.export_system_ca_module), Modifier.gutter().fillMaxWidth(), Style.Alt, !exporter.saving) {
        caZip.launch("axiomcap-ca.zip")
    }
    Note(uiText(R.string.the_crt_is_a_user_ca))
}

@Composable
internal fun UnpinSheet(app: CapApp, close: () -> Unit) {
    Sheet(Feature.UNPIN.title, close) { UnpinSettings(app) }
}

@Composable
private fun UnpinSettings(app: CapApp) {
    var confirmEnable by remember { mutableStateOf(false) }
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
                app.message = res.exceptionOrNull()?.message ?: uiText(R.string.couldnt_sync_pinning_settings)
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
            if (mode != unpin.config.mode) {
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
                    app.message = uiText(R.string.stopped_reopen_to_load_the_latest, pkg)
                    unpin.probeStatus(effectiveApps.packages)
                } else {
                    app.message = r.exceptionOrNull()?.message ?: uiText(R.string.app_restart_failed)
                }
            }
        },
        onResetBreaker = { target ->
            app.work {
                val r = unpin.resetBreaker(target)
                if (r.isSuccess) {
                    app.message = if (target == "ALL") uiText(R.string.all_circuit_breakers_reset) else uiText(R.string.circuit_breaker_reset_for, target)
                    unpin.probeStatus(effectiveApps.packages)
                } else {
                    app.message = r.exceptionOrNull()?.message ?: uiText(R.string.reset_failed)
                }
            }
        },
    )
    Gap(6)

    if (confirmEnable) {
        val scopeLabel = effectiveApps.summary
        Confirm(
            title = uiText(R.string.enable_pinning_bypass),
            detail = uiText(R.string.only_for_apps_authorized_for_testing, scopeLabel),
            yes = uiText(R.string.certificatesettings_confirm),
            close = { confirmEnable = false },
        ) {
            saveUnpin(unpin.config.copy(enabled = true))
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

    Section(uiText(R.string.zygisk_module)) {
        Link(uiText(R.string.check_again), click = onRecheck)
    }

    when {
        checking && status == null -> Note(uiText(R.string.checking_root_and_zygisk_module_status))
        state == UnpinModuleState.NO_ROOT -> {
            Note(uiText(R.string.optional_module_for_apps_using_certificate))
            val err = status?.error.orEmpty()
            if (err.isNotBlank()) Note(err, true)
        }
        state == UnpinModuleState.PROBE_FAILED -> {
            val detail = status?.error?.takeIf { it.isNotBlank() } ?: uiText(R.string.root_unavailable_or_operation_failed)
            Notice(
                text = uiText(R.string.module_check_failed_check_root_authorization, detail),
                tone = Tone.GOLD,
                icon = Glyph.ShieldAlert,
            )
        }
        state == UnpinModuleState.NOT_INSTALLED -> {
            Notice(
                text = uiText(R.string.optional_pinning_module_not_detected_the),
                tone = Tone.NEUTRAL,
                icon = Glyph.Package,
            )
        }
        state == UnpinModuleState.ZYGISK_MISSING -> {
            Notice(
                text = uiText(R.string.module_installed_zygisk_unavailable_check_your),
                tone = Tone.GOLD,
                icon = Glyph.ShieldAlert,
            )
        }
        state == UnpinModuleState.OUTDATED -> {
            val oldVer = status?.installedVersion?.ifBlank { uiText(R.string.older_version) } ?: uiText(R.string.older_version)
            Notice(
                text = uiText(R.string.outdated_module_v_updating_the_separate, oldVer, UnpinManager.UNPIN_MODULE_VERSION),
                tone = Tone.GOLD,
                icon = Glyph.Upload,
            )
        }
        state == UnpinModuleState.READY -> {
            Notice(
                text = uiText(R.string.module_ready, versionText) + if (status?.zygiskAlive == true) uiText(R.string.zygisk_connected) else uiText(R.string.waiting_for_target_app),
                tone = Tone.GREEN,
                icon = Glyph.ShieldCheck,
            )
        }
    }

    if (syncIssue.isNotBlank()) Note(syncIssue, true)

    if (state == UnpinModuleState.READY) {
        val effective = config.effectiveApps(captureApps)
        val scopeState = config.scopeState(effective)
        val effectiveEnabled = config.isEffectivelyEnabled(effective)
        val currentGen = maxOf(config.generation, status?.configGeneration ?: 0L)
        val staleByReason = status?.classifyStalePackages(
            targetPackages = effective.packages,
            currentGen = currentGen,
            enabled = effectiveEnabled,
        ).orEmpty()
        val unhookedPkgs = staleByReason[StaleReason.UNHOOKED].orEmpty()
        val configChangedPkgs = staleByReason[StaleReason.CONFIG_CHANGED].orEmpty()
        val stalePkgs = (unhookedPkgs + configChangedPkgs).distinct().sorted()

        HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 56.dp)) {
            Column(Modifier.weight(1f)) {
                Label(uiText(R.string.certificate_pinning_bypass), size = 15, bold = true)
                Gap(2)
                Label(
                    when {
                        !config.enabled -> uiText(R.string.off_by_default_unloaded_for_unselected)
                        effectiveEnabled -> uiText(R.string.on, config.mode.label)
                        else -> uiText(R.string.on_over_app_limit, UnpinConfig.MAX_ACTIVE_APPS)
                    },
                    size = 13,
                    color = if (config.enabled && !effectiveEnabled) Gold else Muted,
                )
            }
            Toggle(config.enabled, uiText(R.string.certificate_pinning_bypass), enabled = !saving, change = onToggleEnabled)
        }
        DividerLine()

        if (config.enabled) {
            if (captureWithoutHttps) {
                Note(uiText(R.string.https_inspection_is_off_for_this), true)
            }
            Section(uiText(R.string.scope), effective.summary)
            Box(Modifier.gutter()) {
                Segments(
                    listOf(uiText(R.string.follow_current_targets), uiText(R.string.custom_app_selection)),
                    if (config.followCaptureApps) 0 else 1,
                ) { idx ->
                    if (idx == 0) onToggleFollowCapture(true) else onPickCustomScope()
                }
            }
            if (!config.followCaptureApps) {
                InfoRow(uiText(R.string.custom_scope), config.customApps.summary, color = Active, click = onPickCustomScope)
            }
            when (scopeState) {
                UnpinScopeState.ACTIVE -> Unit
                UnpinScopeState.EMPTY -> Note(uiText(R.string.no_apps_selected_this_setting_has), true)
                UnpinScopeState.ALL_BLOCKED, UnpinScopeState.EXCLUDE_BLOCKED, UnpinScopeState.TOO_MANY -> {
                    val limitText = when (scopeState) {
                        UnpinScopeState.ALL_BLOCKED -> uiText(R.string.unpin_limit_all_blocked, UnpinConfig.MAX_ACTIVE_APPS)
                        UnpinScopeState.EXCLUDE_BLOCKED -> uiText(R.string.unpin_limit_exclude_blocked, UnpinConfig.MAX_ACTIVE_APPS)
                        else -> uiText(
                            R.string.unpin_limit_too_many,
                            UnpinConfig.MAX_ACTIVE_APPS,
                            config.validTargetPackages(effective).size,
                        )
                    }
                    Notice(
                        text = limitText,
                        tone = Tone.GOLD,
                        icon = Glyph.ShieldAlert,
                        click = onPickCustomScope,
                    )
                    if (config.followCaptureApps) {
                        Act(
                            uiText(R.string.choose_up_to_unpin_apps, UnpinConfig.MAX_ACTIVE_APPS),
                            Modifier.gutter().fillMaxWidth(),
                            Style.Alt,
                        ) { onPickCustomScope() }
                        Gap(6)
                    }
                }
            }

            if (stalePkgs.isNotEmpty()) {
                val firstPkg = stalePkgs.first()
                val staleText = when {
                    unhookedPkgs.isNotEmpty() && configChangedPkgs.isNotEmpty() ->
                        uiText(R.string.target_apps_need_a_restart_started, unhookedPkgs.joinToString(uiText(R.string.list_separator)), configChangedPkgs.joinToString(uiText(R.string.list_separator)))
                    unhookedPkgs.isNotEmpty() ->
                        uiText(R.string.certificatesettings_target_apps_need_a_restart_started, unhookedPkgs.joinToString(uiText(R.string.list_separator)))
                    else ->
                        uiText(R.string.layer_settings_changed_restart_required_for, configChangedPkgs.joinToString(uiText(R.string.list_separator)))
                }
                Notice(
                    text = staleText,
                    tone = Tone.GOLD,
                    icon = Glyph.ListRestart,
                )
                Act(
                    if (stalePkgs.size == 1) uiText(R.string.restart_target_app, firstPkg) else uiText(R.string.restart_target_apps_including, firstPkg, stalePkgs.size),
                    Modifier.gutter().fillMaxWidth(),
                    Style.Alt,
                    icon = Glyph.RotateCcw,
                ) { onRestartPackage(firstPkg) }
                Gap(6)
            }

            if (status?.javaDegraded == true && config.enableJava) {
                Notice(
                    text = uiText(R.string.only_the_native_layer_is_available, status.degradedJavaPackages.joinToString(uiText(R.string.list_separator))),
                    tone = Tone.GOLD,
                    icon = Glyph.ShieldAlert,
                )
            }

            val ipcDegradedPkgs = status
                ?.ipcDegradedPackages(effective, effectiveEnabled)
                .orEmpty()
                .filterNot { it in stalePkgs }
            if (ipcDegradedPkgs.isNotEmpty()) {
                val firstIpcPkg = ipcDegradedPkgs.first()
                Notice(
                    text = uiText(R.string.background_connection_lost_static_tls_permissive, ipcDegradedPkgs.joinToString(uiText(R.string.list_separator))),
                    tone = Tone.GOLD,
                    icon = Glyph.ShieldAlert,
                )
                Act(
                    if (ipcDegradedPkgs.size == 1) uiText(R.string.restart_to_reconnect, firstIpcPkg) else uiText(R.string.restart_to_reconnect_including, firstIpcPkg, ipcDegradedPkgs.size),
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
                        text = uiText(R.string.skipped_automatically_to_prevent_a_crash, entry.pkg, entry.reasonLabel),
                        tone = Tone.RED,
                        icon = Glyph.ShieldAlert,
                    )
                    InfoRow(uiText(R.string.reset_circuit_breaker, entry.pkg), uiText(R.string.reset), color = Active) {
                        onResetBreaker(entry.pkg)
                    }
                }
            }

            HLine(
                Modifier.fillMaxWidth().clickable { showAdvanced = !showAdvanced }.gutter().heightIn(min = 50.dp)
            ) {
                Label(uiText(R.string.advanced), Modifier.weight(1f), 14, Body)
                IconLine(if (showAdvanced) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 16)
            }
            if (showAdvanced) {
                Section(uiText(R.string.certificate_policy))
                Box(Modifier.gutter()) {
                    Segments(
                        listOf(uiText(R.string.local_ca_only), uiText(R.string.permissive_mode)),
                        if (config.mode == UnpinPolicyMode.CA_BOUND) 0 else 1,
                    ) { idx ->
                        onSelectMode(if (idx == 0) UnpinPolicyMode.CA_BOUND else UnpinPolicyMode.PERMISSIVE)
                    }
                }
                Note(
                    if (config.mode == UnpinPolicyMode.CA_BOUND)
                        uiText(R.string.uses_per_session_bit_hmac_sha256)
                    else
                        uiText(R.string.permissive_mode_relaxes_verification_of_other),
                    warning = config.mode == UnpinPolicyMode.PERMISSIVE,
                )
                HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 52.dp)) {
                    Column(Modifier.weight(1f)) {
                        Label(uiText(R.string.native_layer_boringssl_openssl_mbedtls_wolfssl), size = 14)
                        Label(uiText(R.string.system_conscrypt_libcurl_certificate_replay_and), size = 12, color = Muted)
                    }
                    Toggle(config.enableNative, uiText(R.string.native_layer), change = onToggleNative)
                }
                DividerLine()
                HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 52.dp)) {
                    Column(Modifier.weight(1f)) {
                        Label(uiText(R.string.flutter_and_static_tls), size = 14)
                        Label(uiText(R.string.bit_libflutter_so_and_statically_linked), size = 12, color = Muted)
                    }
                    Toggle(config.enableFlutter, uiText(R.string.flutter_and_static_tls), change = onToggleFlutter)
                }
                DividerLine()
                HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 52.dp)) {
                    Column(Modifier.weight(1f)) {
                        Label(uiText(R.string.app_layer_conscrypt_provider_cronet_webview), size = 14)
                        Label(uiText(R.string.upstream_certificate_replay_and_standard_java), size = 12, color = Muted)
                    }
                    Toggle(config.enableJava, uiText(R.string.app_layer), change = onToggleJava)
                }
                if (tripped.isNotEmpty()) {
                    InfoRow(uiText(R.string.circuit_breaker_log), uiText(R.string.reset_all, tripped.size), color = Active) {
                        onResetBreaker("ALL")
                    }
                }
            }
        }
        Gap(8)
    }

    Act(uiText(R.string.export_pinning_module), Modifier.gutter().fillMaxWidth(), Style.Alt, !saving) {
        onExportModule()
    }
    Note(uiText(R.string.the_standalone_axiomcap_unpin_zip_excludes))
}

@Composable
private fun CertificateDetails(state: CertificateStatus?, checking: Boolean, recheck: () -> Unit) {
    val ca = state?.ca
    val location = state?.location
    val status = when {
        checking || state == null -> uiText(R.string.checking)
        location == CaLocation.ABSENT -> uiText(R.string.capture_certificate_missing)
        else -> state.location.title
    }
    HLine(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp)) {
        Label(status, Modifier.weight(1f), size = 15, bold = true)
        Link(uiText(R.string.check_again), click = recheck)
    }
    if (ca == null) {
        Note(uiText(R.string.a_certificate_valid_for_years_is))
    }
    ca?.let {
        val now = System.currentTimeMillis()
        val expiry = it.certificate.notAfter.time
        val expired = expiry <= now
        val future = it.certificate.notBefore.time > now
        val date = stamp(expiry, "yyyy-MM-dd HH:mm")
        val advice =
            when {
                future -> uiText(R.string.certificate_not_yet_valid_check_the)
                expired -> uiText(R.string.expired_on_export_and_install_again, date)
                location == CaLocation.USER -> uiText(R.string.user_certificate_only_target_apps_may, date)
                location == CaLocation.DIFFERENT -> uiText(R.string.update_the_installed_certificate_current_certificate, date)
                else -> uiText(R.string.valid_through, date)
            }
        Label(advice, Modifier.gutter(), 13, color = if (expired || future) Danger else Muted)
        if (it.legacyLifetime && !expired && !future) Note(uiText(R.string.export_and_install_again_to_use))
        if (it.legacySubject && !expired && !future) Note(uiText(R.string.export_and_install_again_to_switch))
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

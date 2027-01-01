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
    val autoBypass: Boolean = true,
) {
    val summary get() = when {
        bypass -> uiText(R.string.pass_through_all)
        only.isEmpty() && exclude.isEmpty() -> uiText(R.string.diagnosis_automatic)
        else -> (if (only.isEmpty()) uiText(R.string.diagnosis_automatic) else uiText(R.string.only, only.size)) + uiText(R.string.passthrough, exclude.size)
    }

    fun toJson() = json("Bypass" to bypass, "AutoBypass" to autoBypass, "Only" to JSONArray(only), "Exclude" to JSONArray(exclude))

    companion object {
        fun read(raw: String?) = if (raw == null) HttpsPolicy() else runCatching {
            val data = Json(raw)
            val policy = HttpsPolicy(
                bypass = data.getBoolean("Bypass"),
                only = data.getJSONArray("Only").pluginStrings(),
                exclude = data.getJSONArray("Exclude").pluginStrings(),
                autoBypass = data.optBoolean("AutoBypass", true),
            )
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
    InfoRow(uiText(R.string.https_inspection_scope), policy.summary, color = Active, icon = Glyph.ListFilter) { editing = !editing }
    if (!editing) return
    val revision = remember(policy) { app.workspace.revision("https") }
    var only by remember(policy) { mutableStateOf(policy.only.joinToString("\n")) }
    var exclude by remember(policy) { mutableStateOf(policy.exclude.joinToString("\n")) }
    var bypass by remember(policy) { mutableStateOf(policy.bypass) }
    var error by remember { mutableStateOf("") }
    Column(Modifier.gutter()) {
        Segments(listOf(uiText(R.string.inspect_by_domain), uiText(R.string.pass_through_all)), if (bypass) 1 else 0) { bypass = it == 1 }
    }
    if (!bypass) {
        Note(uiText(R.string.one_domain_per_line_example_test))
        Section(uiText(R.string.inspect_only_these_domains), uiText(R.string.leave_blank_for_all))
        Entry(only, Modifier.fillMaxWidth().gutter(), "api.example.test", true, description = uiText(R.string.domains_to_inspect), minRows = 2) {
            if (it.length <= 32768) only = it
        }
        Section(uiText(R.string.always_pass_through), uiText(R.string.exclusions_first))
        Entry(exclude, Modifier.fillMaxWidth().gutter(), "*.example.test", true, description = uiText(R.string.passthrough_domains), minRows = 2) {
            if (it.length <= 32768) exclude = it
        }
    }
    Note(uiText(R.string.shared_by_all_targets_applies_only))
    if (error.isNotEmpty()) Note(error, true)
    HLine(Modifier.gutter().padding(bottom = 12.dp)) {
        Act(uiText(R.string.cancel), Modifier.weight(1f), Style.Alt) { editing = false }
        Act(uiText(R.string.save_scope), Modifier.weight(1.5f), enabled = !app.busy) {
            runCatching {
                val next = if (bypass) policy.copy(bypass = true)
                    else policy.copy(bypass = false, only = HttpsPolicy.parseLines(only), exclude = HttpsPolicy.parseLines(exclude))
                app.updateHttpsPolicy(next, revision)
            }.onSuccess { editing = false }.onFailure { error = it.message ?: uiText(R.string.check_domains) }
        }
    }
}

private val reasons get() = linkedMapOf(
    "handshake" to (uiText(R.string.inspection_handshake_failed) to uiText(R.string.check_app_trust_and_protocol_support)),
    "auto_bypass" to (uiText(R.string.auto_passthrough_reason) to uiText(R.string.auto_passthrough_reason_detail)),
    "ca" to (uiText(R.string.capture_certificate_unavailable) to uiText(R.string.no_certificate_was_available_at_capture)),
    "owner" to (uiText(R.string.unknown_app_owner) to uiText(R.string.socket_owner_unavailable_encrypted_passthrough_retained)),
    "sni" to (uiText(R.string.no_valid_server_name) to uiText(R.string.handshake_lacked_a_usable_domain_for)),
    "alpn" to (uiText(R.string.no_supported_protocol) to uiText(R.string.no_supported_http_protocol_offered_original)),
    "scope" to (uiText(R.string.outside_inspection_scope) to uiText(R.string.domain_outside_the_current_inspection_list)),
    "excluded" to (uiText(R.string.excluded_domain) to uiText(R.string.encrypted_passthrough_per_https_settings)),
    "bypass" to (uiText(R.string.all_traffic_set_to_passthrough) to uiText(R.string.https_inspection_skipped_for_this_connection)),
    "target" to (uiText(R.string.outside_selected_apps) to uiText(R.string.socket_owner_differs_from_target)),
)

// A historical result describes this exchange, independently of today's policy.
@Composable
internal fun HttpsResult(x: Json) {
    val reason = x.str("TLSReason")
    val (label, color) = when {
        reason == "handshake" -> uiText(R.string.handshake_failed) to Danger
        reason == "auto_bypass" -> uiText(R.string.auto_passthrough_reason) to Gold
        reason in reasons || reason == "readonly" -> uiText(R.string.encrypted_passthrough) to Muted
        reason.isNotBlank() -> uiText(R.string.unparsed) to Muted
        !x.str("Protocol").startsWith("HTTPS/") || x.isNull("Request") -> return
        x.str("Source") in listOf(HAR_SOURCE, JSON_SOURCE, "离线明文") -> uiText(R.string.plain_text_imported) to Body
        x.isReplay() -> return
        x.optBoolean("ReadOnly") -> uiText(R.string.passive_reconstruction) to Green
        else -> uiText(R.string.diagnosis_parsed) to Green
    }
    InfoRow(uiText(R.string.https_inspection), label, color = color)
    reasons[reason]?.let { Note(it.first + " · " + it.second, reason == "handshake") }
}

internal fun Json.passthroughHost(policy: HttpsPolicy): String? {
    if (policy.bypass || optBoolean("ReadOnly") || isReplay() ||
        str("Source") in listOf(HAR_SOURCE, JSON_SOURCE, "离线明文") ||
        !str("Protocol").startsWith("HTTPS/") && str("TLSReason") !in reasons) return null
    val host = str("Host").lowercase().removeSuffix(".")
    if (host.isBlank() || InetAddresses.isNumericAddress(host) ||
        policy.exclude.any { it == host || it.startsWith("*.") && host.endsWith(it.drop(1)) }) return null
    return host
}

@Composable
internal fun ConfirmPassthrough(app: CapApp, host: String, close: () -> Unit) {
    Confirm(uiText(R.string.diagnosis_pass_through_this_domain), uiText(R.string.new_connections_from_all_apps_to, host), uiText(R.string.add_to_passthrough), close) {
        app.work {
            app.updateHttpsPolicy(app.httpsPolicy.copy(exclude = app.httpsPolicy.exclude + host))
            app.message = uiText(R.string.added_applies_on_reconnect)
        }
    }
}

@Composable
internal fun DiagnosisPage(nav: WorkspaceNavigator) {
    val app = nav.app
    val session = app.viewedSession
    val loaded = app.viewedRows
    val groups = remember(loaded) { app.analysis(loaded).diagnosis() }
        ?: return Page(uiText(R.string.capture_diagnostics), nav::back) { Note(ANALYSIS_EXPIRED, true) }
    val rows = groups["captured"].orEmpty()
    val current = session.isNotEmpty() && app.session == session
    val live = current && app.debug
    val setup = if (current) app.captureSetup else app.setup
    val parsed = groups["parsed"].orEmpty()
    val tls = groups["tls"].orEmpty()
    val handshake = groups["handshake"].orEmpty().size
    val autoBypass = groups["auto_bypass"].orEmpty()
    val incomplete = groups["partial"].orEmpty()
    val unpin = app.unpin
    val effectiveUnpinApps = unpin.config.effectiveApps(setup.apps)
    LaunchedEffect(session, handshake, autoBypass.size) {
        if (current && setup.capabilities.controlsTraffic && (unpin.config.enabled || handshake > 0 || autoBypass.isNotEmpty())) {
            unpin.probeStatus(effectiveUnpinApps.packages)
        }
    }
    fun preview(group: List<Json>) {
        val refs = group.map { PreviewRef(it.str("ID"), initialTab = 0) }
        if (refs.isNotEmpty()) app.previewInOrder(refs.first(), refs)
    }
    Page(uiText(R.string.capture_diagnostics), nav::back) {
        LazyColumn {
            if (current) item {
                Section(setup.backendLabel, if (live) uiText(R.string.capturing) else uiText(R.string.stopped))
                InfoRow(uiText(R.string.capture_target), setup.scope)
                if (setup.capabilities.controlsTraffic) {
                    InfoRow(uiText(R.string.certificate_at_start), if (setup.https) uiText(R.string.ready_for_in_scope_inspection) else uiText(R.string.not_ready), icon = Glyph.LockKeyhole) { nav.push(WorkspacePage.CERTIFICATE) }
                    InfoRow(uiText(R.string.current_https_scope), app.httpsPolicy.summary, color = Active) { nav.push(WorkspacePage.CERTIFICATE) }
                    if (live) app.rootCoverage?.let { paths ->
                        if (paths.status.isNotBlank()) Note(paths.status, true)
                        app.rootTraffic?.let { traffic ->
                            if (paths.tcp4.forwarded) InfoRow("IPv4 TCP · ${paths.tcp4.label}", traffic.ipv4.summary)
                            if (paths.tcp6.forwarded) InfoRow("IPv6 TCP · ${paths.tcp6.label}", traffic.ipv6.summary)
                            if (paths.tcp) Note(uiText(R.string.counts_app_to_proxy_connections_syn))
                            if (paths.udp4.forwarded) InfoRow("IPv4 UDP · ${paths.udp4.label}", traffic.udp4.summary)
                            if (paths.udp6.forwarded) InfoRow("IPv6 UDP · ${paths.udp6.label}", traffic.udp6.summary)
                            if (paths.udp) Note(uiText(R.string.udp_counts_datagrams_between_the_engine))
                            if (traffic.warning.isNotBlank()) Note(traffic.warning, true)
                        }
                    }
                } else {
                    Note(uiText(R.string.passive_mode_shows_reconstructed_http_only, app.skippedEvents))
                }
            }
            item {
                Section(uiText(R.string.loaded_capture_records), uiText(R.string.count_records, rows.size))
                Metrics(uiText(R.string.http_requests) to parsed.size.toString(), uiText(R.string.encrypted_passthrough) to (tls.size - handshake).toString(), uiText(R.string.handshake_failed) to handshake.toString())
                Note(uiText(R.string.based_on_the_loaded_session_excluding))
                if (live && rows.isEmpty())
                    Note(uiText(R.string.check_the_target_and_network_then), true)
                if (current && app.dropped > 0) Note(uiText(R.string.session_records_no_longer_in_memory, app.dropped), true)
                if (app.filteredRows.size < loaded.size) Note(uiText(R.string.records_hidden_by_current_filters, loaded.size - app.filteredRows.size))
            }
            if (autoBypass.isNotEmpty()) item {
                Section(uiText(R.string.auto_passthrough_reason), uiText(R.string.count_records, autoBypass.size))
                Notice(
                    text = if (parsed.isEmpty()) {
                        uiText(R.string.auto_passthrough_no_parsed_notice, autoBypass.size)
                    } else {
                        uiText(R.string.auto_passthrough_mixed_notice, autoBypass.size)
                    },
                    tone = Tone.GOLD,
                    icon = Glyph.ShieldAlert,
                    click = { preview(autoBypass) },
                )
                if (live && setup.capabilities.controlsTraffic) {
                    InfoRow(uiText(R.string.clear_auto_passthrough_and_retry), uiText(R.string.reset), color = Active, icon = Glyph.RotateCcw) {
                        app.work {
                            app.clearAutoBypass()
                            app.message = uiText(R.string.auto_passthrough_cleared_retry_hint)
                        }
                    }
                }
                if (current && setup.capabilities.controlsTraffic) {
                    InfoRow(uiText(R.string.https_inspection_scope), app.httpsPolicy.summary, color = Active, icon = Glyph.LockKeyhole) {
                        nav.push(WorkspacePage.CERTIFICATE)
                    }
                    InfoRow(
                        uiText(R.string.pinning_bypass),
                        when {
                            !unpin.config.enabled -> uiText(R.string.off)
                            unpin.config.isScopeAllowed(effectiveUnpinApps) -> uiText(R.string.on, unpin.config.mode.label)
                            else -> uiText(R.string.on_over_app_limit, UnpinConfig.MAX_ACTIVE_APPS)
                        },
                        color = Active,
                        icon = Glyph.ShieldCheck,
                    ) {
                        nav.push(WorkspacePage.UNPIN)
                    }
                }
            }
            if (current && setup.capabilities.controlsTraffic) {
                val uStatus = unpin.status
                val effectiveUnpinEnabled = unpin.config.isEffectivelyEnabled(effectiveUnpinApps)
                val tripped = uStatus?.trippedBreakers.orEmpty()
                val stalePkgs = uStatus?.staleRunningPackages(
                    effectiveUnpinApps.packages,
                    maxOf(unpin.config.generation, uStatus.configGeneration),
                    effectiveUnpinEnabled,
                ).orEmpty()
                val hasPinningContext = handshake > 0 || (uStatus != null &&
                    (uStatus.totalBypassHits > 0 || tripped.isNotEmpty() || uStatus.totalFlutterMiss > 0 || uStatus.javaDegraded))
                if (hasPinningContext) item {
                    Section(uiText(R.string.pinning_diagnostics))
                    if (uStatus != null && uStatus.totalBypassHits > 0) {
                        Metrics(
                            uiText(R.string.native_approvals) to uStatus.totalNativeBypass.toString(),
                            uiText(R.string.static_tls_approvals) to uStatus.totalFlutterBypass.toString(),
                            uiText(R.string.app_layer_approvals) to uStatus.totalJavaBypass.toString(),
                        )
                    }
                    when {
                        tripped.isNotEmpty() -> {
                            val first = tripped.first()
                            Notice(
                                text = uiText(R.string.circuit_breaker_triggered_for_module_skipped, first.pkg, first.reasonLabel),
                                tone = Tone.RED,
                                icon = Glyph.ShieldAlert,
                            )
                            InfoRow(uiText(R.string.reset_and_retry), first.pkg, color = Active) {
                                app.work {
                                    unpin.resetBreaker(first.pkg)
                                    unpin.probeStatus(effectiveUnpinApps.packages)
                                }
                            }
                        }
                        handshake > 0 && (!unpin.config.enabled || uStatus?.state != UnpinModuleState.READY) -> {
                            val detail = if (uStatus?.state == UnpinModuleState.PROBE_FAILED && uStatus.error.isNotBlank()) {
                                uiText(R.string.handshake_failures_module_check_failed_review, handshake, uStatus.error)
                            } else {
                                uiText(R.string.handshake_failures_for_apps_with_certificate, handshake)
                            }
                            Notice(
                                text = detail,
                                tone = Tone.GOLD,
                                icon = Glyph.ShieldAlert,
                                click = { nav.push(WorkspacePage.UNPIN) },
                            )
                        }
                        handshake > 0 && unpin.config.enabled && uStatus?.state == UnpinModuleState.READY && !effectiveUnpinEnabled -> {
                            Notice(
                                text = uiText(R.string.handshake_failures_unpin_over_limit, handshake, UnpinConfig.MAX_ACTIVE_APPS),
                                tone = Tone.GOLD,
                                icon = Glyph.ShieldAlert,
                                click = { nav.push(WorkspacePage.UNPIN) },
                            )
                        }
                        handshake > 0 && stalePkgs.isNotEmpty() -> {
                            val pkg = stalePkgs.first()
                            Notice(
                                text = uiText(R.string.target_started_before_activation_and_is, pkg),
                                tone = Tone.GOLD,
                                icon = Glyph.ListRestart,
                            )
                            InfoRow(uiText(R.string.diagnosis_restart_target_app), pkg, color = Active) {
                                app.work {
                                    val r = unpin.restartApp(pkg)
                                    if (r.isSuccess) app.message = uiText(R.string.stopped_reopen_to_test, pkg)
                                    unpin.probeStatus(effectiveUnpinApps.packages)
                                }
                            }
                        }
                        handshake > 0 && uStatus != null && uStatus.javaDegraded -> {
                            Notice(
                                text = uiText(R.string.diagnosis_only_the_native_layer_is_available),
                                tone = Tone.GOLD,
                                icon = Glyph.ShieldAlert,
                                click = { nav.push(WorkspacePage.UNPIN) },
                            )
                        }
                        handshake > 0 && uStatus != null && (uStatus.totalNativeBypass > 0 || uStatus.totalFlutterBypass > 0) -> {
                            val detail = if (!unpin.config.enableJava) {
                                uiText(R.string.native_verification_passed_but_the_connection)
                            } else {
                                uiText(R.string.connection_closed_after_native_verification_possible)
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
                        Note(uiText(R.string.diagnosis_only_the_native_layer_is_available_value), true)
                    }
                    if (uStatus != null && uStatus.totalFlutterMiss > 0) {
                        Note(uiText(R.string.static_boringssl_match_was_ambiguous_skipped), true)
                    }
                    if (uStatus != null && uStatus.totalCaMismatch > 0) {
                        Note(uiText(R.string.local_ca_policy_rejected_requests_involving, uStatus.totalCaMismatch))
                    }
                }
            }
            items(reasons.keys.toList()) { key ->
                val group = groups[key].orEmpty()
                if (group.isNotEmpty()) {
                    val reason = reasons.getValue(key)
                    InfoRow(reason.first, uiText(R.string.count_records, group.size), color = if (key == "handshake" || key == "auto_bypass") Gold else Active) { preview(group) }
                    Note(reason.second)
                }
            }
            item {
                Section(uiText(R.string.diagnosis_record_details), uiText(R.string.tap_to_browse))
                for ((title, group) in listOf(
                    uiText(R.string.inspected_https) to groups["https"].orEmpty(),
                    uiText(R.string.parsed_plain_http) to groups["http"].orEmpty(),
                    uiText(R.string.connection_or_upstream_errors) to groups["failure"].orEmpty(),
                    uiText(R.string.app_unconfirmed) to groups["unknownApp"].orEmpty(),
                    uiText(R.string.truncated_or_incomplete) to incomplete,
                    uiText(R.string.breakpoint_or_extension_skipped) to groups["skipped"].orEmpty(),
                )) {
                    if (group.isNotEmpty()) InfoRow(title, uiText(R.string.count_records, group.size), color = Active) { preview(group) }
                }
                if (incomplete.isNotEmpty()) Note(uiText(R.string.streaming_preview_limits_and_interrupted_connections))
            }
        }
    }
}

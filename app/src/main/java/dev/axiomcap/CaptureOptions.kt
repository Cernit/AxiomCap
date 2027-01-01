package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun CapApp.optionsLabel(): String = buildList {
    add(budgetLabel(recordingOptions.budgetMiB))
    if (packetTarget.isNotEmpty()) add(uiText(R.string.raw_packets))
    if (floatingControls && rememberOverlayAccess(this@optionsLabel)) add(uiText(R.string.floating_controls))
}.joinToString(" · ")

@Composable
internal fun UnpinSetting(nav: WorkspaceNavigator, tall: Boolean = false) {
    val unpin = nav.app.unpin
    val activeApps = if (nav.app.debug) nav.app.captureSetup.apps else nav.app.methodSetup.apps
    val effective = unpin.config.effectiveApps(activeApps)
    val (status, color) = when {
        unpin.checking -> uiText(R.string.checking) to Muted
        unpin.syncIssue.isNotBlank() -> uiText(R.string.sync_failed) to Gold
        else -> when (unpin.status?.state) {
            UnpinModuleState.PROBE_FAILED -> uiText(R.string.check_failed) to Gold
            UnpinModuleState.NOT_INSTALLED -> uiText(R.string.not_installed) to Muted
            UnpinModuleState.OUTDATED -> uiText(R.string.update_needed) to Gold
            UnpinModuleState.ZYGISK_MISSING -> uiText(R.string.not_ready) to Muted
            UnpinModuleState.NO_ROOT -> uiText(R.string.no_root) to Muted
            UnpinModuleState.READY, null -> when {
                !unpin.config.enabled -> uiText(R.string.disabled) to Muted
                !unpin.config.isScopeAllowed(effective) -> uiText(R.string.over_app_limit) to Gold
                else -> uiText(R.string.enabled) to Green
            }
        }
    }
    Setting(
        Feature.UNPIN.title, Feature.UNPIN.icon, status,
        if (tall) uiText(R.string.requires_root_and_zygisk) else "", tall = tall, valueColor = color,
    ) { nav.push(WorkspacePage.UNPIN) }
}

@Composable
internal fun CaptureOptions(nav: WorkspaceNavigator, close: () -> Unit) {
    val app = nav.app
    var recording by rememberSaveable { mutableStateOf(false) }
    if (recording) RecordingSettings(app) { recording = false }
    else Sheet(Feature.OPTIONS.title, close, footer = {
        Box(Modifier.gutter().padding(vertical = 10.dp)) {
            Act(uiText(R.string.done), Modifier.fillMaxWidth(), click = close)
        }
    }) {
        val setup = app.methodSetup
        if (nav.hasCapture) {
            Setting(uiText(R.string.capture_method), Glyph.Network, setup.backendLabel, if (app.reviewing) uiText(R.string.applies_to_the_next_capture) else "") {
                nav.push(WorkspacePage.METHOD)
            }
            DividerLine()
            if (setup.capabilities.controlsTraffic) {
                val https = if (setup.https && !app.httpsPolicy.bypass) uiText(R.string.inspect_if_possible) else uiText(R.string.encrypted_passthrough)
                Setting(Feature.HTTPS.title, Feature.HTTPS.icon, https) { nav.push(WorkspacePage.CERTIFICATE) }
                DividerLine()
                UnpinSetting(nav)
                DividerLine()
            }
        }
        Setting(uiText(R.string.record_storage), Glyph.Database, app.recordingOptions.label,
            if (app.debug) uiText(R.string.changes_apply_to_the_next_capture) else uiText(R.string.save_automatically_on_this_device)) { recording = true }
        if (!nav.hasCapture) {
            DividerLine()
            val eligible = app.setup.packetApp.isNotEmpty()
            val enabled = eligible && app.packetTarget == app.setup.target
            val description = uiText(R.string.mainly_for_games_may_use_significant)
            Setting(uiText(R.string.record_raw_tcp_udp_packets), Glyph.Activity,
                subtitle = if (eligible) description else uiText(R.string.packet_requirement, description),
                trailing = { Toggle(enabled, uiText(R.string.record_raw_packets), eligible && !app.busy, app::setPacketRecording) })
            if (app.setup.capabilities.controlsTraffic) {
                Note(uiText(R.string.tcp_streams_and_udp_datagrams_are))
            }
            if (enabled) {
                Note(uiText(R.string.next_capture_only))
                if (app.setup.capabilities == Backend.ROOT_PROXY) {
                    Note(uiText(R.string.tcp_and_udp_will_use_root))
                }
                LanAccessSetting(app, uiText(R.string.access_local_test_servers))
                ServerFirstPortSetting(app)
            }
        }
        if (app.debug) app.recordingStatus?.let { status ->
            InfoRow(uiText(R.string.written_so_far), status.label)
            if (status.warning.isNotBlank()) Note(status.warning, true)
        }
        Section(uiText(R.string.capture_permissions))
        CapturePermissionSettings(app)
        DividerLine()
        ShortcutOptions(app)
        if (setup.capabilities.supportsRate) {
            Setting(uiText(R.string.show_rate_chart), Glyph.Activity, trailing = {
                Toggle(app.showRate, uiText(R.string.show_rate_chart)) { app.setListDisplay(rate = it) }
            })
            DividerLine()
        }
        Setting(uiText(R.string.compact_list), Glyph.Rows3, trailing = {
            Toggle(app.compactRows, uiText(R.string.compact_list)) { app.setListDisplay(compact = it) }
        })
        if (app.viewedSession.isNotEmpty()) {
            DividerLine()
            Setting(uiText(R.string.capture_diagnostics), Glyph.Stethoscope) { nav.push(WorkspacePage.DIAGNOSIS) }
        }
    }
}

@Composable
private fun ServerFirstPortSetting(app: CapApp) {
    var expanded by rememberSaveable(app.packetTarget) { mutableStateOf(false) }
    val port = app.serverFirstPort
    val invalid = port.isNotEmpty() && port.validServerFirstPort() == null
    HLine(Modifier.fillMaxWidth().clickable(
        role = Role.Button, onClickLabel = if (expanded) uiText(R.string.collapse) else uiText(R.string.expand),
    ) { expanded = !expanded }.gutter().heightIn(min = 56.dp)) {
        Column(Modifier.weight(1f)) {
            Label(uiText(R.string.server_first_tcp_port), size = 15)
            Gap(2)
            Label(uiText(R.string.optional_leave_blank_if_unsure), size = 13, color = Muted)
        }
        if (!expanded && port.isNotEmpty()) {
            if (invalid) Label(uiText(R.string.invalid_port), color = Gold)
            else Label(port, color = Active, mono = true)
        }
        IconLine(if (expanded) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 16)
    }
    if (expanded) {
        Note(uiText(R.string.some_clients_wait_for_a_greeting))
        Entry(port, Modifier.fillMaxWidth().gutter(), uiText(R.string.server_tcp_port), mono = false,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)) {
            if (it.length <= 5 && it.all { c -> c in '0'..'9' }) app.serverFirstPort = it
        }
        if (invalid) Note(uiText(R.string.invalid_port_using_normal_detection_enter), true)
        else if (port.isNotEmpty()) Note(uiText(R.string.standard_protocol_detection_still_applies_when))
    }
}

@Composable
internal fun RecordingBanner(nav: WorkspaceNavigator) {
    val app = nav.app
    val id = app.viewedSession
    val status = app.storedStatus(id) ?: return
    status.packets?.let { p ->
        HLine(Modifier.fillMaxWidth().background(Wash).gutter().heightIn(min = 44.dp)) {
            IconLine(Glyph.Activity, Active, 17)
            Label(p.summary, Modifier.weight(1f), 13, Body)
            Link(uiText(R.string.raw_packets), Active, Glyph.ChevronRight) {
                nav.recording = id
                nav.push(WorkspacePage.PACKETS)
            }
        }
    }
    val live = app.debug && id == app.session
    val warning = status.warning.isNotBlank()
    if (!warning && !status.closing) return
    HLine(Modifier.fillMaxWidth().background(if (warning) Amber else Wash).gutter().heightIn(min = 42.dp)) {
        val label = if (warning) status.warning else uiText(R.string.writing_prefix) + status.label
        Label(label, Modifier.weight(1f), color = if (warning) Gold else Body, size = 13)
        if (live) Link(uiText(R.string.storage_details), Active) { nav.push(WorkspacePage.OPTIONS) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LimitChoices(options: List<Int>, selected: Int, label: (Int) -> String, select: (Int) -> Unit) {
    FlowRow(Modifier.fillMaxWidth().gutter(), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { value ->
            val checked = value == selected
            HLine(Modifier.clip(Soft).background(if (checked) Wash else Base)
                .border(1.dp, if (checked) Active else Hair, Soft)
                .selectable(checked, role = Role.RadioButton) { select(value) }
                .heightIn(min = 42.dp).padding(horizontal = 12.dp), 5) {
                if (checked) IconLine(Glyph.Check, Active, 15)
                Label(label(value), size = 14, color = if (checked) Active else Body, bold = checked)
            }
        }
    }
}

@Composable
private fun RecordingSettings(app: CapApp, close: () -> Unit) {
    val initial = app.recordingOptions
    val revision = rememberSaveable { app.workspace.saved.revision }
    var budget by rememberSaveable { mutableIntStateOf(initial.budgetMiB) }
    var body by rememberSaveable { mutableIntStateOf(initial.bodyKiB) }
    Sheet(uiText(R.string.record_storage), close, footer = {
        Footer(uiText(R.string.apply), uiText(R.string.cancel), close, !app.busy && !app.workspace.saving) {
            app.setRecordingLimits(RecordingOptions(budget, body), revision, close)
        }
    }) {
        Note(uiText(R.string.records_are_saved_in_private_app))
        Note(uiText(R.string.local_vpn_and_root_proxy_save))
        Section(uiText(R.string.limit_per_capture)) {
            Link(uiText(R.string.restore_defaults), Active) {
                val defaults = RecordingOptions()
                budget = defaults.budgetMiB
                body = defaults.bodyKiB
            }
        }
        LimitChoices(RecordingOptions.budgets, budget, ::budgetLabel) { budget = it }
        Gap(8)
        Note(uiText(R.string.only_written_data_takes_up_space))
        Section(uiText(R.string.http_body_limit_per_side))
        LimitChoices(RecordingOptions.bodies, body, ::bodyLabel) { body = it }
        Gap(8)
        Note(uiText(R.string.original_requests_and_upstream_responses_count))
        if (app.debug) Note(uiText(R.string.the_current_limit_stays_in_effect))
        Note(uiText(R.string.records_are_stored_locally_in_plain))
    }
}

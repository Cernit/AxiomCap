package dev.axiomcap

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

private enum class PluginGroup(private val titleRes: Int) {
    SIMULATION(R.string.pluginpage_simulation), ANALYSIS(R.string.traffic_analysis), DATA(R.string.data_processing);

    val title get() = uiText(titleRes)
}

private fun PluginPackage.group() = when {
    shapesNetwork || "responders" in kinds -> PluginGroup.SIMULATION
    usesRecords -> PluginGroup.ANALYSIS
    else -> PluginGroup.DATA
}

@Composable
internal fun PluginLibrary(app: CapApp, choose: (PluginCandidate) -> Unit) {
    var packages by remember { mutableStateOf<Map<PluginGroup, List<PluginCandidate>>?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try {
            packages = withContext(Dispatchers.IO) {
                app.assets.list("plugins").orEmpty().sorted().map {
                    app.assets.open("plugins/$it").use { stream -> inspectPlugin(stream.boundedBytes()) }
                }.groupBy { it.pkg.group() }.toSortedMap()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: uiText(R.string.cant_read_built_in_plugin)
        }
    }
    Scroll {
        if (error.isNotEmpty()) Note(error, true) else if (packages == null)
            LoadingProgress()
        packages?.forEach { (group, candidates) ->
            Section(group.title)
            GroupCard {
                candidates.forEachIndexed { index, candidate ->
                    if (index > 0) DividerLine()
                    val pkg = candidate.pkg
                    val old = app.plugins.items.find { it.pkg.id == pkg.id }
                    val same = old?.pkg?.digest == pkg.digest
                    Column(Modifier.fillMaxWidth().clickable { choose(candidate) }.padding(16.dp)) {
                        HLine {
                            PluginIdentity(pkg, Modifier.weight(1f))
                            if (same) Pill(uiText(R.string.installed), Glyph.Check, Green)
                            else Pill(if (old == null) uiText(R.string.pluginpage_install) else uiText(R.string.replace), color = Active)
                        }
                        Gap(10)
                        Label(pkg.description, size = 14, color = Body)
                    }
                }
            }
        }
        Note(uiText(R.string.built_in_plugins_install_offline_you))
    }
}

@Composable
internal fun InstallPreview(
    manager: PluginManager, candidate: PluginCandidate, export: ((String) -> Unit)?, close: () -> Unit, done: () -> Unit,
) {
    val pkg = candidate.pkg
    val old = manager.items.find { it.pkg.id == pkg.id }
    val same = old?.pkg?.digest == pkg.digest
    Page(
        if (old == null) uiText(R.string.install_plugin) else uiText(R.string.replace_plugin),
        close,
        footer = {
            Footer(if (old == null) uiText(R.string.confirm_installation) else uiText(R.string.confirm_replacement), uiText(R.string.cancel), close, !same && !manager.busy) {
                manager.change(pkg, "install", candidate.data, done = done)
            }
        },
    ) {
        Scroll {
            Gap(12)
            GroupCard {
                PluginIdentity(pkg, Modifier.fillMaxWidth().padding(16.dp))
                if (pkg.description.isNotEmpty())
                    Label(pkg.description, Modifier.padding(16.dp, 0.dp, 16.dp, 16.dp), size = 15, color = Body)
            }
            if (export != null) {
                Note(uiText(R.string.the_original_script_is_kept_the))
                InfoRow(uiText(R.string.export_plugin), ".axplugin", icon = Glyph.Upload) { export("${pkg.id}-${pkg.version}.axplugin") }
            }
            PluginMetadata(pkg)
            if (same) Note(uiText(R.string.this_exact_package_is_already_installed))
            else if (old != null) {
                Note(uiText(R.string.replace_v_keeping_scope_and_clearing, old.pkg.displayName, old.pkg.version), true)
                val added = pkg.permissions - old.pkg.permissions.toSet()
                if (added.isNotEmpty()) Note(uiText(R.string.new_permissions) + added.joinToString(uiText(R.string.list_separator)) { pluginPermissions[it] ?: it }, true)
            }
            Section(uiText(R.string.permissions_when_enabled))
            Column(Modifier.gutter()) { PluginGrants(pkg, manager.scopeLabel(pkg, old?.scope ?: pkg.initialScope)) }
            Note(uiText(R.string.disabled_after_installation_the_plugin_declares))
        }
    }
}

@Composable
internal fun PluginGrants(pkg: PluginPackage, scopeLabel: String) {
    if (pkg.hasScope) {
        Label(scopeLabel, color = Active)
        Gap(6)
        if (pkg.usesRecords) Label(uiText(R.string.read_matching_record_summaries_including_app), color = Body)
        else Label(uiText(R.string.the_plugin_receives_settings_only_the), color = Body)
    }
    if ("decoders" in pkg.kinds || "encoders" in pkg.kinds) Label(uiText(R.string.read_data_sent_to_the_codec), color = Body)
    if ("tools" in pkg.kinds) Label(uiText(R.string.read_input_to_plugin_tools), color = Body)
    pkg.permissions.forEach {
        Gap(4)
        Label("· " + (pluginPermissions[it] ?: it),
            color = if (it.endsWith(".write") || it == "response.provide" || it == "network.shape") Danger else Body)
    }
    if (pkg.shapesNetwork) {
        Gap(7)
        Label(uiText(R.string.applies_to_one_supported_capture_stops), color = Gold)
    } else if ("responders" in pkg.kinds) {
        Gap(7)
        Label(uiText(R.string.only_http_processed_by_local_vpn), color = Gold)
    } else if (pkg.rewrites) {
        Gap(7)
        Label(uiText(R.string.applies_to_current_and_future_local), color = Gold)
    }
}

@Composable
internal fun PluginIdentity(pkg: PluginPackage, modifier: Modifier, active: Boolean = false) {
    val icon = remember(pkg.icon) {
        if (pkg.icon.isBlank()) null else {
            val data = Base64.decode(pkg.icon, Base64.DEFAULT)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, opts)
            if (opts.outWidth in 1..256 && opts.outHeight in 1..256)
                BitmapFactory.decodeByteArray(data, 0, data.size)?.asImageBitmap() else null
        }
    }
    HLine(modifier, 12) {
        Box(
            Modifier.size(42.dp).clip(RoundedCornerShape(10.dp)).background(if (active) Wash else Base),
            contentAlignment = Alignment.Center,
        ) {
            if (icon != null) Image(icon, null, Modifier.fillMaxSize())
            else IconLine(
                when (pkg.kinds.first()) {
                    "passive" -> Glyph.ShieldCheck
                    "responders" -> Glyph.FlaskConical
                    "inspectors" -> Glyph.Search
                    "annotations" -> Glyph.Pencil
                    "decoders", "encoders" -> Glyph.Code
                    "analyzers", "exporters" -> Glyph.Activity
                    "networkProfiles" -> Glyph.Gauge
                    "request", "response" -> Glyph.ArrowRight
                    else -> Glyph.Package
                },
                if (active) Active else Body,
            )
        }
        Column(Modifier.weight(1f)) {
            Label(pkg.displayName, size = 16, bold = true, lines = 2)
            Gap(4)
            Label("v${pkg.version} · ${pkg.features}", size = 13, color = if (active) Active else Muted, lines = 3)
        }
    }
}

@Composable
private fun PluginMetadata(pkg: PluginPackage) {
    InfoRow(uiText(R.string.plugin_id), pkg.id, true)
    if (pkg.author.isNotEmpty()) InfoRow(uiText(R.string.author), pkg.author)
    Section("SHA-256") { CopyTextButton(uiText(R.string.copy_plugin_digest), pkg.digest) }
    SelectionContainer { Label(pkg.digest, Modifier.gutter(), size = 13, color = Muted, mono = true) }
    Gap(10)
}

@Composable
internal fun PluginDetail(
    app: CapApp, plugin: AppPlugin, toggle: () -> Unit, order: (RewriteStage, String) -> Unit, close: () -> Unit,
) {
    val pkg = plugin.pkg
    val manager = app.plugins
    var page by rememberSaveable { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    fun back() { page = "" }
    val action = plugin.actions.find { it.key == page }
    when {
        page == "settings" -> PluginSettings(app, plugin, ::back)
        page == "source" || page == "events" -> PluginInfoPage(pkg, page, ::back)
        action != null && plugin.enabled -> PluginActionPage(app, action, close = ::back)
        else -> {
            val export = rememberPluginWriter(app, "application/octet-stream") {
                pkg.call("export").pluginData()
            }
            Page(uiText(R.string.plugin_details), close) {
                Scroll {
                    Gap(12)
                    GroupCard {
                        HLine(Modifier.padding(16.dp)) {
                            PluginIdentity(pkg, Modifier.weight(1f), plugin.enabled)
                            Toggle(plugin.enabled, uiText(R.string.extensioncenter_enable, pkg.displayName), !manager.busy) { toggle() }
                        }
                        RewriteWarnings(app.rewritePlan, plugin.extensionKey, order)
                        if (pkg.description.isNotEmpty())
                            Label(pkg.description, Modifier.padding(16.dp, 8.dp, 16.dp, 16.dp), size = 15, color = Body)
                    }
                    Gap(8)
                    val scopeLabel = manager.scopeLabel(pkg, plugin.effectiveScope)
                    if (pkg.settings.isNotEmpty() || pkg.hasScope)
                        InfoRow(uiText(R.string.settings_and_scope), if (pkg.hasScope) scopeLabel else uiText(R.string.configure), icon = Glyph.Settings) {
                            page = "settings"
                        }
                    if (pkg.shapesNetwork) {
                        plugin.network?.let { Note(it.networkSummary(), true) }
                        if (!app.methodSetup.capabilities.controlsTraffic)
                            Note(uiText(R.string.passive_ebpf_is_read_only_choose), true)
                        else if (!plugin.enabled) Note(uiText(R.string.choose_a_scenario_or_custom_parameters))
                    }
                    Section(uiText(R.string.pluginpage_extensions))
                    plugin.actions.forEach { a ->
                        val canRun = plugin.enabled && (a.kind == "tools" || a.needsSession && app.viewedSession.isNotEmpty())
                        InfoRow(a.title, pluginKinds.getValue(a.kind), click = if (canRun) ({ page = a.key }) else null)
                    }
                    if (pkg.rewrites && !app.methodSetup.capabilities.controlsTraffic)
                        Note(uiText(R.string.passive_ebpf_is_read_only_rewrites), true)
                    if ("passive" in pkg.kinds) {
                        val issues = pkg.entries("passive").flatMap { it.optJSONArray("issues")?.objects().orEmpty() }
                        var expanded by remember { mutableStateOf(false) }
                        InfoRow(uiText(R.string.check_rules), uiText(R.string.items, issues.size) + if (expanded) uiText(R.string.collapse) else uiText(R.string.expand)) { expanded = !expanded }
                        if (expanded) issues.forEach { FindingDescription(it) }
                        Note(uiText(R.string.checks_new_http_requests_automatically_results))
                    }
                    if ("inspectors" in pkg.kinds) Note(uiText(R.string.tap_plugin_analysis_in_matching_record))
                    if ("encoders" in pkg.kinds || "decoders" in pkg.kinds) Note(uiText(R.string.when_enabled_plugin_actions_appear_in))
                    if (plugin.actions.any { it.needsSession }) Note(uiText(R.string.open_a_session_and_go_to))
                    Section(uiText(R.string.permissions))
                    Column(Modifier.gutter()) { PluginGrants(pkg, scopeLabel) }
                    Gap(12)
                    InfoRow(uiText(R.string.run_history), uiText(R.string.this_launch), icon = Glyph.History) { page = "events" }
                    InfoRow(uiText(R.string.view_source), uiText(R.string.read_only), icon = Glyph.Code) { page = "source" }
                    InfoRow(uiText(R.string.export_plugin), ".axplugin", icon = Glyph.Upload) { export("${pkg.id}-${pkg.version}.axplugin") }
                    Note(uiText(R.string.export_the_original_package_without_settings))
                    PluginMetadata(pkg)
                    if ("storage" in pkg.permissions)
                        InfoRow(uiText(R.string.clear_private_data), uiText(R.string.also_disable)) { confirm = "clear" }
                    if (plugin.previous.isNotEmpty())
                        InfoRow(uiText(R.string.roll_back), "v${plugin.previous}", icon = Glyph.RotateCcw) { confirm = "rollback" }
                    Gap(18)
                    Act(uiText(R.string.uninstall_plugin), Modifier.fillMaxWidth().gutter(), Style.DangerAlt, !manager.busy) { confirm = "remove" }
                }
            }
        }
    }
    if (confirm.isNotEmpty()) {
        val op = confirm
        val title = when (op) {
            "rollback" -> uiText(R.string.roll_back)
            "clear" -> uiText(R.string.clear_private_data)
            else -> uiText(R.string.uninstall_plugin)
        }
        Confirm(
            uiText(R.string.confirm_action, title),
            when (op) {
                "rollback" -> uiText(R.string.roll_back_to_v_and_clear, plugin.previous)
                "clear" -> uiText(R.string.disable_the_plugin_and_clear_private)
                else -> uiText(R.string.delete_all_previous_versions_settings_and, pkg.displayName)
            },
            title, { confirm = "" },
        ) {
            manager.change(pkg, op) { if (op == "remove") close() }
        }
    }
}

@Composable
internal fun PluginSettings(app: CapApp, plugin: AppPlugin, close: () -> Unit) {
    val manager = app.plugins
    var picking by remember { mutableStateOf(false) }
    var sample by remember { mutableStateOf<Pair<Json, Json>?>(null) }
    val sampleFields = plugin.pkg.settings.filter { it.has("sample") }
    val coroutine = rememberCoroutineScope()
    var values by remember { mutableStateOf(plugin.values) }
    var scope by remember { mutableStateOf(plugin.scope) }
    if (picking) ScriptSamples(app, { picking = false }, uiText(R.string.fill_settings_from_record)) { id ->
        picking = false
        coroutine.launch {
            try {
                val msg = withContext(Dispatchers.Default) { Bridge.forRecord(id, "scriptSample", "ID" to id) }
                val response = msg.optJSONObject("response") ?: error(uiText(R.string.no_original_response_available))
                val row = if (id.isEmpty()) null else app.inspectionRows.firstOrNull { it.str("ID") == id } ?: error(uiText(R.string.record_no_longer_in_memory))
                val draft = UserScript.draft(row, true)
                val filled = values.copy()
                for (field in sampleFields) {
                    val content = when (field.str("sample")) {
                        "response.body" -> {
                            require(!response.isNull("body")) { uiText(R.string.choose_a_complete_text_response) }
                            response.str("body")
                        }
                        "response.status" -> response.str("status")
                        else -> {
                            val type = response.optJSONObject("headers")?.optJSONArray("content-type")?.optString(0)
                            json("Content-Type" to type.orEmpty().ifBlank { "text/plain" }, "Cache-Control" to "no-store").toString()
                        }
                    }
                    require(content.toByteArray().size <= 4096) { uiText(R.string.response_exceeds_the_kib_plugin_setting) }
                    filled.put(field.str("id"), content)
                }
                sample = json("app" to draft.appId, "host" to draft.host, "method" to (row?.str("Method") ?: "GET"),
                    "path" to (row?.str("Path")?.substringBefore('?') ?: "/v2/items")) to filled
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { app.message = e.message ?: uiText(R.string.cant_read_records) }
        }
    }
    sample?.let { (target, filled) ->
        Confirm(uiText(R.string.fill_settings_from_response), uiText(R.string.updates_scope_and_the_fields_below), uiText(R.string.fill), { sample = null }, preview = {
            Label(target.scopeTitle(), bold = true)
            Label(sampleFields.joinToString(uiText(R.string.list_separator)) { plugin.pkg.displayText(it.str("title")) }, color = Body)
        }) { scope = target; values = filled }
    }
    Page(uiText(R.string.settings_and_scope), close, footer = {
        Footer(if (plugin.enabled) uiText(R.string.save_and_disable) else uiText(R.string.save_settings), uiText(R.string.cancel), close, !manager.busy) {
            val next = json()
            listOf("app", "host", "method", "path").forEach {
                val s = scope.str(it).trim()
                next.put(it, if (it == "method") s.uppercase() else s)
            }
            manager.change(plugin.pkg, "settings", scope = next, values = values, done = close)
        }
    }) {
        Scroll {
            if (plugin.pkg.settings.isNotEmpty()) {
                if (sampleFields.isNotEmpty()) InfoRow(uiText(R.string.fill_settings_from_record), uiText(R.string.original_response_and_scope), icon = Glyph.Import) { picking = true }
                Section(uiText(R.string.plugin_settings))
                PluginFields(plugin.pkg, plugin.pkg.settings, values) { values = it }
            }
            if (plugin.pkg.hasScope) {
                Section(uiText(R.string.scope))
                if (plugin.pkg.shapesNetwork) {
                    val target = manager.captureSetup.target
                    Note(if (target.isEmpty()) uiText(R.string.enter_a_package_or_exact_host)
                        else uiText(R.string.leave_the_package_blank_to_use, target))
                }
                listOf("app" to uiText(R.string.app_package), "host" to uiText(R.string.exact_hostname_or_ip), "method" to uiText(R.string.http_method), "path" to uiText(R.string.encoded_path_e_g_items))
                    .forEach { (key, title) ->
                        if ("responders" in plugin.pkg.kinds || plugin.pkg.shapesNetwork)
                            Label(title, Modifier.gutter().padding(bottom = 4.dp), size = 13, color = Muted)
                        Entry(scope.str(key), Modifier.gutter().fillMaxWidth(), title, description = title) {
                            if (it.length <= 2048) scope = scope.copy().put(key, it)
                        }
                        Gap(10)
                    }
                if ("responders" in plugin.pkg.kinds)
                    Note(uiText(R.string.local_responses_require_a_host_a), true)
                else if (!plugin.pkg.shapesNetwork)
                    Note(uiText(R.string.leave_blank_for_any_all_conditions))
            }
            if (plugin.enabled) Note(uiText(R.string.saving_disables_the_plugin_confirm_permissions), true)
        }
    }
}

@Composable
private fun PluginInfoPage(pkg: PluginPackage, page: String, close: () -> Unit) {
    var result by remember { mutableStateOf<Json?>(null) }
    var error by remember { mutableStateOf("") }
    var file by rememberSaveable { mutableStateOf("manifest.json") }
    val source = page == "source"
    LaunchedEffect(page) {
        try {
            result = withContext(Dispatchers.IO) { pkg.call(page) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: uiText(R.string.load_failed) }
    }
    Page(if (source) uiText(R.string.view_source) else uiText(R.string.run_history), close) {
        Scroll {
            if (error.isNotEmpty()) Note(error, true)
            else if (result == null) LoadingProgress()
            result?.let { reply ->
                if (source) {
                    val files = reply.getJSONObject("Files")
                    HLine(Modifier.horizontalScroll(rememberScrollState()).gutter().padding(vertical = 12.dp)) {
                        files.keys().asSequence().sorted().forEach { name ->
                            Pill(name, color = if (name == file) Active else Muted) { file = name }
                        }
                    }
                    Section(file) { CopyTextButton(uiText(R.string.copy_source), files.str(file)) }
                    val code = files.str(file)
                    if (code.length > 32768) BodyText(code) else CodeBox(code, javascript = file.endsWith(".js"))
                } else {
                    val events = reply.optJSONArray("Events")?.objects().orEmpty()
                    Note(uiText(R.string.stores_times_and_results_for_the))
                    if (events.isEmpty()) Note(uiText(R.string.no_runs_yet))
                    events.forEach {
                        InfoRow(it.str("Title"), stamp(it.optLong("At"), "HH:mm:ss") + " · " +
                            it.str("Result").recordLabel() + " · " + it.optLong("Duration") + " ms")
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberPluginWriter(app: CapApp, mime: String, data: () -> ByteArray): (String) -> Unit {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        if (uri != null) app.work {
            withContext(Dispatchers.IO) {
                val bytes = data()
                val out = app.contentResolver.openOutputStream(uri, "wt") ?: error(uiText(R.string.cant_write_file))
                out.use { it.write(bytes) }
            }
            app.message = uiText(R.string.exported)
        }
    }
    return { name -> launcher.launch(name) }
}

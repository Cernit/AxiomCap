package dev.axiomcap

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import kotlinx.coroutines.*

internal enum class ExtensionPage { NONE, TRIAL, REWRITES, INSTALLED, LIBRARY, TOOLS, ORDER }

internal enum class PacketSource { CHOOSE, RECORD }

@Stable
internal class ExtensionState(val app: CapApp) {
    var page by mutableStateOf(ExtensionPage.NONE)
    var selected by mutableStateOf("")
    var stage by mutableStateOf<RewriteStage?>(null)
    var focus by mutableStateOf("")
    var sample by mutableStateOf("")
    var packetSource by mutableStateOf<PacketSource?>(null)
    var enabling by mutableStateOf("")
    var bundle by mutableStateOf("")
    var shortcut by mutableStateOf("")
    var candidate by mutableStateOf<PluginCandidate?>(null)
    var importing by mutableStateOf(false)
    var tool by mutableStateOf("")
    val fullScreen get() = page != ExtensionPage.NONE || selected.isNotEmpty() ||
        candidate != null || tool.isNotEmpty()
    val active get() = fullScreen || packetSource != null || bundle.isNotEmpty() || importing || enabling.isNotEmpty()

    fun reset() {
        page = ExtensionPage.NONE
        selected = ""
        focus = ""
        stage = null
        sample = ""
        packetSource = null
        enabling = ""
        bundle = ""
        shortcut = ""
        candidate = null
        importing = false
        tool = ""
    }

    fun quickRewrite() {
        if (app.inspectionRows.any { it.str("Method").isNotBlank() }) packetSource = PacketSource.CHOOSE
        else create("quick")
    }

    fun create(mode: String, recordId: String = "") {
        packetSource = null
        if (app.scripts.size >= MAX_SCRIPTS) {
            app.message = uiText(R.string.edit_and_script_limit_reached_remove, MAX_SCRIPTS)
        } else {
            sample = recordId
            selected = mode
        }
    }

    fun order(phase: RewriteStage? = null, key: String = "") {
        selected = ""
        focus = key
        stage = phase
        page = ExtensionPage.ORDER
    }

    fun bundled(name: String) { bundle = name }
    fun tools() { page = ExtensionPage.TOOLS }
    fun importPlugin() { if (!app.plugins.busy) importing = true }
    fun open(key: String) {
        focus = key
        selected = key
    }
    fun toggle(plugin: AppPlugin) {
        if (plugin.enabled) app.plugins.change(plugin.pkg, "disable") else enabling = plugin.extensionKey
    }
    fun update(script: UserScript, enabled: Boolean) {
        if (!app.busy) app.saveRewrite(script, script.copy(enabled = enabled))
    }
    fun choose(pkg: PluginCandidate) {
        val installed = app.plugins.items.find { it.pkg.digest == pkg.pkg.digest }
        if (installed != null) open(installed.extensionKey) else candidate = pkg
    }
}

@Composable
internal fun rememberExtensions(app: CapApp, initial: ExtensionState.() -> Unit = {}): ExtensionState =
    rememberSaveable(saver = listSaver(
        save = { s: ExtensionState ->
            listOf(s.page.name, s.selected, s.focus, s.stage?.name.orEmpty(), s.sample,
                s.bundle, s.shortcut, s.tool, s.packetSource?.name.orEmpty())
        },
        restore = { saved ->
            ExtensionState(app).apply {
                page = ExtensionPage.valueOf(saved[0])
                selected = saved[1]
                focus = saved[2]
                stage = saved[3].takeIf { it.isNotEmpty() }?.let(RewriteStage::valueOf)
                sample = saved[4]
                bundle = saved[5]
                shortcut = saved[6]
                // Older saved states have an extra flag before these two fields.
                tool = saved[saved.lastIndex - 1]
                packetSource = saved.last().takeIf { it.isNotEmpty() }?.let(PacketSource::valueOf)
            }
        },
    )) { ExtensionState(app).apply(initial) }

@Composable
internal fun Tools(nav: WorkspaceNavigator) {
    val app = nav.app
    val state = nav.extensions
    val tabs = rememberSaveableStateHolder()
    Column(Modifier.fillMaxSize()) {
        AppBar(uiText(R.string.tools)) {
            TinyButton(Glyph.PackagePlus, uiText(R.string.import_plugin)) { nav.launch(Feature.IMPORT_PLUGIN) }
            MoreButton { nav.push(WorkspacePage.MORE) }
        }
        Tabs(ToolsTab.entries.map { it.title }, app.toolsTab.ordinal) { app.toolsTab = ToolsTab.entries[it] }
        if (app.plugins.busy || state.importing || state.bundle.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        WorkspaceTabs(target = app.toolsTab, modifier = Modifier.weight(1f)) { tab ->
            tabs.SaveableStateProvider(tab.name) {
                when (tab) {
                    ToolsTab.BOX -> Toolbox(app, nav::launch)
                    ToolsTab.CATALOG -> PluginLibrary(app, state::choose)
                    ToolsTab.INSTALLED -> InstalledPlugins(state) { app.toolsTab = ToolsTab.CATALOG }
                }
            }
        }
    }
}

// A detail can supply a specific exchange without changing the workspace's current page.
@Composable
internal fun ExtensionCenter(
    app: CapApp, record: Json? = null, response: Boolean = true, start: String = "",
    close: () -> Unit,
) {
    val state = rememberExtensions(app) {
        when {
            start == "quick" || start == "block" -> create(start)
            start.startsWith("script:") -> open(start)
            record != null -> page = ExtensionPage.TRIAL
            else -> page = ExtensionPage.INSTALLED
        }
    }
    if (!state.active) LaunchedEffect(Unit) { close() }
    ExtensionFlow(state, record, response)
}

@Composable
internal fun ExtensionFlow(state: ExtensionState, record: Json? = null, response: Boolean = true) = with(state) {
    val manager = app.plugins
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        importing = false
        if (uri != null) {
            importing = true
            app.work {
                try {
                    candidate = withContext(Dispatchers.IO) {
                        val bytes = app.contentResolver.openInputStream(uri)?.use { it.boundedBytes() }
                        inspectPlugin(bytes ?: error(uiText(R.string.cant_read_plugin_package)))
                    }
                } finally {
                    importing = false
                }
            }
        }
    }
    if (importing) LaunchedEffect(Unit) { picker.launch(arrayOf("*/*")) }
    if (bundle.isNotEmpty()) LaunchedEffect(bundle) {
        val name = bundle
        try {
            manager.awaitReady()
            val pkg = withContext(Dispatchers.IO) {
                app.assets.open("plugins/$name.axplugin").use { inspectPlugin(it.boundedBytes()) }
            }
            val installed = manager.items.find { it.pkg.id == pkg.pkg.id }
            // A replacement with the same ID may expose different fields or permissions.
            if (installed == null || installed.pkg.digest == pkg.pkg.digest) shortcut = name
            if (installed == null) candidate = pkg else open(installed.extensionKey)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { app.message = e.message ?: uiText(R.string.cant_read_built_in_plugin) }
        finally { if (bundle == name) bundle = "" }
    }
    when (packetSource) {
        PacketSource.CHOOSE -> Sheet(uiText(R.string.quick_edit), { packetSource = null }) {
            GroupCard {
                Setting(uiText(R.string.fill_from_request), Glyph.FileInput, uiText(R.string.loaded_http_records)) { packetSource = PacketSource.RECORD }
                DividerLine()
                Setting(uiText(R.string.enter_manually), Glyph.SquarePen, uiText(R.string.start_with_built_in_sample)) { create("quick") }
            }
        }
        PacketSource.RECORD -> ScriptSamples(app, { packetSource = PacketSource.CHOOSE }, uiText(R.string.select_original_record)) {
            create("quick", it)
        }
        null -> Unit
    }
    val source = record ?: sample.takeIf { it.isNotEmpty() }?.let { id ->
        app.inspectionRows.firstOrNull { it.str("ID") == id }
    }
    val script = when (selected) {
        "quick" -> packetDraft(source, response)
        "block" -> source?.let { UserScript.blockDraft(it) }
        "rules" -> UserScript.draft(source, response).copy(source = "", changes = listOf(Rewrite()))
        "js" -> UserScript.draft(source, response)
        else -> app.scripts.find { it.extensionKey == selected }
    }
    val detail = manager.items.find { it.extensionKey == selected }
    val currentTool = manager.tools.find { it.key == tool }
    val preview = candidate
    val plan = app.rewritePlan
    fun back() {
        selected = ""
        sample = ""
        shortcut = ""
    }
    when {
        currentTool != null -> PluginActionPage(app, currentTool) { tool = "" }
        preview != null -> {
            val export = if (script != null) rememberPluginWriter(app, "application/octet-stream") { preview.data } else null
            InstallPreview(manager, preview, export, { candidate = null; shortcut = "" }) {
                candidate = null
                if (page == ExtensionPage.LIBRARY) page = ExtensionPage.INSTALLED
                else if (app.tab == WorkspaceTab.TOOLS && app.toolsTab == ToolsTab.CATALOG) app.toolsTab = ToolsTab.INSTALLED
                open("plugin:${preview.pkg.id}")
            }
        }
        detail != null -> key(detail.pkg.digest) {
            when (shortcut) {
                "weak-network" -> NetworkSettings(app, detail, { shortcut = "" }, ::back)
                "local-mock" -> PluginSettings(app, detail) { shortcut = "" }
                else -> PluginDetail(app, detail, { toggle(detail) }, ::order, ::back)
            }
        }
        script != null -> {
            fun saved(item: UserScript?) {
                focus = item?.extensionKey.orEmpty()
                back()
                if (record != null) page = ExtensionPage.REWRITES
                else if (page == ExtensionPage.NONE) {
                    app.tab = WorkspaceTab.RULES
                    app.ruleTab = RuleTab.REWRITES
                }
            }
            if (script.plugin != null)
                PacketEditor(app, script, source?.str("ID") ?: sample.ifEmpty { null }, ::back, ::saved)
            else ScriptEditor(app, script, source?.str("ID").orEmpty(), ::back, ::saved) { candidate = it }
        }
        selected.isNotEmpty() || tool.isNotEmpty() -> LaunchedEffect(selected, tool) {
            manager.awaitReady()
            if (manager.items.none { it.extensionKey == selected } && manager.tools.none { it.key == tool }) {
                back()
                tool = ""
            }
        }
        page == ExtensionPage.TRIAL && record != null -> Page(uiText(R.string.test_with_script), ::reset) {
            Scroll {
                InfoRow(uiText(R.string.test_record) + app.number(record), record.title(), mono = true)
                if (app.inspectionRows.none { it.str("ID") == record.str("ID") })
                    Note(uiText(R.string.record_no_longer_in_memory_choose), true)
                else Note(uiText(R.string.test_a_copy_of_the_original))
                CreateActions(::create)
                val available = app.scripts.filter { it.decision == null }
                if (available.isNotEmpty()) Section(uiText(R.string.use_existing_rewrite))
                available.forEach { item -> InfoRow(item.name, item.phase) { open(item.extensionKey) } }
            }
        }
        page == ExtensionPage.REWRITES -> Page(uiText(R.string.rewrite), ::reset) { RewriteWorkspace(state) }
        page == ExtensionPage.ORDER -> Page(uiText(R.string.rewrite_order), ::reset) {
            RewriteOrderView(app, stage, focus, { stage = it }, ::open)
        }
        page == ExtensionPage.LIBRARY || page == ExtensionPage.INSTALLED -> Page(uiText(R.string.manage_plugins), ::reset, action = {
            Link(uiText(R.string.label_import), icon = Glyph.Import, click = ::importPlugin)
        }) {
            Tabs(listOf(uiText(R.string.plugin_library), uiText(R.string.installed)), if (page == ExtensionPage.LIBRARY) 0 else 1) {
                page = if (it == 0) ExtensionPage.LIBRARY else ExtensionPage.INSTALLED
            }
            WorkspaceTabs(page, Modifier.fillMaxWidth().weight(1f)) { tab ->
                if (tab == ExtensionPage.LIBRARY) PluginLibrary(app, ::choose)
                else InstalledPlugins(state) { page = ExtensionPage.LIBRARY }
            }
        }
        page == ExtensionPage.TOOLS -> Page(uiText(R.string.plugin_tools), ::reset) { PluginTools(app) { tool = it.key } }
    }
    val enablingRewrite = app.scripts.find { it.extensionKey == enabling }
    if (enabling.startsWith("script:") && enablingRewrite == null)
        LaunchedEffect(enabling) { enabling = "" }
    enablingRewrite?.let { item ->
        val visual = item.plugin != null || item.quick
        Confirm(
            if (item.decision != null) uiText(R.string.enable_named_rewrite, item.decision.title) else if (visual) uiText(R.string.enable_edit) else uiText(R.string.enable_script),
            when {
                item.decision != null -> item.decision.hint + uiText(R.string.rewrite_stays_enabled)
                visual -> uiText(R.string.matching_http_exchanges_will_be_modified)
                else -> uiText(R.string.script_persistence_notice)
            },
            uiText(R.string.confirm_activation), { enabling = "" },
            preview = {
                Label(item.name, bold = true)
                Label(item.phase + " · " + item.scope, color = Body)
                if (item.plugin != null) Label(item.plugin.summary, color = Body)
                if (item.quick && item.decision == null) Label(item.changes.joinToString(" → ") { it.kind.title }, color = Body)
                EnableWarnings(plan, item.extensionKey)
            },
        ) { update(item, true) }
    }
    manager.items.find { it.extensionKey == enabling }?.let { p ->
        if (p.pkg.shapesNetwork) NetworkConfirmation(app, p) { enabling = "" }
        else Confirm(
            uiText(R.string.enable_plugin), uiText(R.string.check_permissions_and_scope_enable_only),
            uiText(R.string.confirm_activation), { enabling = "" },
            preview = {
                PluginIdentity(p.pkg, Modifier.fillMaxWidth())
                EnableWarnings(plan, p.extensionKey)
                Column { PluginGrants(p.pkg, p.scope.scopeTitle()) }
            },
        ) { manager.change(p.pkg, "enable") }
    }
}

@Composable
private fun CreateActions(create: (String) -> Unit) {
    InfoRow(uiText(R.string.quick_edit), uiText(R.string.edit_requests_and_responses), icon = Glyph.Pencil) { create("quick") }
    InfoRow(uiText(R.string.rule_based_rewrite), uiText(R.string.replace_text_or_edit_json), icon = Glyph.ListFilter) { create("rules") }
    InfoRow(uiText(R.string.new_script), uiText(R.string.write_or_import_javascript), icon = Glyph.Code) { create("js") }
}

@Composable
internal fun EnableWarnings(plan: RewritePlan, key: String) {
    for (stage in RewriteStage.entries) plan.warning(stage, key, enabling = true)?.let {
        Label(uiText(R.string.adjust_under_rewrite_order, it), color = Gold)
    }
}

@Composable
private fun InstalledPlugins(state: ExtensionState, library: () -> Unit) {
    val app = state.app
    val plugins = app.plugins.items
    Scroll {
        Section(uiText(R.string.installed_plugins), uiText(R.string.rulegroups_enabled, app.plugins.enabled.size, plugins.size)) {
            Link(uiText(R.string.browse_plugin_library), Active, Glyph.PackagePlus, library)
        }
        if (plugins.isEmpty()) Note(uiText(R.string.no_plugins_yet_install_from_the))
        else GroupCard {
            plugins.forEachIndexed { index, item ->
                if (index > 0) DividerLine()
                ExtensionRow(item.extensionKey, item.pkg.displayName, item.enabled, !app.plugins.busy, app.rewritePlan,
                    state.focus, state::open, state::order, { state.toggle(item) }) {
                    PluginIdentity(item.pkg, Modifier.fillMaxWidth(), item.enabled)
                }
            }
        }
        // A plugin earlier in the order can shadow a script shown on the Rules tab.
        val plan = app.rewritePlan
        val pluginKeys = plugins.map { it.extensionKey }.toSet()
        for ((stage, entries) in plan.stages) {
            entries.forEachIndexed { index, entry ->
                if (entry.key !in pluginKeys && entries.take(index).any {
                    it.enabled && it.key in pluginKeys && it.scope.overlaps(entry.scope)
                }) plan.warning(stage, entry.key)?.let { warning ->
                    Notice("${entry.name} · $warning", Tone.GOLD, Glyph.TriangleAlert) { state.order(stage, entry.key) }
                }
            }
        }
        if (app.plugins.tools.isNotEmpty()) {
            Gap(10)
            GroupCard {
                Setting(uiText(R.string.plugin_tools), Glyph.LayoutGrid, uiText(R.string.item_count, app.plugins.tools.size),
                    onClick = state::tools)
            }
        }
    }
}

@Composable
internal fun RewriteWorkspace(state: ExtensionState) {
    val app = state.app
    val plan = app.rewritePlan
    val plugins = app.plugins.items.filter { it.pkg.rewrites || "responders" in it.pkg.kinds }
    Scroll {
        Section(uiText(R.string.new_rewrite))
        GroupCard {
            Setting(uiText(R.string.quick_edit), Glyph.SquarePen, subtitle = uiText(R.string.change_requests_sent_to_the_server), tone = Tone.ORANGE,
                onClick = state::quickRewrite)
            DividerLine()
            Setting(uiText(R.string.rule_based_rewrite), Glyph.ListFilter, subtitle = uiText(R.string.rewrite_options)) { state.create("rules") }
            DividerLine()
            Setting(uiText(R.string.new_script), Glyph.FileCode2, "JavaScript") { state.create("js") }
        }
        val count = app.scripts.size
        Section(uiText(R.string.my_rewrites), if (count > 0) uiText(R.string.rulegroups_enabled, app.enabledScripts.size, count) else "") {
            Link(uiText(R.string.reorder), icon = Glyph.ArrowUpDown) { state.order() }
        }
        if (count >= MAX_SCRIPTS) Note(uiText(R.string.rewrite_limit_reached, MAX_SCRIPTS), true)
        if (!app.methodSetup.capabilities.controlsTraffic && (count > 0 || plugins.isNotEmpty()))
            Note(uiText(R.string.passive_ebpf_is_read_only_automatic), true)
        if (count == 0) Note(uiText(R.string.rewrites_empty))
        else GroupCard {
            app.scripts.forEachIndexed { index, item ->
                if (index > 0) DividerLine()
                HLine(Modifier.rowAnchor(item.extensionKey == state.focus).fillMaxWidth().clickable {
                    state.open(item.extensionKey)
                }.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Column(Modifier.weight(1f)) {
                        HLine {
                            Label(item.name, Modifier.weight(1f, false), 15, bold = true, lines = 2)
                            Tag(item.phase)
                        }
                        Gap(4)
                        Label(item.scope, size = 13, color = Muted, mono = true, lines = 2)
                        if (item.decision != null) {
                            val hits = remember(item.id, app.viewedRows) {
                                app.viewedRows.count { row ->
                                    row.str("Source") != JSON_SOURCE && row.hits().any { it.str("ID") == item.id }
                                }
                            }
                            Label(app.applicability(item.decisionRule()) + if (hits > 0) uiText(R.string.rewrite_session_hits, hits) else "",
                                size = 12, color = Muted)
                        }
                    }
                    Toggle(item.enabled, uiText(R.string.extensioncenter_enable, item.name), !app.busy) {
                        if (item.enabled) state.update(item, false) else state.enabling = item.extensionKey
                    }
                }
                RewriteWarnings(plan, item.extensionKey, state::order)
            }
        }
        Section(uiText(R.string.related_plugins))
        GroupCard {
            Setting(uiText(R.string.local_mock), Glyph.FlaskConical, subtitle = uiText(R.string.the_phone_responds_to_matches_without), tone = Tone.VIOLET) {
                state.bundled("local-mock")
            }
            plugins.forEach { plugin ->
                if (plugin.pkg.id != "dev.axiomcap.local-mock") {
                    DividerLine()
                    Setting(plugin.pkg.displayName, Glyph.Puzzle, if (plugin.enabled) uiText(R.string.rulegroups_enabled_value) else uiText(R.string.rulegroups_disabled)) {
                        state.open(plugin.extensionKey)
                    }
                }
                RewriteWarnings(plan, plugin.extensionKey, state::order)
            }
        }
    }
}

// A saved item or a conflicting rule can be well below the fold.
@Composable
private fun Modifier.rowAnchor(target: Boolean): Modifier {
    if (!target) return this
    val anchor = remember { BringIntoViewRequester() }
    LaunchedEffect(anchor) {
        withFrameNanos { }
        anchor.bringIntoView()
    }
    return bringIntoViewRequester(anchor)
}

@Composable
private fun ExtensionRow(
    key: String, name: String, enabled: Boolean, available: Boolean, plan: RewritePlan,
    focus: String, select: (String) -> Unit, order: (RewriteStage, String) -> Unit, toggle: () -> Unit, identity: @Composable () -> Unit,
) {
    HLine(Modifier.rowAnchor(key == focus).fillMaxWidth().clickable { select(key) }.padding(14.dp)) {
        Column(Modifier.weight(1f)) {
            identity()
            val entry = plan.stages.values.firstNotNullOfOrNull { rows -> rows.find { it.key == key } }
            if (entry != null) Label(entry.scope.title, Modifier.padding(start = 54.dp, top = 6.dp), 13, Muted, lines = 3)
        }
        Toggle(enabled, uiText(R.string.extensioncenter_enable, name), available) { toggle() }
    }
    RewriteWarnings(plan, key, order)
}

@Composable
internal fun RewriteWarnings(plan: RewritePlan, key: String, order: (RewriteStage, String) -> Unit) {
    for (stage in RewriteStage.entries) plan.warning(stage, key)?.let { text ->
        HLine(Modifier.fillMaxWidth().background(Amber).clickable { order(stage, key) }.gutter().heightIn(min = 48.dp)
            .padding(vertical = 8.dp)) {
            IconLine(Glyph.TriangleAlert, Gold, 17)
            Label(text, Modifier.weight(1f), 13, Gold)
            Label(uiText(R.string.adjust), size = 14, color = Gold, bold = true)
            IconLine(Glyph.ChevronRight, Gold, 16)
        }
    }
}

@Composable
private fun RewriteOrderView(
    app: CapApp, selected: RewriteStage?, focus: String, choose: (RewriteStage) -> Unit, open: (String) -> Unit,
) {
    val plan = app.rewritePlan
    val stage = selected ?: plan.stages.maxBy { it.value.size }.key
    val items = plan.stages.getValue(stage)
    val canMove = !app.busy && !app.plugins.busy
    Box(Modifier.gutter().padding(top = 16.dp, bottom = 6.dp)) {
        Segments(RewriteStage.entries.map { "${it.title}  ${plan.stages.getValue(it).size}" }, stage.ordinal) {
            choose(RewriteStage.entries[it])
        }
    }
    val scroll = rememberScrollState()
    LaunchedEffect(stage) { scroll.scrollTo(0) }
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(bottom = 16.dp)) {
        if (app.scripts.any { it.decision != null })
            Note(uiText(R.string.rewrite_decision_order))
        Note(uiText(R.string.rewrite_first_match))
        if (items.isEmpty()) Note(uiText(R.string.no_rewrites_yet_create_an_edit, stage.title))
        items.forEachIndexed { index, item ->
            HLine(Modifier.rowAnchor(item.key == focus).fillMaxWidth().clickable { open(item.key) }.padding(start = 20.dp, end = 8.dp)
                .padding(vertical = 12.dp), 2) {
                Label("${index + 1}", Modifier.width(30.dp), 15, if (item.enabled) Active else Muted, bold = true)
                Column(Modifier.weight(1f)) {
                    Label(item.name, size = 16, bold = true, lines = 2)
                    Gap(3)
                    Label(item.kind + if (item.enabled) uiText(R.string.extensioncenter_enabled) else uiText(R.string.extensioncenter_disabled),
                        size = 13, color = if (item.enabled) Active else Muted)
                    Label(item.scope.title, size = 13, color = Muted)
                    plan.warning(stage, item.key)?.let { Label(it, size = 13, color = Gold) }
                }
                if (items.size > 1) {
                    TinyButton(Glyph.ArrowUp, uiText(R.string.move_up, item.name), Body, 44, 19, canMove && index > 0) {
                        app.moveRewrite(stage, item.key, -1)
                    }
                    TinyButton(Glyph.ArrowDown, uiText(R.string.move_down, item.name), Body, 44, 19, canMove && index < items.lastIndex) {
                        app.moveRewrite(stage, item.key, 1)
                    }
                }
            }
            DividerLine()
        }
        if (items.size > 1) Note(uiText(R.string.order_changes_take_effect_immediately_no))
    }
}

package dev.axiomcap

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Checkbox
import io.github.suqi8.coui.kmp.basic.HorizontalDivider
import io.github.suqi8.coui.kmp.basic.RadioButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class Choice(val name: String, val id: String, val uid: Int) {
    fun matches(q: String) = name.contains(q, true) || id.contains(q, true) || uid.toString().contains(q)
}

// Consume only the upward motion left over at the end of the list. Otherwise the
// expanded sheet can bounce on a fling. Downward drags at the top still dismiss it.
private object AppListScrollBoundary : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) =
        Offset(0f, available.y.coerceAtMost(0f))

    override suspend fun onPostFling(consumed: Velocity, available: Velocity) =
        Velocity(0f, available.y.coerceAtMost(0f))
}

@Composable
fun CaptureTargetPicker(app: CapApp, close: () -> Unit) {
    val initial = remember { app.setup.apps }
    AppPickerSheet(app, initial.mode, initial.packages, uiText(R.string.select_target_apps), true, false, close) { mode, ids ->
        val apps = CaptureApps(mode, ids)
        when {
            app.debug || app.busy || apps == app.setup.apps -> close()
            initial != app.setup.apps -> app.message = uiText(R.string.target_changed_reopen_to_select_again)
            else -> app.workspace.save(json("target" to apps.selection()), done = close)
        }
    }
}

@Composable
internal fun UnpinTargetPicker(
    app: CapApp,
    initial: CaptureApps,
    close: () -> Unit,
    pick: (CaptureApps) -> Unit,
) {
    val initialIds = if (initial.mode == AppMode.INCLUDE) initial.packages else emptySet()
    AppPickerSheet(
        app = app,
        initialMode = AppMode.INCLUDE,
        initial = initialIds,
        title = uiText(R.string.custom_bypass_scope),
        multiple = true,
        allowDuringCapture = true,
        close = close,
        includeOnly = true,
        maxSelection = UnpinConfig.MAX_ACTIVE_APPS,
        excludePackages = UnpinConfig.BLOCKLIST,
    ) { _, ids ->
        pick(CaptureApps(AppMode.INCLUDE, ids))
        close()
    }
}

// Rules have a single application condition, independent of capture groups.
@Composable
fun AppPicker(
    app: CapApp, initial: String, close: () -> Unit, title: String = uiText(R.string.select_target_apps), pick: (String) -> Unit,
) {
    val mode = if (initial.isEmpty()) AppMode.ALL else AppMode.INCLUDE
    val initialIds = if (initial.isEmpty()) emptySet() else setOf(initial)
    AppPickerSheet(app, mode, initialIds, title, false, true, close) { _, ids ->
        pick(ids.singleOrNull().orEmpty())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppPickerSheet(
    app: CapApp, initialMode: AppMode, initial: Set<String>, title: String, multiple: Boolean,
    allowDuringCapture: Boolean, close: () -> Unit,
    includeOnly: Boolean = false,
    maxSelection: Int? = null,
    excludePackages: Set<String> = emptySet(),
    pick: (AppMode, Set<String>) -> Unit,
) {
    var mode by rememberSaveable { mutableStateOf(if (includeOnly) AppMode.INCLUDE else initialMode) }
    var selected by rememberSaveable { mutableStateOf(initial.toList()) }
    var search by rememberSaveable { mutableStateOf("") }
    var selectedOnly by rememberSaveable { mutableStateOf(false) }
    var groups by rememberSaveable { mutableStateOf(false) }
    val loaded by produceState<List<Choice>?>(null) {
        value = withContext(Dispatchers.IO) {
            val pm = app.packageManager
            app.launcherApps()
                .map {
                    Choice(it.loadLabel(pm).toString(), it.activityInfo.packageName, it.activityInfo.applicationInfo.uid)
                }
                .filter { it.id !in excludePackages }
                .sortedWith(compareBy({ it.id !in initial }, { it.name.lowercase() }))
                .toList()
        }
    }
    val choices = loaded.orEmpty()
    val members = remember(selected) { selected.toSet() }
    val missing = remember(loaded, members) {
        if (loaded == null || !multiple) emptySet() else members - choices.map { it.id }.toSet()
    }
    val matches = remember(choices, search, selectedOnly, members) {
        val query = search.trim()
        choices.filter { (!selectedOnly || it.id in members) && it.matches(query) }
    }
    val all = !includeOnly && mode == AppMode.ALL
    val excluding = !includeOnly && mode == AppMode.EXCLUDE
    val overLimit = maxSelection != null && !all && members.size > maxSelection
    val ready = (all || members.isNotEmpty() && (!multiple || loaded != null && missing.isEmpty())) && !overLimit
    val modes = when {
        includeOnly -> listOf(AppMode.INCLUDE)
        multiple -> AppMode.entries
        else -> listOf(AppMode.INCLUDE, AppMode.ALL)
    }
    // Switching to All inserts a scope summary above the first keyed app.
    // Start at the summary instead of anchoring the previous mode's first app.
    val list = key(mode) { rememberLazyListState() }
    fun resetFilter() {
        search = ""
        selectedOnly = false
        list.requestScrollToItem(0)
    }
    val actions = @Composable {
        SelectionBar(
            mode, members.size, selectedOnly,
            maxSelection = maxSelection,
            filter = {
                search = ""
                selectedOnly = it
                list.requestScrollToItem(0)
            },
            clear = { selected = emptyList(); resetFilter() },
            groups = { groups = true },
        )
    }
    val window = LocalWindowInfo.current.containerSize
    val inlineActions = multiple && with(LocalDensity.current) {
        window.height.toDp() < 460.dp && window.width.toDp() >= 560.dp
    }
    Sheet(
        title, close, scrollable = false, prioritizeInput = true,
        modifier = Modifier.fillMaxHeight(if (window.width > window.height) 1f else 0.9f),
        headerAction = { if (inlineActions) Box(Modifier.weight(1.7f)) { actions() } },
        footer = {
            Footer(uiText(R.string.confirm_selection), uiText(R.string.cancel), close, ready && (allowDuringCapture || !multiple || !app.busy && !app.debug && !app.workspace.saving)) {
                pick(mode, if (all) emptySet() else members)
            }
        },
    ) {
        val focus = LocalFocusManager.current
        val keyboard = WindowInsets.isImeVisible
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 520.dp
            val compact = maxHeight < 280.dp || keyboard
            val modeSelector = @Composable {
                Segments(modes.map { it.label }, modes.indexOf(mode)) {
                    focus.clearFocus()
                    mode = modes[it]
                    resetFilter()
                }
            }
            val searchBox = @Composable {
                Search(search, uiText(R.string.search_app_name_package_or_uid), Modifier.fillMaxWidth()) {
                    search = it
                    selectedOnly = false
                    list.requestScrollToItem(0)
                }
            }
            val showActions = multiple && !inlineActions && !keyboard
            val scrollHeader = maxHeight < 164.dp
            Column {
                val header = @Composable {
                    Gap(6)
                    if (wide) {
                        HLine(Modifier.gutter(), 12) {
                            if (!includeOnly) Box(Modifier.weight(1f)) { modeSelector() }
                            Box(Modifier.weight(1f)) { searchBox() }
                        }
                    } else {
                        if (!keyboard && !includeOnly) {
                            Box(Modifier.gutter()) { modeSelector() }
                            Gap(12)
                        }
                        Box(Modifier.gutter()) { searchBox() }
                    }
                }
                if (!scrollHeader) header()
                if (showActions && !compact) actions()
                if (!multiple && !compact) Section(if (all) uiText(R.string.all_apps_selected) else uiText(R.string.select_apps), if (all) uiText(R.string.excludes_this_app) else uiText(R.string.single_selection))
                if (!scrollHeader) DividerLine()
                LazyColumn(Modifier.weight(1f).nestedScroll(AppListScrollBoundary), state = list) {
                    if (scrollHeader) item { header(); DividerLine() }
                    // In short windows let the toolbar scroll with the results.
                    if (showActions && compact) item { actions() }
                    if (overLimit) item {
                        Note(uiText(R.string.unpin_picker_over_limit, members.size, maxSelection!!), true)
                    }
                    if (missing.isNotEmpty() && !all) item {
                        Note(uiText(R.string.remove_uninstalled_or_hidden_apps_before, missing.size), true)
                        for (id in missing) InfoRow(id, uiText(R.string.remove), color = Danger) {
                            selected = selected - id
                            if (selected.isEmpty()) selectedOnly = false
                        }
                    }
                    if (all && search.isEmpty() && !compact) item {
                        HLine(Modifier.fillMaxWidth().background(Paper).gutter().padding(vertical = 12.dp), 14) {
                            AppIcon("")
                            Column(Modifier.weight(1f)) {
                                Label(uiText(R.string.all_apps_except_self), size = 16, bold = true)
                                Gap(3)
                                Label(uiText(R.string.includes_background_apps_tap_an_app), size = 13, color = Muted)
                            }
                            IconLine(Glyph.CircleCheck, Active, 20)
                        }
                        DividerLine()
                    }
                    if (matches.isEmpty() && missing.isEmpty()) item {
                        Note(when {
                            loaded == null -> uiText(R.string.loading_apps)
                            choices.isEmpty() -> uiText(R.string.the_system_returned_no_selectable_apps)
                            else -> uiText(R.string.no_matches_check_the_name_package)
                        })
                    }
                    items(matches, key = { it.id }) { item ->
                        val checked = !all && item.id in members
                        val canPick = all || !multiple || checked || maxSelection == null || members.size < maxSelection
                        ChoiceRow(item, checked, all, multiple, excluding, enabled = canPick) {
                            if (!canPick) return@ChoiceRow
                            selected = when {
                                all || !multiple -> listOf(item.id)
                                checked -> selected - item.id
                                else -> selected + item.id
                            }
                            if (all) mode = AppMode.INCLUDE
                            if (selected.isEmpty()) selectedOnly = false
                            focus.clearFocus()
                        }
                    }
                }
                if (multiple && !compact) {
                    if (includeOnly && maxSelection != null) {
                        Note(uiText(R.string.unpin_picker_hint, maxSelection))
                    } else {
                        PickerHint(app.setup, mode, members.size)
                    }
                }
            }
        }
    }
    if (groups) AppGroupSheet(app, if (all) emptySet() else members, excluding, { groups = false }) { group ->
        if (all) mode = AppMode.INCLUDE
        selected = group.packages.filter { it !in excludePackages }
        resetFilter()
        selectedOnly = selected.isNotEmpty()
        groups = false
    }
}

@Composable
private fun SelectionBar(
    mode: AppMode, count: Int, selectedOnly: Boolean,
    maxSelection: Int? = null,
    filter: (Boolean) -> Unit, clear: () -> Unit, groups: () -> Unit,
) {
    HLine(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp).heightIn(min = 50.dp), 2) {
        val summary = when (mode) {
            AppMode.ALL -> uiText(R.string.all_apps_selected)
            AppMode.EXCLUDE -> uiText(R.string.excluded_count, count)
            AppMode.INCLUDE -> if (maxSelection != null) uiText(R.string.selected_count_limited, count, maxSelection) else uiText(R.string.selected_count, count)
        }
        if (mode == AppMode.ALL || count == 0) Label(summary, Modifier.weight(1f), bold = true)
        else {
            HLine(Modifier.weight(1f).heightIn(min = 46.dp)
                .toggleable(selectedOnly, role = Role.Checkbox, onValueChange = filter)
                .semantics { contentDescription = if (selectedOnly) uiText(R.string.show_all_apps) else uiText(R.string.show_selected_apps_only) }, 4) {
                Label(if (selectedOnly) uiText(R.string.show_all) else summary, color = if (selectedOnly) Active else Ink, bold = true)
                IconLine(Glyph.ListFilter, if (selectedOnly) Active else Muted, 16)
            }
            Link(uiText(R.string.clear), Muted, click = clear)
        }
        Link(uiText(R.string.saved_groups), Active, Glyph.Bookmark, groups)
    }
}

@Composable
private fun ChoiceRow(
    item: Choice, checked: Boolean, all: Boolean, multiple: Boolean, excluding: Boolean,
    enabled: Boolean = true, click: () -> Unit,
) {
    val selection = when {
        all -> Modifier.selectable(false, enabled = enabled, role = Role.Button, onClick = click)
        multiple -> Modifier.toggleable(checked, enabled = enabled, role = Role.Checkbox) { click() }
        else -> Modifier.selectable(checked, enabled = enabled, role = Role.RadioButton, onClick = click)
    }
    val background = animateColorAsState(if (!checked) Paper else if (excluding) Amber else Wash, tween(180), label = "app selection")
    HLine(
        Modifier.fillMaxWidth().drawBehind { drawRect(background.value) }
            .then(selection).gutter().heightIn(min = 72.dp).padding(vertical = 8.dp),
        14,
    ) {
        AppIdentity(item.id, item.name)
        when {
            all -> IconLine(Glyph.Plus, Muted, 19)
            multiple -> Checkbox(ToggleableState(checked), null, enabled = enabled)
            else -> RadioButton(checked, null, enabled = enabled)
        }
    }
    HorizontalDivider(Modifier.padding(start = 75.dp, end = 18.dp), color = Hair)
}

@Composable
private fun PickerHint(setup: Setup, mode: AppMode, count: Int) {
    val text = when {
        mode == AppMode.EXCLUDE -> uiText(R.string.select_apps_to_skip_all_other)
        mode == AppMode.INCLUDE -> uiText(R.string.select_one_or_more_apps_to)
        else -> uiText(R.string.tap_confirm_selection_to_apply)
    }
    val hint = when {
        setup.capabilities.controlsTraffic -> if (mode == AppMode.ALL) "" else uiText(R.string.apps_sharing_a_uid_are_routed)
        !setup.managed -> uiText(R.string.manual_subscriptions_filter_incoming_messages_only)
        mode == AppMode.INCLUDE && count == 1 -> uiText(R.string.ecapture_collects_by_target_uid)
        mode == AppMode.ALL -> uiText(R.string.ecapture_collects_all_traffic_including_unknown)
        else -> uiText(R.string.ecapture_filters_all_events_by_process)
    }
    Note(text + hint)
}

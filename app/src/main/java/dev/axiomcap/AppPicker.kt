package dev.axiomcap

import android.content.Intent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class Choice(val name: String, val id: String, val uid: Int) {
    fun matches(q: String) = name.contains(q, true) || id.contains(q, true) || uid.toString().contains(q)
}

@Composable
fun CaptureTargetPicker(app: CapApp, close: () -> Unit) {
    val initial = remember { app.setup.apps }
    AppPickerSheet(app, initial.mode, initial.packages, "选择目标应用", true, false, close) { mode, ids ->
        val apps = CaptureApps(mode, ids)
        when {
            app.debug || app.busy || apps == app.setup.apps -> close()
            initial != app.setup.apps -> app.message = "目标已变更，请重新打开后选择。"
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
    AppPickerSheet(app, initial.mode, initial.packages, "自定义绕过范围", true, true, close) { mode, ids ->
        pick(CaptureApps(mode, ids))
        close()
    }
}

// Rules and guard have a single application condition, independent of capture groups.
@Composable
fun AppPicker(
    app: CapApp, initial: String, close: () -> Unit, title: String = "选择目标应用", pick: (String) -> Unit,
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
    allowDuringCapture: Boolean, close: () -> Unit, pick: (AppMode, Set<String>) -> Unit,
) {
    var mode by rememberSaveable { mutableStateOf(initialMode) }
    var selected by rememberSaveable { mutableStateOf(initial.toList()) }
    var search by rememberSaveable { mutableStateOf("") }
    var selectedOnly by rememberSaveable { mutableStateOf(false) }
    var groups by rememberSaveable { mutableStateOf(false) }
    val loaded by produceState<List<Choice>?>(null) {
        value = withContext(Dispatchers.IO) {
            val pm = app.packageManager
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .filter { it.activityInfo.packageName != app.packageName }
                .distinctBy { it.activityInfo.packageName }
                .map {
                    Choice(it.loadLabel(pm).toString(), it.activityInfo.packageName, it.activityInfo.applicationInfo.uid)
                }
                .sortedWith(compareBy({ it.id !in initial }, { it.name.lowercase() }))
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
    val all = mode == AppMode.ALL
    val excluding = mode == AppMode.EXCLUDE
    val ready = all || members.isNotEmpty() && (!multiple || loaded != null && missing.isEmpty())
    val modes = if (multiple) AppMode.entries else listOf(AppMode.INCLUDE, AppMode.ALL)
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
            Footer("确认选择", "取消", close, ready && (allowDuringCapture || !multiple || !app.busy && !app.debug && !app.workspace.saving)) {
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
                Search(search, "搜索应用名称、包名或 UID", Modifier.fillMaxWidth()) {
                    search = it
                    selectedOnly = false
                    list.requestScrollToItem(0)
                }
            }
            val showActions = multiple && !inlineActions && !keyboard
            Column {
                Gap(6)
                if (wide) {
                    HLine(Modifier.gutter(), 12) {
                        Box(Modifier.weight(1f)) { modeSelector() }
                        Box(Modifier.weight(1f)) { searchBox() }
                    }
                } else {
                    if (!keyboard) {
                        Box(Modifier.gutter()) { modeSelector() }
                        Gap(12)
                    }
                    Box(Modifier.gutter()) { searchBox() }
                }
                if (showActions && !compact) actions()
                if (!multiple && !compact) Section(if (all) "已选全部应用" else "选择应用", if (all) "不含自身" else "单选")
                DividerLine()
                LazyColumn(Modifier.weight(1f), state = list) {
                    // In short windows let the toolbar scroll with the results.
                    if (showActions && compact) item { actions() }
                    if (missing.isNotEmpty() && !all) item {
                        Note("${missing.size} 个应用已卸载或不可见，请移除后再确认。", true)
                        for (id in missing) InfoRow(id, "移除", color = Danger) {
                            selected = selected - id
                            if (selected.isEmpty()) selectedOnly = false
                        }
                    }
                    if (all && search.isEmpty() && !compact) item {
                        HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 12.dp), 14) {
                            AppIcon("")
                            Column(Modifier.weight(1f)) {
                                Label("全部应用（不含自身）", size = 16, bold = true)
                                Gap(3)
                                Label("包含后台应用。点下方应用改为指定范围。", size = 13, color = Muted)
                            }
                            IconLine(Glyph.CircleCheck, Ink, 20)
                        }
                        DividerLine()
                    }
                    if (matches.isEmpty() && missing.isEmpty()) item {
                        Note(when {
                            loaded == null -> "正在读取应用列表…"
                            choices.isEmpty() -> "系统未返回可选择的应用。"
                            else -> "没有匹配的应用，请检查名称、包名或 UID。"
                        })
                    }
                    items(matches, key = { it.id }) { item ->
                        val checked = !all && item.id in members
                        ChoiceRow(item, checked, all, multiple, excluding) {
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
                if (multiple && !compact) PickerHint(app.setup, mode, members.size)
            }
        }
    }
    if (groups) AppGroupSheet(app, if (all) emptySet() else members, excluding, { groups = false }) { group ->
        if (all) mode = AppMode.INCLUDE
        selected = group.packages.toList()
        resetFilter()
        selectedOnly = true
        groups = false
    }
}

@Composable
private fun SelectionBar(
    mode: AppMode, count: Int, selectedOnly: Boolean,
    filter: (Boolean) -> Unit, clear: () -> Unit, groups: () -> Unit,
) {
    HLine(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp).heightIn(min = 50.dp), 2) {
        val summary = when (mode) {
            AppMode.ALL -> "已选全部应用"
            AppMode.EXCLUDE -> "已排除 $count 个"
            AppMode.INCLUDE -> "已选 $count 个"
        }
        if (mode == AppMode.ALL || count == 0) Label(summary, Modifier.weight(1f), bold = true)
        else {
            HLine(Modifier.weight(1f).heightIn(min = 46.dp)
                .toggleable(selectedOnly, role = Role.Checkbox, onValueChange = filter)
                .semantics { contentDescription = if (selectedOnly) "显示所有应用" else "只看已选应用" }, 4) {
                Label(if (selectedOnly) "显示全部" else summary, color = if (selectedOnly) Active else Ink, bold = true)
                IconLine(Glyph.ListFilter, if (selectedOnly) Active else Muted, 16)
            }
            Link("清空", Muted, click = clear)
        }
        Link("常用分组", Active, Glyph.Bookmark, groups)
    }
}

@Composable
private fun ChoiceRow(item: Choice, checked: Boolean, all: Boolean, multiple: Boolean, excluding: Boolean, click: () -> Unit) {
    val selection = when {
        all -> Modifier.selectable(false, role = Role.Button, onClick = click)
        multiple -> Modifier.toggleable(checked, role = Role.Checkbox) { click() }
        else -> Modifier.selectable(checked, role = Role.RadioButton, onClick = click)
    }
    HLine(
        Modifier.fillMaxWidth().background(if (checked) if (excluding) Amber else Wash else Paper)
            .then(selection).gutter().heightIn(min = 72.dp).padding(vertical = 8.dp),
        14,
    ) {
        AppIdentity(item.id, item.name)
        when {
            all -> IconLine(Glyph.Plus, Muted, 19)
            multiple -> Checkbox(checked, null)
            else -> RadioButton(checked, null)
        }
    }
    HorizontalDivider(Modifier.padding(start = 75.dp, end = 18.dp), color = Hair)
}

@Composable
private fun PickerHint(setup: Setup, mode: AppMode, count: Int) {
    val text = when {
        mode == AppMode.EXCLUDE -> "勾选要跳过的应用，其余应用都在抓包范围内。"
        mode == AppMode.INCLUDE -> "可多选，只抓勾选的应用。"
        else -> "点「确认选择」后生效。"
    }
    val hint = when {
        setup.capabilities.controlsTraffic -> if (mode == AppMode.ALL) "" else "共享 UID 的应用会一起分流。"
        !setup.managed -> "手动订阅只筛选收到的消息，不改变采集器范围。"
        mode == AppMode.INCLUDE && count == 1 -> "eCapture 按目标 UID 采集。"
        mode == AppMode.ALL -> "eCapture 采集全局流量，保留未知来源。"
        else -> "eCapture 从全局事件中按进程名筛选，跳过未知来源。"
    }
    Note(text + hint)
}

package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

@Composable
internal fun AppGroupSheet(
    app: CapApp, selected: Set<String>, excluding: Boolean, close: () -> Unit, apply: (AppGroup) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var renaming by rememberSaveable { mutableStateOf("") }
    var removing by remember { mutableStateOf<AppGroup?>(null) }
    var replacing by remember { mutableStateOf<AppGroup?>(null) }
    val groups = app.appGroups
    var revision by rememberSaveable { mutableStateOf(app.workspace.saved.revision) }
    val current = groups.find { it.name == renaming }
    val duplicate = groups.find { it.name == name.trim() }
    fun reset() {
        name = ""
        renaming = ""
    }
    fun save(next: AppGroup) {
        app.saveAppGroups(listOf(next) + groups.filterNot { it.name == next.name || it == current }, revision) {
            revision = app.workspace.saved.revision
            reset()
        }
    }
    Sheet("常用分组", close, prioritizeInput = true, footer = {
        if (selected.isNotEmpty() || current != null) {
            val focus = LocalFocusManager.current
            Footer(
                when {
                    current != null -> "确认改名"
                    duplicate != null -> "更新分组"
                    else -> "保存为分组"
                },
                "取消", { if (current != null) reset() else close() },
                enabled = !app.workspace.saving && name.isNotBlank() && (duplicate == null || current == null && selected != duplicate.packages),
            ) {
                focus.clearFocus()
                if (duplicate == null) save(AppGroup(name.trim(), current?.packages ?: selected))
                else replacing = duplicate
            }
        }
    }) {
        if (selected.isNotEmpty() || current != null) {
            Section(if (current == null) "保存当前选择" else "编辑分组", "${current?.packages?.size ?: selected.size} 个应用")
            Entry(name, Modifier.fillMaxWidth().gutter(), "分组名称", mono = false) {
                if (it.length <= 32) name = it
            }
            when {
                duplicate != null && current != null && duplicate != current -> Note("已有同名分组，请换一个名称。", true)
                current == null && duplicate != null && duplicate.packages == selected -> Note("该分组已包含相同的应用。")
                current == null -> Note("分组只保存应用名单。输入已有名称可以更新成员。")
                else -> {
                    Note(memberNames(current.packages))
                    if (name == current.name && selected.isNotEmpty() && selected != current.packages) {
                        InfoRow("更新成员", "使用当前选择的 ${selected.size} 个应用") { replacing = current }
                    }
                }
            }
        } else Note("先勾选应用，再到这里保存为分组。")
        if (groups.isNotEmpty() && current == null) {
            Section(if (excluding) "选择分组排除" else "选择分组抓包", "${groups.size} 个分组")
            Note("点分组替换当前选择，仍可增减应用，确认选择后生效。")
            for (group in groups) {
                HLine(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp), 0) {
                    Column(Modifier.weight(1f).clickable(role = Role.Button) { apply(group) }.padding(vertical = 12.dp)) {
                        Label(group.name, size = 16, bold = true, lines = 1)
                        Gap(3)
                        Label("${group.packages.size} 个 · ${memberNames(group.packages)}", size = 13, color = Muted, lines = 2)
                    }
                    TinyButton(Glyph.Pencil, "编辑分组 ${group.name}", Muted, 44, 18) {
                        renaming = group.name
                        name = group.name
                    }
                    TinyButton(Glyph.CircleMinus, "删除分组 ${group.name}", Danger, 44, 18) { removing = group }
                }
                DividerLine()
            }
        }
    }
    removing?.let { group ->
        Confirm("删除分组", "移除「${group.name}」，当前选择和已保存的抓包记录不受影响。", "删除", { removing = null }) {
            app.saveAppGroups(groups - group, revision) { revision = app.workspace.saved.revision }
        }
    }
    replacing?.let { group ->
        Confirm("更新分组", "用当前勾选的 ${selected.size} 个应用替换「${group.name}」的 ${group.packages.size} 个成员。", "更新",
            { replacing = null }) { save(group.copy(packages = selected)) }
    }
}

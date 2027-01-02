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
    Sheet(uiText(R.string.saved_groups), close, prioritizeInput = true, footer = {
        if (selected.isNotEmpty() || current != null) {
            val focus = LocalFocusManager.current
            Footer(
                when {
                    current != null -> uiText(R.string.confirm_rename)
                    duplicate != null -> uiText(R.string.update_group)
                    else -> uiText(R.string.save_as_group)
                },
                uiText(R.string.cancel), { if (current != null) reset() else close() },
                enabled = !app.workspace.saving && name.isNotBlank() && (duplicate == null || current == null && selected != duplicate.packages),
            ) {
                focus.clearFocus()
                if (duplicate == null) save(AppGroup(name.trim(), current?.packages ?: selected))
                else replacing = duplicate
            }
        }
    }) {
        if (selected.isNotEmpty() || current != null) {
            Section(if (current == null) uiText(R.string.save_selection) else uiText(R.string.edit_group), uiText(R.string.apps_count, current?.packages?.size ?: selected.size))
            Entry(name, Modifier.fillMaxWidth().gutter(), uiText(R.string.group_name), mono = false) {
                if (it.length <= 32) name = it
            }
            when {
                duplicate != null && current != null && duplicate != current -> Note(uiText(R.string.name_already_in_use_choose_another), true)
                current == null && duplicate != null && duplicate.packages == selected -> Note(uiText(R.string.this_group_already_contains_the_same))
                current == null -> Note(uiText(R.string.groups_store_app_lists_only_enter))
                else -> {
                    Note(memberNames(current.packages))
                    if (name == current.name && selected.isNotEmpty() && selected != current.packages) {
                        InfoRow(uiText(R.string.update_members), uiText(R.string.use_selected_apps, selected.size)) { replacing = current }
                    }
                }
            }
        } else Note(uiText(R.string.select_apps_first_then_return_here))
        if (groups.isNotEmpty() && current == null) {
            Section(if (excluding) uiText(R.string.choose_group_to_exclude) else uiText(R.string.choose_group_to_capture), uiText(R.string.groups, groups.size))
            Note(uiText(R.string.tap_a_group_to_replace_your))
            GroupCard {
                groups.forEachIndexed { index, group ->
                    if (index > 0) DividerLine()
                    HLine(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp), 0) {
                        Column(Modifier.weight(1f).clickable(role = Role.Button) { apply(group) }.padding(vertical = 12.dp)) {
                            Label(group.name, size = 16, bold = true, lines = 1)
                            Gap(3)
                            Label(uiText(R.string.group_size_label, group.packages.size, memberNames(group.packages)), size = 13, color = Muted, lines = 2)
                        }
                        TinyButton(Glyph.Pencil, uiText(R.string.appgroups_edit_group, group.name), Muted, 44, 18) {
                            renaming = group.name
                            name = group.name
                        }
                        TinyButton(Glyph.CircleMinus, uiText(R.string.delete_group, group.name), Danger, 44, 18) { removing = group }
                    }
                }
            }
        }
    }
    removing?.let { group ->
        Confirm(uiText(R.string.appgroups_delete_group), uiText(R.string.remove_your_current_selection_and_saved, group.name), uiText(R.string.delete), { removing = null }) {
            app.saveAppGroups(groups - group, revision) { revision = app.workspace.saved.revision }
        }
    }
    replacing?.let { group ->
        Confirm(uiText(R.string.update_group), uiText(R.string.replace_the_members_of_with_the, selected.size, group.name, group.packages.size), uiText(R.string.update),
            { replacing = null }) { save(group.copy(packages = selected)) }
    }
}

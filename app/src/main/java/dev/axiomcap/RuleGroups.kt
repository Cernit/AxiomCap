package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Checkbox
import java.util.UUID
import org.json.JSONArray

// Only membership lives here. Always resolve names, scopes and effective
// switches from the existing configuration, including changes from the desktop.
internal data class RuleGroup(val id: String, val name: String, val keys: Set<String>)

internal data class RuleMember(
    val key: String, val name: String, val kind: String, val scope: String,
    val enabled: Boolean,
)

private val Json.ruleKey get() = "rule:" + str("ID")
private fun Json.member() = RuleMember(ruleKey, str("Name"), uiText(R.string.breakpoints), conditions(), optBoolean("Enabled"))

private fun UserScript.member() = RuleMember(extensionKey, name, kindTitle, "$phase · $scope", enabled)

internal class RuleGroups(private val app: CapApp) {
    private val prefs by lazy { app.getSharedPreferences("rule_groups", 0) }
    private val state by lazy {
        mutableStateOf(runCatching {
            JSONArray(prefs.getString("groups", "[]")).objects().map {
                RuleGroup(it.getString("id"), it.getString("name"), it.getJSONArray("keys").strings())
            }
        }.getOrDefault(emptyList()))
    }
    val groups get() = state.value
    val members by derivedStateOf {
        app.rules.map { it.member() } + app.scripts.map { it.member() }
    }

    fun save(group: RuleGroup): Boolean {
        if (group.name.isBlank() || group.name.length > 40 || group.keys.isEmpty() ||
            groups.any { it.id != group.id && it.name == group.name }) {
            app.message = uiText(R.string.choose_a_unique_group_name_and)
            return false
        }
        val next = if (groups.any { it.id == group.id }) groups.map { if (it.id == group.id) group else it }
            else groups + group
        return write(next)
    }

    fun remove(id: String) = write(groups.filterNot { it.id == id })

    private fun write(next: List<RuleGroup>): Boolean {
        val data = JSONArray(next.map { json("id" to it.id, "name" to it.name, "keys" to JSONArray(it.keys)) })
        // A failed SharedPreferences commit may already have changed its
        // memory map. Use the same rollback as the other workspace settings.
        try {
            if (!writeDocument(prefs, mapOf("groups" to data.toString()))) {
                app.message = uiText(R.string.save_failed_the_original_group_was)
                return false
            }
        } catch (e: IllegalStateException) {
            app.message = e.message ?: uiText(R.string.couldnt_save_rule_group)
            return false
        }
        state.value = next
        return true
    }

    fun preview(group: RuleGroup, enable: Boolean) = GroupChange(group, enable,
        members.filter { it.key in group.keys && it.enabled != enable },
        app.workspace.revision("rules"), app.workspace.revision("extensions"))

    // Use the same validated writes as the individual switches. A group has
    // no independent enabled bit which could drift away from the real rules.
    fun apply(change: GroupChange): Boolean {
        if (app.busy || app.workspace.saving || app.plugins.busy ||
            change.group !in groups || change != preview(change.group, change.enable)) {
            app.message = uiText(R.string.settings_changed_or_are_being_saved)
            return false
        }
        val keys = change.items.mapTo(mutableSetOf()) { it.key }
        val before = app.rules
        val native = before.any { it.ruleKey in keys }
        if (native && !app.saveRules(before.map {
            if (it.ruleKey in keys) it.copy().put("Enabled", change.enable) else it
        }, change.rulesRevision)) return false
        if (app.scripts.any { it.extensionKey in keys } && !app.updateScripts(app.scripts.map {
                if (it.extensionKey in keys) it.copy(enabled = change.enable) else it
            }, change.scriptRevision)) {
            if (native && !app.saveRules(before)) app.message = uiText(R.string.some_changes_failed_check_the_switches)
            return false
        }
        return true
    }
}

internal data class GroupChange(
    val group: RuleGroup, val enable: Boolean, val items: List<RuleMember>,
    val rulesRevision: String, val scriptRevision: String,
)

@Composable
internal fun RuleGroupPage(app: CapApp, back: () -> Unit) {
    val lib = app.ruleGroups
    var editing by rememberSaveable { mutableStateOf("") }
    var removing by remember { mutableStateOf<RuleGroup?>(null) }
    var pending by remember { mutableStateOf<GroupChange?>(null) }
    Page(uiText(R.string.rule_groups), back, action = {
        if (lib.members.isNotEmpty()) Link(uiText(R.string.rulegroups_label_new), Active, Glyph.Plus) { editing = "new" }
    }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
            item { Note(uiText(R.string.rule_groups_apply_across_sessions_rules)) }
            if (lib.groups.isEmpty()) item {
                if (lib.members.isEmpty()) {
                    Empty(Glyph.ListFilter, uiText(R.string.no_rules_to_group), uiText(R.string.add_rules_before_grouping)) {
                        Act(uiText(R.string.back_to_rules), Modifier.widthIn(min = 144.dp), click = back)
                    }
                } else {
                    Empty(Glyph.ListFilter, uiText(R.string.no_rule_groups_yet), uiText(R.string.group_rules_description)) {
                        Act(uiText(R.string.new_rule_group), Modifier.widthIn(min = 144.dp), icon = Glyph.Plus) { editing = "new" }
                    }
                }
            }
            items(lib.groups, key = { it.id }) { group ->
                val rows = lib.members.filter { it.key in group.keys }
                val on = rows.count { it.enabled }
                val menu = remember { OverflowMenu() }
                HLine(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp).heightIn(min = 48.dp)) {
                    Label(group.name, Modifier.weight(1f), 16, bold = true)
                    Tag(uiText(R.string.rulegroups_enabled, on, rows.size), if (on > 0) Tone.ORANGE else Tone.NEUTRAL)
                    menu.Button(uiText(R.string.rule_group_actions)) {
                        Item(uiText(R.string.edit_group), Glyph.Pencil) { editing = group.id }
                        Item(uiText(R.string.appgroups_delete_group), Glyph.CircleMinus, destructive = true) { removing = group }
                    }
                }
                GroupCard {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                        for (member in rows) HLine(Modifier.fillMaxWidth().heightIn(min = 34.dp)) {
                            Label(member.kind, size = 12, color = Muted)
                            Label(member.name, Modifier.weight(1f), 14, lines = 2)
                            Label(if (member.enabled) uiText(R.string.rulegroups_enabled_value) else uiText(R.string.rulegroups_disabled), size = 12,
                                color = if (member.enabled) Active else Muted)
                        }
                        if (rows.size < group.keys.size) Label(uiText(R.string.removed_rules, group.keys.size - rows.size), size = 13, color = Gold)
                    }
                    DividerLine(false)
                    HLine(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
                        DockAction(uiText(R.string.rulegroups_edit), Glyph.Pencil, Modifier.weight(.8f)) { editing = group.id }
                        DockAction(uiText(R.string.disable_all), null, Modifier.weight(1f), enabled = on > 0) { pending = lib.preview(group, false) }
                        DockAction(uiText(R.string.enable_all), null, Modifier.weight(1f), Active, on < rows.size) { pending = lib.preview(group, true) }
                    }
                }
                Gap(8)
            }
        }
    }
    if (editing.isNotEmpty()) {
        val current = lib.groups.find { it.id == editing }
        var name by rememberSaveable(editing) { mutableStateOf(current?.name.orEmpty()) }
        var chosen by rememberSaveable(editing) { mutableStateOf(current?.keys.orEmpty().toList()) }
        val keys = lib.members.filter { it.key in chosen }.mapTo(mutableSetOf()) { it.key }
        val collision = lib.groups.any { it.id != editing && it.name == name.trim() }
        Sheet(if (current == null) uiText(R.string.new_rule_group) else uiText(R.string.edit_rule_group), { editing = "" }, footer = {
            Footer(uiText(R.string.save_group), uiText(R.string.cancel), { editing = "" }, !collision && name.isNotBlank() && keys.isNotEmpty()) {
                if (lib.save(RuleGroup(current?.id ?: UUID.randomUUID().toString(), name.trim(), keys))) editing = ""
            }
        }) {
            Gap(8)
            Entry(name, Modifier.fillMaxWidth().gutter(), uiText(R.string.rulegroups_group_name), mono = false) { if (it.length <= 40) name = it }
            if (collision) Note(uiText(R.string.name_already_in_use), true)
            if (lib.members.isEmpty()) Note(uiText(R.string.create_rules_first))
            for ((kind, rows) in lib.members.groupBy { it.kind }) {
                Section(kind)
                GroupCard {
                    rows.forEachIndexed { index, row ->
                        if (index > 0) DividerLine()
                        HLine(Modifier.fillMaxWidth().toggleable(row.key in chosen, role = Role.Checkbox) { checked ->
                            chosen = if (checked) chosen + row.key else chosen - row.key
                        }.heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 10.dp), 12) {
                            Checkbox(ToggleableState(row.key in chosen), null)
                            Column(Modifier.weight(1f)) {
                                Label(row.name, bold = true)
                                Label(row.scope, size = 13, color = Muted, lines = 2)
                            }
                        }
                    }
                }
            }
        }
    }
    removing?.let { group ->
        Confirm(uiText(R.string.rulegroups_delete, group.name), uiText(R.string.rules_and_their_enabled_states_will), uiText(R.string.appgroups_delete_group), { removing = null }) {
            lib.remove(group.id)
        }
    }
    pending?.let { change ->
        val action = if (change.enable) uiText(R.string.enable) else uiText(R.string.disable)
        val enabling = app.scripts.filter { script -> change.enable && change.items.any { it.key == script.extensionKey } }
        val scripts = enabling.any { it.decision == null }
        val blocks = enabling.any { it.decision == RewriteKind.BLOCK }
        Confirm(uiText(R.string.all_items_in, action, change.group.name, change.items.size),
            uiText(R.string.changes_apply_to_current_and_future) +
                (if (blocks) uiText(R.string.group_block_warning) else "") +
                if (scripts) uiText(R.string.scripts_can_read_urls_and_bodies) else "",
            uiText(R.string.confirm, action), { pending = null }, preview = {
                for (row in change.items) {
                    Label(row.kind + " · " + row.name, bold = true)
                    Label(row.scope, size = 13, color = Muted)
                    if (scripts && row.key.startsWith("script:")) EnableWarnings(app.rewritePlan, row.key)
                }
            }) { lib.apply(change) }
    }
}

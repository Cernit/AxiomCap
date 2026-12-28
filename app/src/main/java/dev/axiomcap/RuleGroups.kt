package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import java.util.UUID

// Only membership lives here. Always resolve names, scopes and effective
// switches from the existing configuration, including changes from the desktop.
internal data class RuleGroup(val id: String, val name: String, val keys: Set<String>)

internal data class RuleMember(
    val key: String, val name: String, val kind: String, val scope: String,
    val enabled: Boolean, val suspended: Boolean = false,
)

private val Json.ruleKey get() = "rule:" + str("ID")
private fun Json.member() = RuleMember(ruleKey, str("Name"), when {
    isBreakpoint() -> "断点"
    else -> "日常防护"
}, conditions(), optBoolean("Enabled"), !isBreakpoint() && deep())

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
        app.rules.filterNot { it.has("CaptureSession") }.map { it.member() } + app.scripts.map { it.member() }
    }

    fun save(group: RuleGroup): Boolean {
        if (group.name.isBlank() || group.name.length > 40 || group.keys.isEmpty() ||
            groups.any { it.id != group.id && it.name == group.name }) {
            app.message = "请填写不同的组名并选择规则。"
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
                app.message = "保存规则组失败，已保留原分组。"
                return false
            }
        } catch (e: IllegalStateException) {
            app.message = e.message ?: "保存规则组失败。"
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
            app.message = "配置已变更或正在保存，请重新核对。"
            return false
        }
        val keys = change.items.mapTo(mutableSetOf()) { it.key }
        if (change.enable && change.items.any { it.suspended }) {
            app.message = "部分防护规则包含不可见字段，请先编辑这些规则。"
            return false
        }
        val before = app.rules
        val native = before.any { it.ruleKey in keys }
        if (native && !app.saveRules(before.map {
            if (it.ruleKey in keys) it.copy().put("Enabled", change.enable) else it
        }, change.rulesRevision)) return false
        if (app.scripts.any { it.extensionKey in keys } && !app.updateScripts(app.scripts.map {
                if (it.extensionKey in keys) it.copy(enabled = change.enable) else it
            }, change.scriptRevision)) {
            if (native && !app.saveRules(before)) app.message = "更改仅部分完成，请核对组内开关。"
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
    Page("规则组", back, action = {
        if (lib.members.isNotEmpty()) Link("新建", Active, Glyph.Plus) { editing = "new" }
    }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
            item { Note("规则组全局共用。同一条规则可加入多个组，开关同步。切换会话不改变开关。") }
            if (lib.groups.isEmpty()) item {
                if (lib.members.isEmpty()) {
                    Empty(Glyph.ListFilter, "还没有可分组的规则", "先添加断点、改写脚本或日常防护规则，再来这里分组。") {
                        Act("返回规则", Modifier.widthIn(min = 144.dp), click = back)
                    }
                } else {
                    Empty(Glyph.ListFilter, "还没有规则组", "选择常用的断点、改写脚本或日常防护规则，集中管理。") {
                        Act("新建规则组", Modifier.widthIn(min = 144.dp), icon = Glyph.Plus) { editing = "new" }
                    }
                }
            }
            items(lib.groups, key = { it.id }) { group ->
                val rows = lib.members.filter { it.key in group.keys }
                val on = rows.count { it.enabled }
                val menu = remember { OverflowMenu() }
                GroupCard {
                    HLine(Modifier.fillMaxWidth().padding(start = 15.dp, end = 5.dp, top = 6.dp)) {
                        Label(group.name, Modifier.weight(1f), 16, bold = true)
                        Tag("已启用 $on / ${rows.size}", if (on > 0) Tone.ORANGE else Tone.NEUTRAL)
                        menu.Button("规则组操作") {
                            Item("编辑分组", Glyph.Pencil) { editing = group.id }
                            Item("删除分组", Glyph.CircleMinus, destructive = true) { removing = group }
                        }
                    }
                    Column(Modifier.padding(horizontal = 15.dp, vertical = 6.dp)) {
                        for (member in rows) HLine(Modifier.fillMaxWidth().heightIn(min = 30.dp)) {
                            Label(member.kind, size = 12, color = Muted)
                            Label(member.name, Modifier.weight(1f), 14, lines = 2)
                            Label(if (member.enabled) "已启用" else "已停用", size = 12,
                                color = if (member.enabled) Active else Muted)
                        }
                        if (rows.size < group.keys.size) Label("${group.keys.size - rows.size} 条规则已移除", size = 13, color = Gold)
                    }
                    DividerLine(false)
                    HLine(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                        DockAction("编辑", Glyph.Pencil, Modifier.weight(.8f)) { editing = group.id }
                        DockAction("全部停用", null, Modifier.weight(1f), enabled = on > 0) { pending = lib.preview(group, false) }
                        DockAction("全部启用", null, Modifier.weight(1f), Active, on < rows.size) { pending = lib.preview(group, true) }
                    }
                }
                Gap(12)
            }
        }
    }
    if (editing.isNotEmpty()) {
        val current = lib.groups.find { it.id == editing }
        var name by rememberSaveable(editing) { mutableStateOf(current?.name.orEmpty()) }
        var chosen by rememberSaveable(editing) { mutableStateOf(current?.keys.orEmpty().toList()) }
        val keys = lib.members.filter { it.key in chosen }.mapTo(mutableSetOf()) { it.key }
        val collision = lib.groups.any { it.id != editing && it.name == name.trim() }
        Sheet(if (current == null) "新建规则组" else "编辑规则组", { editing = "" }, footer = {
            Footer("保存分组", "取消", { editing = "" }, !collision && name.isNotBlank() && keys.isNotEmpty()) {
                if (lib.save(RuleGroup(current?.id ?: UUID.randomUUID().toString(), name.trim(), keys))) editing = ""
            }
        }) {
            Entry(name, Modifier.fillMaxWidth().gutter(), "组名", mono = false) { if (it.length <= 40) name = it }
            if (collision) Note("此名称已使用。", true)
            if (lib.members.isEmpty()) Note("请先在「规则」中创建断点、改写或防护规则。")
            for ((kind, rows) in lib.members.groupBy { it.kind }) {
                Section(kind)
                for (row in rows) {
                    HLine(Modifier.fillMaxWidth().toggleable(row.key in chosen, role = Role.Checkbox) { checked ->
                        chosen = if (checked) chosen + row.key else chosen - row.key
                    }.gutter().padding(vertical = 8.dp)) {
                        Checkbox(row.key in chosen, onCheckedChange = null)
                        Column(Modifier.weight(1f)) {
                            Label(row.name, bold = true)
                            Label(row.scope, size = 13, color = Muted, lines = 2)
                        }
                    }
                }
            }
        }
    }
    removing?.let { group ->
        Confirm("删除「${group.name}」？", "组内规则和启用状态会保留。", "删除分组", { removing = null }) {
            lib.remove(group.id)
        }
    }
    pending?.let { change ->
        val action = if (change.enable) "启用" else "停用"
        val scripts = change.enable && change.items.any { it.key.startsWith("script:") }
        Confirm("$action「${change.group.name}」中的 ${change.items.size} 项？",
            "更改适用于当前及以后的匹配流量。日常防护仍需单独开启。" +
                if (scripts) "脚本可读取地址和正文并修改报文，请核对范围，仅启用可信代码。" else "",
            "确认$action", { pending = null }, preview = {
                for (row in change.items) {
                    Label(row.kind + " · " + row.name, bold = true)
                    Label(row.scope, size = 13, color = Muted)
                    if (scripts && row.key.startsWith("script:")) EnableWarnings(app.rewritePlan, row.key)
                }
            }) { lib.apply(change) }
    }
}

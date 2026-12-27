package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray

// Persist only the criteria the user chose to save. In particular, no row IDs,
// search excerpts or request/response objects should survive in preferences.
internal data class FilterPreset(
    val name: String,
    val category: Int,
    val criteria: RecordFilter,
    val search: TextQuery? = null,
) {
    init {
        require(name.isNotBlank() && name.length <= 32 && category in 0..3)
        require(criteria.text == null && !criteria.paused)
        require(criteria.minutes in listOf(0, 5, 15, 60) && criteria.status in 0..5 && criteria.content in 0..8)
        require(criteria.annotation in annotationChoices && criteria.minBytes >= 0 && criteria.minMillis >= 0)
    }

    suspend fun applyTo(app: CapApp) = criteria.copy(since = 0, until = 0, text = search?.search(app))

    companion object {
        fun from(j: Json) = FilterPreset(
            j.str("Name"), j.optInt("Category"),
            RecordFilter(
                query = j.str("Query"), target = j.str("Target"), host = j.str("Host"),
                exactHost = j.optBoolean("Exact"), minutes = j.optInt("Minutes"),
                protocols = j.optJSONArray("Protocols").strings(), methods = j.optJSONArray("Methods").strings(),
                status = j.optInt("Status"), content = j.optInt("Content"), breakpoint = j.optBoolean("Breakpoint"),
                annotation = j.str("Annotation"), mime = j.str("Mime"),
                order = RowOrder.valueOf(j.str("Order")), inScope = j.optBoolean("Scope"),
                withResponse = j.optBoolean("Response"), withParameters = j.optBoolean("Parameters"),
                hideStatic = j.optBoolean("Static"), minMillis = j.optLong("Millis"), minBytes = j.optLong("Bytes"),
                tags = j.optJSONObject("Tags")?.let { t ->
                    TagFilter(t.getJSONArray("Keys").objects().map { TagKey(it.getString("Plugin"), it.getString("Text")) }.toSet(),
                        t.getBoolean("Tagged"))
                },
                site = j.optJSONObject("Site")?.let { SiteScope(it.str("Origin"), it.str("Method"), it.str("Path")) },
            ),
            j.optJSONObject("Text")?.let {
                TextQuery(it.str("Term"), it.str("Field"), it.optBoolean("Case"), it.optBoolean("Regex"), it.optBoolean("Negative"))
            },
        )
    }
}

internal fun presetData(presets: List<FilterPreset>): JSONArray {
    val items = JSONArray(presets.map { preset ->
        // Store only the fact that scope filtering was selected. Actual
        // rules and the reference clock come from the next query.
        val conditions = preset.criteria.conditions(preset.category, TargetScope(), 0)
            .put("text", preset.search?.condition())
        json("name" to preset.name, "filter" to conditions)
    })
    return try {
        Bridge.invoke("query_presets", "Read" to json("items" to items)).getJSONArray("items")
    } catch (e: IllegalStateException) {
        throw IllegalArgumentException(e.message, e)
    }
}

internal class AnalysisSettings(private val app: CapApp, val temporary: Boolean = false) {
    private val workspace get() = app.workspace
    private var local by mutableStateOf(if (temporary) json("scope" to JSONArray(), "presets" to JSONArray()) else null)
    private var generation by mutableLongStateOf(0L)
    val revision get() = if (temporary) generation.toString() else workspace.revision("analysis")
    private val config get() = local ?: workspace.config("analysis")
    val scope by derivedStateOf { TargetScope(config.getJSONArray("scope").objects().map(ScopeRule::from)) }
    val presets by derivedStateOf { config.getJSONArray("presets").objects().map(FilterPreset::from) }

    private fun save(key: String, items: JSONArray, expected: String): Boolean {
        if (!temporary) return workspace.saveDomain("analysis", json(key to items), expected)
        if (expected != revision) {
            app.message = "练习设置已变更，请重新打开。"
            return false
        }
        local = config.copy().put(key, items)
        generation++
        return true
    }

    fun setTarget(next: TargetScope, expected: String = revision) =
        save("scope", JSONArray(next.rules.map { it.toJson() }), expected)

    fun savePresets(next: List<FilterPreset>, expected: String = revision) {
        require(next.size <= 20) { "最多保存 20 份预设" }
        val items = presetData(next)
        require(save("presets", items, expected)) { app.message }
    }
}

@Composable
internal fun PresetSheet(
    app: CapApp, criteria: RecordFilter, category: Int, close: () -> Unit, apply: (RecordFilter, Int) -> Unit,
) {
    val settings = app.analysisSettings
    val presets = settings.presets
    var revision by remember { mutableStateOf(settings.revision) }
    var name by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf("") }
    var removing by remember { mutableStateOf<FilterPreset?>(null) }
    var busy by remember { mutableStateOf(false) }
    val session = app.viewedSession
    val scope = rememberCoroutineScope()
    val duplicate = presets.any { it.name == name.trim() }
    Sheet("筛选预设", close, footer = {
        if (problem.isNotBlank()) Note(problem, true)
        Footer(if (busy) "正在读取…" else "保存为预设", "取消", close, !busy && !duplicate && name.isNotBlank()) {
            try {
                val preset = FilterPreset(name.trim(), category, criteria.copy(text = null), criteria.text?.query)
                settings.savePresets(listOf(preset) + presets, revision)
                revision = settings.revision
                name = ""
                problem = ""
            } catch (e: IllegalArgumentException) {
                problem = e.message.orEmpty()
            }
        }
    }) {
        Section("保存当前条件", "${presets.size} / 20")
        Entry(name, Modifier.fillMaxWidth().gutter(), "预设名称", mono = false) { if (it.length <= 32) name = it }
        if (duplicate) Note("已有同名预设，请换一个名称。", true)
        Note(if (settings.temporary) "预设仅在本次练习中可用，退出练习后清除。"
            else "分类、条件、排序和搜索词会保存在本机。使用时在当前会话重新检索，目标范围沿用最新规则。")
        if (criteria.tags?.keys?.isNotEmpty() == true) Note("预设会保存选中的标签文字和来源插件 ID。标签可能包含业务数据。")
        if (criteria.since > 0) Note("当前会话的时间标记范围不保存到预设。")
        if (presets.isNotEmpty()) Section("选择预设", "选择后可继续调整")
        presets.forEach { preset ->
            HLine(Modifier.fillMaxWidth().clickable(enabled = !busy) {
                busy = true
                scope.launch {
                    try {
                        val filter = preset.applyTo(app)
                        if (app.viewedSession != session) return@launch
                        apply(filter, preset.category)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        problem = e.message ?: "无法应用预设"
                    } finally {
                        busy = false
                    }
                }
            }.gutter().padding(vertical = 8.dp)) {
                Column(Modifier.weight(1f)) {
                    Label(preset.name, bold = true)
                    Gap(4)
                    val kind = listOf("全部", "HTTP", "连接", "异常")[preset.category]
                    Label("$kind · ${preset.criteria.order.label}" + if (preset.search != null) " · 全文搜索" else "",
                        color = Muted, size = 13)
                }
                TinyButton(Glyph.CircleMinus, "删除预设 ${preset.name}", Danger, enabled = !busy) { removing = preset }
            }
            DividerLine()
        }
    }
    removing?.let { preset ->
        Confirm("删除预设", "将移除「${preset.name}」，当前筛选不变。", "删除", { removing = null }) {
            try {
                settings.savePresets(presets - preset, revision)
                revision = settings.revision
                problem = ""
            } catch (e: IllegalArgumentException) {
                // A different, older preset may fail the current validation.
                problem = e.message.orEmpty()
            }
        }
    }
}

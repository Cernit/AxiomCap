package dev.axiomcap

import android.content.SharedPreferences
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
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
        require(criteria.minutes in listOf(0, 5, 15, 60) && criteria.status in 0..5 && criteria.content in 0..6)
        require(criteria.annotation in annotationChoices && criteria.minBytes >= 0 && criteria.minMillis >= 0)
    }

    fun toJson() = with(criteria) {
        json(
            "Name" to name, "Category" to category, "Query" to query, "Target" to target,
            "Host" to host, "Exact" to exactHost, "Minutes" to minutes, "Status" to status,
            "Protocols" to JSONArray(protocols.toList()), "Methods" to JSONArray(methods.toList()),
            "Content" to content, "Breakpoint" to breakpoint, "Annotation" to annotation, "Mime" to mime,
            "Order" to order.name, "Scope" to inScope, "Response" to withResponse,
            "Parameters" to withParameters, "Static" to hideStatic, "Millis" to minMillis, "Bytes" to minBytes,
            "Tags" to tags?.let { filter ->
                json("Tagged" to filter.tagged, "Keys" to JSONArray(filter.keys.map {
                    json("Plugin" to it.pluginId, "Text" to it.text)
                }))
            },
            "Site" to site?.let { json("Origin" to it.origin, "Method" to it.method, "Path" to it.path) },
            "Text" to search?.let {
                json("Term" to it.term, "Field" to it.scope, "Case" to it.caseSensitive,
                    "Regex" to it.regex, "Negative" to it.negative)
            },
        )
    }

    suspend fun applyTo(app: CapApp) = criteria.copy(text = search?.search(app))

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

internal class AnalysisSettings(private val prefs: SharedPreferences) {
    private fun <T> read(key: String, parse: (Json) -> T) = runCatching {
        JSONArray(prefs.getString(key, "[]")).objects().map(parse)
    }.getOrDefault(emptyList())

    var scope by mutableStateOf(TargetScope(read("scope", ScopeRule::from)))
        private set
    var presets by mutableStateOf(read("presets", FilterPreset::from))
        private set

    fun setTarget(next: TargetScope) {
        prefs.edit { putString("scope", JSONArray(next.rules.map { it.toJson() }).toString()) }
        scope = next
    }

    fun savePresets(next: List<FilterPreset>) {
        require(next.size <= 20) { "最多保存 20 份预设" }
        val data = JSONArray(next.map { it.toJson() }).toString()
        require(data.toByteArray().size <= 128 * 1024) { "预设总量超过 128 KiB，请缩短条件或清理预设" }
        prefs.edit { putString("presets", data) }
        presets = next
    }
}

@Composable
internal fun PresetSheet(
    app: CapApp, criteria: RecordFilter, category: Int, close: () -> Unit, apply: (RecordFilter, Int) -> Unit,
) {
    val settings = app.analysisSettings
    val presets = settings.presets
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
                val preset = FilterPreset(name.trim(), category, criteria.copy(text = null, since = 0L, until = 0L), criteria.text?.query)
                settings.savePresets(listOf(preset) + presets)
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
        Note("分类、条件、排序和搜索词会保存在本机。使用时在当前会话重新检索，目标范围沿用最新规则。")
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
        Confirm("删除预设", "将从本机移除「${preset.name}」，当前筛选不变。", "删除", { removing = null }) {
            settings.savePresets(presets - preset)
        }
    }
}

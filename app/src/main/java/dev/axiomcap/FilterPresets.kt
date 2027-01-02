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
                order = RowOrder.valueOf(j.str("Order")),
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
        val conditions = preset.criteria.conditions(preset.category, 0)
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
    private var local by mutableStateOf(JSONArray())
    private var generation by mutableLongStateOf(0L)
    val revision get() = if (temporary) generation.toString() else workspace.revision("analysis")
    val presets by derivedStateOf {
        val items = if (temporary) local else workspace.config("analysis").getJSONArray("presets")
        items.objects().map(FilterPreset::from)
    }

    fun savePresets(next: List<FilterPreset>, expected: String = revision) {
        require(next.size <= 20) { uiText(R.string.up_to_presets) }
        val items = presetData(next)
        if (temporary) {
            require(expected == revision) { uiText(R.string.practice_settings_changed_reopen_to_continue) }
            local = items
            generation++
        } else {
            require(workspace.saveDomain("analysis", json("presets" to items), expected)) { app.message }
        }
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
    Sheet(uiText(R.string.filter_presets), close, footer = {
        if (problem.isNotBlank()) Note(problem, true)
        Footer(if (busy) uiText(R.string.reading) else uiText(R.string.save_as_preset), uiText(R.string.cancel), close, !busy && !duplicate && name.isNotBlank()) {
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
        Section(uiText(R.string.save_current_filters), "${presets.size} / 20")
        Entry(name, Modifier.fillMaxWidth().gutter(), uiText(R.string.preset_name), mono = false) { if (it.length <= 32) name = it }
        if (duplicate) Note(uiText(R.string.filterpresets_name_already_in_use_choose_another), true)
        Note(if (settings.temporary) uiText(R.string.practice_presets_are_cleared_when_you)
            else uiText(R.string.categories_filters_sort_order_and_search))
        if (criteria.tags?.keys?.isNotEmpty() == true) Note(uiText(R.string.presets_store_selected_tag_text_and))
        if (criteria.since > 0) Note(uiText(R.string.time_marker_ranges_are_excluded_from))
        if (presets.isNotEmpty()) Section(uiText(R.string.select_preset), uiText(R.string.adjust_after_selecting))
        if (presets.isNotEmpty()) GroupCard {
            presets.forEachIndexed { index, preset ->
                if (index > 0) DividerLine()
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
                            problem = e.message ?: uiText(R.string.cant_apply_preset)
                        } finally {
                            busy = false
                        }
                    }
                }.gutter().padding(vertical = 8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Label(preset.name, bold = true)
                        Gap(4)
                        val kind = listOf(uiText(R.string.all), "HTTP", uiText(R.string.connections), uiText(R.string.errors))[preset.category]
                        Label("$kind · ${preset.criteria.order.label}" + if (preset.search != null) uiText(R.string.filterpresets_full_text_search) else "",
                            color = Muted, size = 13)
                    }
                    TinyButton(Glyph.CircleMinus, uiText(R.string.delete_preset, preset.name), Danger, enabled = !busy) { removing = preset }
                }
            }
        }
    }
    removing?.let { preset ->
        Confirm(uiText(R.string.filterpresets_delete_preset), uiText(R.string.remove_current_filters_will_be_kept, preset.name), uiText(R.string.delete), { removing = null }) {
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

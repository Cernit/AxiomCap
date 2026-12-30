package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class RewriteKind(
    val id: String,
    private val titleRes: Int,
    private val hintRes: Int,
    val responseOnly: Boolean? = null,
) {
    REPLACE("replace", R.string.replace_body_text, R.string.case_sensitive_replaces_every_match_leave),
    JSON("json", R.string.edit_json_field, R.string.existing_fields_only_enter_a_number),
    BODY("body", R.string.replace_entire_body, R.string.replaces_the_full_text_body_leave),
    HEADER("header", R.string.set_header, R.string.add_or_overwrite_a_header_sensitive),
    REMOVE_HEADER("removeHeader", R.string.remove_header, R.string.remove_all_headers_with_this_name),
    QUERY("query", R.string.set_query_parameter, R.string.enter_a_decoded_name_and_value, false),
    PATH("path", R.string.edit_request_path, R.string.same_site_only_query_parameters_are, false),
    METHOD("method", R.string.edit_request_method, R.string.connect_and_changes_to_or_from, false),
    BLOCK("block", R.string.block_request_rule, R.string.block_request_hint, false),
    ALLOW("allow", R.string.allow_request_rule, R.string.allow_request_hint, false),
    STATUS("status", R.string.edit_status_code, R.string.enter_codes_and_cannot_have_bodies, true);

    val title get() = uiText(titleRes)
    val hint get() = uiText(hintRes)
    val decision get() = this == BLOCK || this == ALLOW
    fun supports(response: Boolean) = responseOnly == null || responseOnly == response
}

internal data class Rewrite(
    val kind: RewriteKind = RewriteKind.REPLACE,
    val key: String = "",
    val value: String = "",
) {
    fun toJson() = json("Kind" to kind.id, "Key" to key, "Value" to value)

    companion object {
        fun from(j: Json) = Rewrite(
            RewriteKind.entries.first { it.id == j.str("Kind") }, j.str("Key"), j.str("Value")
        )
    }
}

@Composable
internal fun RewriteForm(
    script: UserScript,
    sampleId: String?,
    showSource: () -> Unit,
    update: (List<Rewrite>) -> Unit,
) {
    val changes = script.changes
    var choosing by remember { mutableIntStateOf(-1) }
    var picking by remember { mutableIntStateOf(-1) }
    fun change(index: Int, item: Rewrite) {
        update(changes.toMutableList().apply { set(index, item) })
    }
    changes.forEachIndexed { index, item ->
        val kind = item.kind
        Gap(6)
        HLine(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp), 0) {
            HLine(Modifier.weight(1f).clickable { choosing = index }.heightIn(min = 48.dp)) {
                if (changes.size > 1) Label("${index + 1}", color = Muted, mono = true)
                Label(kind.title, size = 16, bold = true)
                IconLine(Glyph.ChevronDown, Muted, 18)
            }
            if (index > 0) TinyButton(Glyph.ArrowUp, uiText(R.string.move_item_up, index + 1), Muted, 40, 18) {
                update(changes.toMutableList().apply { add(index - 1, removeAt(index)) })
            }
            if (changes.size > 1) TinyButton(Glyph.CircleMinus, uiText(R.string.remove_item, index + 1), Muted, 40, 18) {
                update(changes.toMutableList().apply { removeAt(index) })
            }
        }
        if (!kind.supports(script.response)) {
            Note(uiText(R.string.unavailable_at_this_stage_tap_the), true)
        } else key(kind) {
            Column(Modifier.gutter(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val keyHint = when (kind) {
                    RewriteKind.JSON -> uiText(R.string.field_path_e_g_items_stock)
                    RewriteKind.HEADER, RewriteKind.REMOVE_HEADER -> uiText(R.string.header_name)
                    RewriteKind.QUERY -> uiText(R.string.query_parameter_name)
                    else -> null
                }
                if (keyHint != null) HLine(space = 0) {
                    Entry(item.key, Modifier.weight(1f), keyHint) { change(index, item.copy(key = it)) }
                    if (sampleId != null) Link(uiText(R.string.from_exchange), Active) { picking = index }
                }
                if (kind == RewriteKind.REPLACE)
                    Entry(item.key, Modifier.fillMaxWidth(), uiText(R.string.find_text), multi = true, minRows = 1) {
                        change(index, item.copy(key = it))
                    }
                val hint = when (kind) {
                    RewriteKind.REPLACE -> uiText(R.string.replace_with)
                    RewriteKind.JSON -> uiText(R.string.new_value_e_g_or_lime)
                    RewriteKind.BODY -> uiText(R.string.new_body)
                    RewriteKind.HEADER -> uiText(R.string.header_value)
                    RewriteKind.REMOVE_HEADER, RewriteKind.BLOCK, RewriteKind.ALLOW -> null
                    RewriteKind.QUERY -> uiText(R.string.query_parameter_value)
                    RewriteKind.PATH -> uiText(R.string.new_path_e_g_v2_items)
                    RewriteKind.METHOD -> uiText(R.string.new_method_e_g_post)
                    RewriteKind.STATUS -> uiText(R.string.new_status_e_g)
                }
                if (hint != null) Entry(
                    item.value, Modifier.fillMaxWidth(), hint,
                    multi = kind == RewriteKind.REPLACE || kind == RewriteKind.JSON || kind == RewriteKind.BODY,
                    minRows = if (kind == RewriteKind.BODY) 4 else 1,
                ) { change(index, item.copy(value = it)) }
            }
            Note(kind.hint)
        }
        DividerLine()
    }
    if (script.decision == null) HLine(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
        Link(uiText(R.string.add_edit), Active, Glyph.Plus) { choosing = changes.size }
        Spacer(Modifier.weight(1f))
        Link(uiText(R.string.view_script), icon = Glyph.Code, click = showSource)
    }
    if (choosing >= 0) Sheet(uiText(R.string.choose_edit_type), { choosing = -1 }) {
        RewriteKind.entries.filter {
            // A decision replaces the only step and selects the request phase.
            if (it.decision) changes.size == 1 && choosing == 0
            else it.supports(script.response)
        }.forEach { kind ->
            HLine(Modifier.fillMaxWidth().clickable {
                if (choosing == changes.size) update(changes + Rewrite(kind))
                else if (changes[choosing].kind != kind) change(choosing, Rewrite(kind))
                choosing = -1
            }.gutter().heightIn(min = 52.dp)) {
                Label(kind.title, Modifier.weight(1f), 16)
                if (kind.decision && script.response) Label(uiText(R.string.before_request), size = 12, color = Muted)
                if (changes.getOrNull(choosing)?.kind == kind) IconLine(Glyph.Check, Active)
            }
            DividerLine()
        }
    }
    if (picking >= 0) {
        val item = changes[picking]
        if (sampleId == null) LaunchedEffect(Unit) { picking = -1 }
        else RewriteFields(item.kind, script.response, sampleId, { picking = -1 }) { name ->
            change(picking, item.copy(key = name))
            picking = -1
        }
    }
}

// Inspect the same sanitized, decompressed original as the offline preview.
// Only the selected name, never the sample value, enters the saved draft.
private fun rewriteFields(kind: RewriteKind, response: Boolean, id: String): Map<String, String> {
    val msg = Bridge.forRecord(id, "scriptSample", "ID" to id).optJSONObject(if (response) "response" else "request")
        ?: error(uiText(R.string.no_complete_exchanges_available))
    return when (kind) {
        RewriteKind.JSON -> jsonFields(msg.str("body")).orEmpty().filterKeys { it != "$" }
        RewriteKind.QUERY -> parameters(msg.str("url").encodedQuery()).take(PARAMETER_LIMIT)
            .filter { it.name.isNotEmpty() }.associate { it.decode(it.name) to it.decode(it.value) }
        else -> {
            val headers = msg.getJSONObject("headers")
            headers.keys().asSequence().sorted().associateWith { headers.getJSONArray(it).optString(0) }
        }
    }
}

@Composable
private fun RewriteFields(
    kind: RewriteKind,
    response: Boolean,
    id: String,
    close: () -> Unit,
    select: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val fields by produceState<Result<Map<String, String>>?>(null, kind, response, id) {
        value = withContext(Dispatchers.Default) { runCatching { rewriteFields(kind, response, id) } }
    }
    val rows = fields?.getOrNull()?.filterKeys { it.contains(query.trim(), true) }.orEmpty().toList()
    Sheet(uiText(R.string.choose_from_original_exchange), close, scrollable = false) {
        Search(query, uiText(R.string.search_name), Modifier.gutter()) { query = it }
        Gap(8)
        when {
            fields == null -> Note(uiText(R.string.reading_exchange))
            fields?.isFailure == true -> Note(fields?.exceptionOrNull()?.message ?: uiText(R.string.cant_read_exchange), true)
            rows.isEmpty() -> Note(uiText(R.string.no_selectable_fields_go_back_to))
            else -> LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(rows) { (name, value) ->
                    Column(Modifier.fillMaxWidth().clickable { select(name) }.gutter().padding(vertical = 10.dp)) {
                        Label(name.preview(160), color = Blue, mono = true)
                        Gap(4)
                        Label(value.preview(160).ifEmpty { uiText(R.string.empty_value) }, mono = true, lines = 3)
                    }
                    DividerLine()
                }
            }
        }
    }
}

@Composable
internal fun RewriteScopePreview(app: CapApp, draft: UserScript) {
    if (!draft.hasScope) {
        Note(uiText(R.string.preview_matching_conditions))
        return
    }
    val candidates = remember(app.viewedRows) {
        app.viewedRows
            .filter {
                !it.isReplay() &&
                    it.str("Source") != "离线明文" && it.str("Source") != JSON_SOURCE &&
                    it.str("Path") != ""
            }
            .distinctBy {
                listOf(
                    it.str("App"),
                    it.title(),
                    it.str("IP"),
                    it.str("Path").substringBefore("?"),
                    it.str("Method"),
                )
            }
    }
    if (candidates.isEmpty()) {
        Label(draft.scope, Modifier.gutter(), 14, mono = true)
        return
    }
    val matched = remember(candidates, draft) {
        val samples = JSONArray(candidates.take(500).map { x ->
            json("App" to x.str("App"), "Host" to x.str("Host"), "IP" to x.str("IP"),
                "Path" to x.str("Path"), "Method" to x.str("Method"), "Code" to x.optInt("Code"))
        })
        val results = Bridge.invoke("workspaceRulePreview", "Read" to json("Rule" to draft.decisionRule(), "Samples" to samples))
            .getJSONArray("results")
        candidates.take(results.length()).withIndex().groupBy({ results.getString(it.index) }, { it.value })
    }
    val block = draft.decision == RewriteKind.BLOCK
    val samples = matched["match"].orEmpty().take(2) + matched["miss"].orEmpty().take(1)
    if (!matched["unknown"].isNullOrEmpty()) Note(uiText(R.string.missing_fields_prevent_matching_some_samples))
    samples.forEach { x ->
        val applies = matched["match"]?.contains(x) == true
        val color = if (!applies) Muted else if (block) Danger else Green
        HLine(Modifier.gutter().heightIn(min = 42.dp)) {
            if (applies) IconLine(if (block) Glyph.Ban else Glyph.CircleCheck, color, 16)
            else Label("—", color = Muted)
            Label(
                x.title() + x.str("Path").substringBefore("?"),
                Modifier.weight(1f),
                13,
                Body,
                mono = true,
            )
            Label(if (!applies) uiText(R.string.no_match) else if (block) uiText(R.string.block) else uiText(R.string.allow), size = 13, color = color)
        }
    }
    Note(uiText(R.string.preview_based_on_captured_requests_actual))
}

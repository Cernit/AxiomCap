package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import kotlinx.coroutines.*

private fun Json.headerLines(): Map<HeaderLine, String> = buildMap {
    val fields = getJSONObject("headers")
    for (name in fields.keys().asSequence().sorted()) {
        val values = fields.getJSONArray(name)
        repeat(values.length()) { index -> put(HeaderLine(name, index), values.getString(index)) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PacketEditor(
    app: CapApp,
    initial: UserScript,
    recordId: String?,
    cancel: () -> Unit,
    close: (UserScript?) -> Unit,
) {
    val creating = initial.id.isEmpty()
    // Save explicit edits only. Never retain the sample or a preview in saved state.
    var script by rememberSaveable(stateSaver = scriptSaver) { mutableStateOf(initial) }
    val plugin = checkNotNull(script.plugin)
    var response by rememberSaveable { mutableStateOf(initial.response) }
    val stage = if (response) "response" else "request"
    val edits = if (response) plugin.response else plugin.request
    // null means editing an existing plugin without an original. "" is the demo.
    var sampleId by rememberSaveable { mutableStateOf(recordId ?: if (creating) "" else null) }
    val id = sampleId
    val row = if (id.isNullOrEmpty()) null else app.inspectionRows.firstOrNull { it.str("ID") == id }
    val missing = !id.isNullOrEmpty() && row == null
    val sampleName = when {
        id == null -> uiText(R.string.choose_test_exchange)
        id.isEmpty() -> uiText(R.string.built_in_sample_v2_items)
        row == null -> uiText(R.string.record_no_longer_in_memory)
        else -> app.number(row) + "  " + row.title()
    }
    val sample by key(id, missing) {
        produceState<Result<Json>?>(null) {
            if (id != null && !missing) value = withContext(Dispatchers.Default) {
                runCatching { Bridge.forRecord(id, "scriptSample", "ID" to id) }
            }
        }
    }
    val message = sample?.getOrNull()?.optJSONObject(stage)
    val original = message?.takeUnless { it.isNull("body") }?.str("body")
    val body = edits.body ?: original
    val requestScroll = rememberLazyListState()
    val responseScroll = rememberLazyListState()
    var full by rememberSaveable { mutableStateOf(false) }
    var choosing by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf("") }
    var saving by rememberSaveable { mutableStateOf(false) }
    var output by remember { mutableStateOf<Json?>(null) }
    var source by remember { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    val editor = rememberScriptEditor(app, initial, focus)

    fun edit(next: UserScript) {
        if (editor.busy) return
        editor.error = script.scopeError(next)
        if (editor.error.isEmpty()) script = next
    }
    fun update(next: PacketEdits) {
        val updated = if (response) plugin.copy(response = next) else plugin.copy(request = next)
        edit(script.copy(plugin = updated))
    }
    fun preview() = editor.operate {
        val draft = script.normalized()
        output = withContext(Dispatchers.Default) {
            val part = draft.copy(response = response, source = edits.compile(stage).source, plugin = null)
            Bridge.forRecord(id.orEmpty(), "testScript", "ID" to id, "Script" to part.toJson())
        }
    }
    fun save() = editor.save(script, close)
    fun back() {
        if (script == initial) cancel() else confirm = "discard"
    }
    @Composable
    fun bodyEditor(modifier: Modifier) {
        CodeBox(body.orEmpty(), modifier, original = original, scrollEditor = true, acceptEdit = {
            if (it.toByteArray().size <= 64 * 1024) true else {
                editor.error = uiText(R.string.body_exceeds_kib_previous_input_kept)
                false
            }
        }) { update(edits.copy(body = it.takeUnless { text -> text == original })) }
    }
    if (full && body != null) {
        fun finish() {
            focus.clearFocus()
            full = false
        }
        Page(uiText(R.string.edit_body), ::finish, action = { Link(uiText(R.string.done), click = ::finish) }) {
            bodyEditor(Modifier.weight(1f).padding(vertical = 8.dp))
            if (editor.error.isNotEmpty()) Note(editor.error, true)
        }
        return
    }
    if (missing && output != null) LaunchedEffect(output) { output = null }
    if (!missing) output?.let {
        ScriptResult(it, sampleName) { output = null }
        return
    }
    if (choosing) ScriptSamples(app, { choosing = false }) { selected ->
        choosing = false
        if (selected != id) {
            val record = app.inspectionRows.find { it.str("ID") == selected }
            if (creating) {
                val draft = packetDraft(record, response)
                script = draft.copy(name = script.name)
            }
            sampleId = selected
            editor.error = ""
        }
    }
    when (confirm) {
        "discard" -> Confirm(uiText(R.string.discard_changes), uiText(R.string.leaving_discards_unsaved_changes), uiText(R.string.scripteditor_discard_changes), { confirm = "" }, accept = cancel)
        "sample" -> Confirm(uiText(R.string.switch_exchange), uiText(R.string.switching_resets_edits_and_match_scope), uiText(R.string.choose_exchange), { confirm = "" }) {
            choosing = true
        }
        "delete" -> Confirm(uiText(R.string.delete_edit), uiText(R.string.disable_and_delete_saved_records_will, initial.name), uiText(R.string.delete), { confirm = "" }) {
            editor.delete(close)
        }
    }
    if (saving) Sheet(uiText(R.string.save_quick_edit), { if (!editor.busy) saving = false }, footer = {
        if (editor.error.isNotEmpty()) Note(editor.error, true)
        Footer(uiText(R.string.confirm_save), enabled = !editor.busy && !app.busy, click = ::save)
    }) {
        Label(plugin.summary, Modifier.gutter(), color = Active, bold = true)
        Gap(12)
        Entry(script.name, Modifier.fillMaxWidth().gutter(), uiText(R.string.edit_name_optional), mono = false) {
            edit(script.copy(name = it))
        }
        ScriptScope(script, ::edit)
        Note(uiText(R.string.the_entire_edited_body_and_header))
        if (initial.enabled) Note(uiText(R.string.saving_changes_disables_the_edit_enable), true)
    }
    source?.let { code ->
        Sheet(uiText(R.string.generated_javascript), { source = null }) {
            Section(if (response) uiText(R.string.before_delivery) else uiText(R.string.before_request)) { CopyTextButton(uiText(R.string.copy_script), code) }
            CodeBox(code, javascript = true)
        }
    }
    val keyboard = WindowInsets.isImeVisible
    Page(uiText(R.string.quick_edit), ::back, action = {
        if (edits.changed) Link(uiText(R.string.view_script)) { editor.operate {
            source = withContext(Dispatchers.Default) { edits.compile(stage).source }
        } }
        if (!creating) Link(uiText(R.string.delete), Danger) { confirm = "delete" }
    }, footer = {
        if (editor.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (editor.error.isNotEmpty() && !saving) Note(editor.error, true)
        if (plugin.changed && !keyboard) Label(plugin.summary, Modifier.gutter().padding(vertical = 6.dp), 13, Active)
        FooterRow {
            Act(uiText(R.string.offline_test), Modifier.weight(1f), Style.Alt, !editor.busy && edits.changed && message != null,
                size = 15, click = ::preview)
            Act(uiText(R.string.save_edit), Modifier.weight(1f), enabled = !editor.busy && plugin.changed, size = 15) {
                focus.clearFocus()
                editor.error = ""
                saving = true
            }
        }
    }) {
        if (!keyboard) InfoRow(uiText(R.string.packeteditor_original_exchange), sampleName, mono = true) {
            if (!editor.busy) {
                focus.clearFocus()
                if (creating && plugin.changed) confirm = "sample" else choosing = true
            }
        }
        Tabs(listOf(uiText(R.string.request), uiText(R.string.response)), if (response) 1 else 0) {
            if (!editor.busy) {
                focus.clearFocus()
                response = it == 1
                editor.error = ""
            }
        }
        when {
            missing -> Note(uiText(R.string.packeteditor_record_no_longer_in_memory_choose), true)
            id != null && sample == null -> LoadingProgress()
            sample?.isFailure == true -> Note(sample?.exceptionOrNull()?.message ?: uiText(R.string.packeteditor_cant_read_exchange), true)
            id != null && message == null -> Note(uiText(R.string.no_complete_exchange_at_this_stage))
            id == null -> Note(uiText(R.string.showing_saved_changes_only_tap_original))
        }
        if (message != null || edits.changed) key(id, stage) {
            PacketFields(
                message, edits, if (response) responseScroll else requestScroll,
                { editor.error = it }, ::update,
            ) {
                if (body != null || message != null) {
                    Section(uiText(R.string.body), if (edits.body != null) uiText(R.string.modified) else "") {
                        if (edits.body != null) Link(uiText(R.string.restore)) { update(edits.copy(body = null)) }
                        if (body != null) TinyButton(Glyph.Maximize2, uiText(R.string.full_screen_body_editor), Body, 42, 18) {
                            focus.clearFocus()
                            full = true
                        }
                    }
                    if (body == null) Note(uiText(R.string.this_body_is_read_only_headers))
                    else bodyEditor(Modifier.heightIn(min = 72.dp, max = 260.dp))
                }
            }
        }
    }
}

@Composable
private fun PacketFields(
    message: Json?,
    edits: PacketEdits,
    scroll: LazyListState,
    report: (String) -> Unit,
    update: (PacketEdits) -> Unit,
    body: @Composable () -> Unit,
) {
    val headers = remember(message) { message?.headerLines().orEmpty() }
    val lines = remember(headers, edits.headers.keys) { (headers.keys + edits.headers.keys).toList() }
    val counts = remember(lines) { lines.groupingBy { it.name }.eachCount() }
    LazyColumn(Modifier.fillMaxSize().pageEntrance(scroll), state = scroll, contentPadding = PaddingValues(bottom = 16.dp)) {
        if (message != null) item {
            val status = message.optInt("status")
            Label(
                if (status != 0) statusText(status) else message.str("method") + "  " + message.str("url"),
                Modifier.gutter().padding(top = 12.dp), color = Blue, mono = true, lines = 3,
            )
        }
        item {
            Section(uiText(R.string.packeteditor_headers), uiText(R.string.count_records, lines.size))
            DividerLine()
            Gap(4)
        }
        items(lines, key = { "${it.name}:${it.index}" }) { line ->
            val before = headers[line]
            val value = edits.headers[line]
            val repeated = counts.getValue(line.name) > 1 || line.index > 0
            val label = line.name + if (repeated) " #${line.index + 1}" else ""
            HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 4.dp), space = 6) {
                HLine(Modifier.fillMaxWidth(0.38f), space = 4) {
                    Label(
                        line.name, Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState()),
                        size = 13, color = if (value == null) Body else Active, mono = true, lines = 1,
                    )
                    if (repeated) Label("#${line.index + 1}", size = 12, color = Muted, mono = true, lines = 1)
                }
                Entry(value ?: before.orEmpty(), Modifier.weight(1f), uiText(R.string.label_null), description = uiText(R.string.header, label)) {
                    when {
                        '\r' in it || '\n' in it -> report(uiText(R.string.header_values_cannot_contain_line_breaks))
                        it.toByteArray().size > 32 * 1024 -> report(uiText(R.string.header_value_exceeds_kib))
                        else -> update(edits.editHeader(line, it.takeUnless { text -> text == before }))
                    }
                }
                if (value != null) TinyButton(Glyph.RotateCcw, uiText(R.string.packeteditor_restore, label), Active, 40, 18) {
                    update(edits.editHeader(line, null))
                }
            }
        }
        item { body() }
        item { Note(uiText(R.string.only_edited_headers_are_replaced_the)) }
    }
}

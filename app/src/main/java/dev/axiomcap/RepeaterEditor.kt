package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import io.github.suqi8.coui.kmp.basic.VerticalDivider
import kotlinx.coroutines.*

@Composable
internal fun ColumnScope.RepeaterEditor(
    app: CapApp, tab: RepeaterTab, destination: RepeaterDestination, split: Boolean, inline: Boolean, typing: Boolean,
    compare: (String, String) -> Unit, showArchive: (Json) -> Unit,
    history: () -> Unit, tabs: @Composable RowScope.() -> Unit,
) {
    val state = app.repeater
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var preparing by remember { mutableStateOf(false) }
    var review by remember { mutableStateOf<RepeaterReview?>(null) }
    val result by remember(tab) {
        derivedStateOf {
            val id = tab.displayId
            if (id == null) null else state.records.find { it.str("ID") == id && it.str("Session") == tab.source?.session }
        }
    }
    fun prepare() {
        if (tab.sending || preparing || review != null) return
        focus.clearFocus()
        tab.issue = ""
        preparing = true
        scope.launch {
            try {
                val prepared = state.review(tab)
                if (prepared.revision == tab.revision) review = prepared
                else tab.issue = uiText(R.string.request_changed_confirm_again)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tab.issue = mutationMessage(e.message ?: uiText(R.string.cant_preview_request))
                tab.response = false
            } finally {
                preparing = false
            }
        }
    }
    review?.let { pending ->
        ReplayConfirmation(pending.preview, tab.original.url.takeIf { tab.source != null }, { review = null },
            destination = destination) {
            state.send(tab, pending)
        }
    }
    val actions: @Composable RowScope.() -> Unit = {
        TinyButton(Glyph.ArrowLeft, uiText(R.string.previous_send), box = 40, enabled = tab.position > 0) {
            focus.clearFocus()
            tab.show(tab.position - 1)
        }
        DockAction(if (tab.runs.isEmpty()) uiText(R.string.send_history) else "${tab.position + 1} / ${tab.runs.size}",
            Glyph.History, Modifier.weight(1f)) {
            focus.clearFocus()
            history()
        }
        TinyButton(Glyph.ArrowRight, uiText(R.string.next_send), box = 40, enabled = tab.position in 0 until tab.runs.lastIndex) {
            focus.clearFocus()
            tab.show(tab.position + 1)
        }
        Spacer(Modifier.width(4.dp))
        if (tab.sending) {
            Act(if (tab.canceling) uiText(R.string.stopping) else uiText(R.string.stop_waiting), Modifier.weight(1.4f), Style.DangerAlt,
                enabled = tab.operation.isNotBlank() && !tab.canceling, height = 43, size = 14) { state.cancel(tab) }
        } else {
            Act(if (preparing) uiText(R.string.repeatereditor_checking) else uiText(R.string.send), Modifier.weight(1.4f), enabled = !preparing,
                icon = Glyph.Send, height = 43) { prepare() }
        }
    }
    if (!typing) {
        HLine(Modifier.fillMaxWidth().padding(end = 10.dp), 0) {
            tabs()
            if (inline) HLine(Modifier.width(314.dp).padding(vertical = 5.dp), 3, actions)
        }
        DividerLine(false)
    }
    if (!split && !typing) {
        val response = if (tab.showingSource) uiText(R.string.original_response) else uiText(R.string.response)
        val label = result?.clientCode()?.takeIf { it > 0 }?.let { "$response  $it" }
            ?: if (tab.sending) uiText(R.string.response_waiting) else response
        Tabs(listOf(uiText(R.string.request), label), if (tab.response) 1 else 0) {
            focus.clearFocus()
            tab.response = it == 1
        }
    }
    if (preparing || tab.sending) LinearProgressIndicator(Modifier.fillMaxWidth())
    Row(Modifier.fillMaxWidth().weight(1f).pageEntrance(!split && tab.response)) {
        if (split || !tab.response) {
            Box(Modifier.weight(1f)) { RequestPane(tab) }
        }
        if (split) VerticalDivider(color = Hair)
        if (split || tab.response) {
            Box(Modifier.weight(1f)) {
                key(tab.displayId, result == null) { ResponsePane(app, tab, result, compare, showArchive) }
            }
        }
    }
    if (tab.issue.isNotEmpty()) Box(Modifier.heightIn(max = 88.dp).verticalScroll(rememberScrollState())) {
        Note(tab.issue, true)
    }
    if (!inline && !typing) Dock(actions)
}

@Composable
private fun RequestPane(tab: RepeaterTab) {
    val request = tab.request
    val focus = LocalFocusManager.current
    val raw = tab.raw
    val query = remember(request.url) { request.url.encodedQuery() }
    val headers = remember(request.headers) { request.headers.lines().filter { it.isNotBlank() } }
    val media = remember(headers) {
        headers.firstOrNull { it.substringBefore(':').trim().equals("Content-Type", true) }
            ?.substringAfter(':')?.substringBefore(';')?.trim().orEmpty()
    }
    var full by remember { mutableStateOf(false) }
    val code = when (tab.part) {
        RequestPart.RAW -> raw
        RequestPart.BODY -> request.body
        RequestPart.HEADERS -> request.headers
        else -> null
    }
    val description = when (tab.part) {
        RequestPart.RAW -> uiText(R.string.edit_raw_request)
        RequestPart.HEADERS -> uiText(R.string.edit_request_headers)
        else -> uiText(R.string.edit_body)
    }
    @Composable
    fun editor(modifier: Modifier) {
        CodeBox(code.orEmpty(), modifier, original = when (tab.part) {
            RequestPart.HEADERS -> tab.original.headers
            RequestPart.BODY -> tab.original.body
            else -> null
        }, scrollEditor = true, editorDescription = description, acceptEdit = tab::acceptsCode) { text ->
            when (tab.part) {
                RequestPart.HEADERS -> tab.edit(request.copy(headers = text))
                RequestPart.BODY -> tab.edit(request.copy(body = text))
                RequestPart.RAW -> tab.editRaw(text)
                else -> Unit
            }
        }
    }
    if (full && code != null) Sheet(description, { full = false }, scrollable = false, prioritizeInput = true,
        headerAction = { Link(uiText(R.string.done), Active) { full = false } }) {
        editor(Modifier.fillMaxWidth().weight(1f).padding(vertical = 8.dp))
        if (tab.issue.isNotEmpty()) Note(tab.issue, true)
    }
    Scroll {
        Gap(12)
        if (raw == null) {
            HLine(Modifier.gutter(), 7) {
                Entry(request.method, Modifier.width(85.dp), uiText(R.string.repeatereditor_method),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false)) {
                    tab.edit(request.copy(method = it.trim().uppercase()))
                }
                Entry(request.url, Modifier.weight(1f), uiText(R.string.target_url_and_parameters), multi = true, minRows = 1,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false)) {
                    tab.edit(request.copy(url = it.trim()))
                }
            }
            Gap(12)
        }
        Box(Modifier.gutter()) {
            Segments(RequestPart.entries.map { it.title }, tab.part.ordinal, 40) {
                focus.clearFocus()
                tab.select(RequestPart.entries[it])
            }
        }
        key(tab.part) {
            when (tab.part) {
                RequestPart.PARAMETERS -> {
                    Section(uiText(R.string.query_parameters), uiText(R.string.item_count, query.parameterCount()))
                    ParameterEditor(query, false) { tab.edit(request.copy(url = request.url.withQuery(it))) }
                    if (media.equals(FORM_TYPE, true) && request.body != null &&
                        headers.none { it.substringBefore(':').trim().equals("Content-Encoding", true) }) {
                        DividerLine()
                        Section(uiText(R.string.form_parameters), uiText(R.string.item_count, request.body.parameterCount()))
                        ParameterEditor(request.body, true) { tab.edit(request.copy(body = it)) }
                    }
                }
                else -> {
                    if (raw != null) {
                        Gap(10)
                        HLine(Modifier.gutter()) {
                            Box(Modifier.width(150.dp)) {
                                Segments(listOf("HTTP", "HTTPS"), if (tab.scheme == "https") 1 else 0, 38) {
                                    tab.editRaw(raw, if (it == 0) "http" else "https")
                                }
                            }
                            Label(tab.version, Modifier.weight(1f), 12, Muted, mono = true)
                            TinyButton(Glyph.Maximize2, uiText(R.string.full_screen_editor), box = 40, size = 18) { full = true }
                        }
                        Gap(8)
                    } else {
                        val isJson = code != null && tab.part == RequestPart.BODY && media.contains("json", true)
                        Section(if (tab.part == RequestPart.HEADERS) uiText(R.string.request_headers) else uiText(R.string.request_body),
                            if (tab.part == RequestPart.HEADERS) uiText(R.string.item_count, headers.size)
                            else if (code != null) bytes(code.toByteArray().size.toLong()) else uiText(R.string.binary)) {
                            if (isJson) {
                                val valid = remember(code) { validJson(code.orEmpty()) }
                                Tag(if (valid) uiText(R.string.valid_json) else uiText(R.string.invalid_json), if (valid) Tone.GREEN else Tone.RED)
                            }
                            if (code != null) TinyButton(Glyph.Maximize2, uiText(R.string.full_screen_editor), box = 40, size = 18) { full = true }
                        }
                    }
                    if (code == null) Notice(uiText(R.string.original_binary_body_preserved_parameters_and))
                    else editor(Modifier.heightIn(min = 180.dp, max = 420.dp))
                    if (raw != null) Note(uiText(R.string.for_a_relative_path_scheme_and))
                    else if (tab.part == RequestPart.HEADERS) Note(uiText(R.string.one_header_per_line_duplicates_allowed))
                }
            }
        }
        if (tab.source == null)
            Note(uiText(R.string.enter_a_full_http_s_url))
        val source = tab.source
        if (source != null) {
            DividerLine()
            Label(uiText(R.string.source_record, source.id.take(5), tab.version), Modifier.gutter().padding(top = 12.dp),
                size = 12, color = Muted, mono = true)
        }
    }
}

@Composable
private fun ResponsePane(
    app: CapApp, tab: RepeaterTab, row: Json?, compare: (String, String) -> Unit,
    showArchive: (Json) -> Unit,
) {
    val id = tab.displayId
    var detail by remember { mutableStateOf<Json?>(null) }
    var error by remember { mutableStateOf("") }
    var restore by remember { mutableStateOf(false) }
    var showRequest by remember { mutableStateOf(false) }
    var actual by remember(showRequest) { mutableStateOf(false) }
    var read by remember { mutableStateOf<BodyMode?>(null) }
    var inspect by remember { mutableStateOf(false) }
    var decoded by remember { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(row) {
        if (row == null || id == null || row.str("State") == "发送中") return@LaunchedEffect
        error = ""
        try {
            val x = if (row.archiveOnly) {
                app.recordings.read("recordDetail", row.str("Session"), "ID" to id,
                    "Rev" to row.getLong("Offset"), "Action" to "view").getJSONObject("Row")
            } else withContext(Dispatchers.Default) { localDetail(id) }
            check(x.str("ID") == id && x.str("Session") == tab.source?.session &&
                (x.str("Parent") == tab.source?.id || tab.source?.id == id || id in tab.runs)) {
                uiText(R.string.record_does_not_match_this_tab)
            }
            detail = x
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: uiText(R.string.cant_read_response)
        }
    }
    val x = detail
    val message = x?.viewedMessage(response = !showRequest, actual = actual)
    val decode: (ByteArray) -> Unit = { decoded = it }
    when {
        decoded != null -> DecoderPage(decoded) { decoded = null }
        inspect && x != null -> InspectorPage(x.viewedMessage(false, actual) ?: x.getJSONObject("Request"),
            x.viewedMessage(true, actual), decode, if (showRequest) 0 else 2) { inspect = false }
        read != null && message != null -> BodyReader(if (showRequest) uiText(R.string.request_body) else uiText(R.string.response_body),
            message, read, "", false, decode) { read = null }
        id == null && tab.sending -> Note(uiText(R.string.repeatereditor_sending))
        id == null -> Scroll { Empty(Glyph.Send, uiText(R.string.not_sent_yet), uiText(R.string.the_response_appears_here_after_you)) }
        row == null && app.repeater.archive.loading -> Note(uiText(R.string.reading_archive))
        row == null && !tab.sending -> Note(uiText(R.string.record_no_longer_in_memory_check), true)
        error.isNotEmpty() -> Note(error, true)
        x == null || row == null -> Note(if (tab.canceling) uiText(R.string.stopping_wait_the_server_may_have) else uiText(R.string.waiting_for_response))
        else -> {
            val sent = x.getJSONObject("Request")
            fun load() {
                tab.restore(sent.repeaterRequest(archived = row.archiveOnly || tab.archivedSource))
                restore = false
            }
            if (restore) Confirm(uiText(R.string.load_this_request), uiText(R.string.this_replaces_unsent_changes_without_sending),
                uiText(R.string.load), { restore = false }) { load() }
            Scroll {
                HLine(Modifier.gutter().padding(top = 6.dp), 6) {
                    Tag(if (tab.showingSource) uiText(R.string.raw) else uiText(R.string.repeatereditor_send, tab.position + 1))
                    Label(sent.str("Method"), color = sent.methodColor(), mono = true, size = 13)
                    Endpoint(x.str("Path"), Modifier.weight(1f), 13, 2)
                    Link(uiText(R.string.load_request), Active) { if (tab.hasUnsentEdits) restore = true else load() }
                }
                Label(x.str("Origin") + "  ·  " + stamp(x.optLong("At"), "HH:mm:ss.SSS"),
                    Modifier.gutter(), size = 12, color = Muted, lines = 2, mono = true)
                if (tab.modifiedSinceSend || tab.position != tab.runs.lastIndex)
                    Note(uiText(R.string.showing_result_the_editor_keeps_your, tab.position + 1))
                HLine(Modifier.fillMaxWidth().padding(horizontal = 9.dp), 0) {
                    val title = when {
                        showRequest -> uiText(R.string.view_response)
                        tab.showingSource -> uiText(R.string.original_request)
                        else -> uiText(R.string.sent_request)
                    }
                    DockAction(title, Glyph.FileText, Modifier.weight(1f)) {
                        read = null
                        showRequest = !showRequest
                    }
                    val source = tab.source?.id
                    val previous = tab.runs.getOrNull(tab.position - 1)
                    if (!row.archiveOnly && source != null && source != id &&
                        app.rows.any { it.str("ID") == source && it.str("Session") == tab.source?.session })
                        DockAction(uiText(R.string.compare_original), Glyph.Columns2, Modifier.weight(1f)) { compare(source, id) }
                    if (!row.archiveOnly && previous != null && previous != source &&
                        app.rows.any { it.str("ID") == previous && it.str("Session") == tab.source?.session })
                        DockAction(uiText(R.string.compare_previous), Glyph.Compare, Modifier.weight(1f)) { compare(previous, id) }
                }
                DividerLine(false)
                if ((showRequest && !x.isNull("Sent")) ||
                    (!showRequest && !x.isNull("Response") && !x.isNull("Delivered"))) {
                    Box(Modifier.gutter().padding(top = 10.dp)) {
                        Segments(if (showRequest) listOf(uiText(R.string.original_request), uiText(R.string.sent)) else listOf(uiText(R.string.upstream_response), uiText(R.string.delivered)),
                            if (actual) 1 else 0, 40) { actual = it == 1 }
                    }
                }
                if (x.str("State") == "重放失败") {
                    Notice(x.str("Note").recordLabel().ifBlank { uiText(R.string.repeatereditor_incomplete_response) } + uiText(R.string.repeatereditor_the_server_may_have_received_the), Tone.GOLD,
                        Glyph.TriangleAlert)
                }
                if (message != null) key(message) {
                    val display = rememberBodyDisplay(message)
                    MessageContent(x, message, !showRequest, null, { inspect = true }, decode,
                        local = !showRequest && x.isNull("Response"), display = display) { read = it }
                } else Note(uiText(R.string.no_response_received))
                InfoRow(uiText(R.string.open_record_details), app.number(x), icon = Glyph.FileCode2) {
                    if (row.archiveOnly) showArchive(row)
                    else app.previewInOrder(PreviewRef(id, initialTab = if (showRequest) 1 else 2), emptyList())
                }
            }
        }
    }
}

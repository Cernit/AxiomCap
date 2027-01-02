package dev.axiomcap

import android.net.InetAddresses
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.Surface
import kotlinx.coroutines.*

private enum class DetailSheet { ANNOTATION, EXPORT, BREAKPOINT }

fun statusText(code: Int): String {
    val reason =
        when (code) {
            200 -> "OK"
            201 -> "Created"
            202 -> "Accepted"
            206 -> "Partial Content"
            204 -> "No Content"
            301 -> "Moved"
            302 -> "Found"
            304 -> "Not Modified"
            307 -> "Temporary Redirect"
            308 -> "Permanent Redirect"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            408 -> "Request Timeout"
            409 -> "Conflict"
            422 -> "Unprocessable Entity"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            504 -> "Gateway Timeout"
            else -> ""
        }
    return "$code $reason".trim()
}

fun Json.status(): String {
    val code = optInt("Code")
    if (code > 0) return statusText(code)
    val delivered = deliveredCode()
    if (delivered > 0) return statusText(delivered) + uiText(R.string.detail_local)
    return str("State").recordLabel()
}

@Composable
fun RequestTitle(app: CapApp, x: Json) {
    Column(
        Modifier.gutter().padding(vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HLine {
            Label(
                x.str("Method").ifEmpty { x.str("Protocol") },
                size = 17,
                color = x.methodColor(),
                mono = true,
            )
            SelectionContainer(Modifier.weight(1f)) {
                Label(
                    x.str("Path").ifEmpty { x.title() },
                    size = 18,
                    mono = true,
                    bold = true,
                    lines = 3,
                )
            }
            Label(app.number(x), color = Muted, mono = true)
        }
        HLine {
            if (
                x.str("Protocol").startsWith("HTTPS") ||
                    x.optJSONObject("Request")?.str("URL")?.startsWith("https:") == true
            )
                IconLine(Glyph.LockKeyhole, Muted, 15)
            Label(if (x.http()) x.title() else x.endpoint(), Modifier.weight(1f), 14, Muted)
            Label(x.str("Source").sourceLabel(), size = 13, color = Muted)
        }
    }
}

private fun Json.draft(action: String, number: String): Json {
    val host = str("Host")
    val pkg = str("App").takeUnless { it.startsWith("UID ") || it == "AxiomCap" }.orEmpty()
    val numeric = host.isEmpty() || InetAddresses.isNumericAddress(host)
    return json(
        "Action" to action,
        "From" to number,
        "App" to pkg,
        "Host" to if (numeric) "" else host,
        "IP" to if (numeric) str("IP").ifBlank { host } else "",
        "Path" to str("Path").substringBefore("?"),
        "Method" to str("Method"),
        "Code" to if (action == "response") optInt("Code") else 0,
    )
}

@Composable
internal fun PreviewPage(
    app: CapApp,
    title: String,
    back: () -> Unit,
    action: @Composable RowScope.() -> Unit = {},
    bookmark: (@Composable () -> Unit)? = null,
    footer: @Composable () -> Unit = {},
    backEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(enabled = LocalPageActive.current && backEnabled, onBack = back)
    val explicit = app.previewOrder
    val rules = app.tab == WorkspaceTab.RULES
    val window = app.currentWindow?.takeIf { !rules && explicit.isEmpty() }
    val page = window?.pageFor(app.selected)
    val rows = if (rules) app.breakpointHistory else if (page != null) emptyList() else app.filteredRows
    val order = remember(rows, explicit) { explicit.ifEmpty { rows.map { PreviewRef(it.str("ID")) } } }
    val index = page?.indexOf(app.selected) ?: if (explicit.isEmpty()) order.indexOfFirst { it.id == app.selected } else order.indexOf(app.preview)
    val count = page?.count ?: order.size
    val scope = rememberCoroutineScope()
    fun go(position: Int) {
        if (window != null && page != null) {
            val from = app.selected
            val neighbor = page[position]
            if (neighbor != null) app.selected = neighbor.str("ID")
            else scope.launch {
                try {
                    val next = window.query.page(app, index, from)
                    if (app.selected != from || next[next.focus]?.str("ID") != from) return@launch
                    val row = next[next.focus + position - index] ?: return@launch
                    window.previewPage = next
                    app.selected = row.str("ID")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    app.message = mutationMessage(e.message.orEmpty())
                }
            }
        } else if (explicit.isEmpty()) app.selected = order[position].id else app.previewInOrder(order[position], order)
    }
    Column(Modifier.fillMaxSize().background(CanvasColor).semantics { paneTitle = title }) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth / androidx.compose.ui.platform.LocalDensity.current.fontScale < 360.dp
            val button = if (compact) 40 else 44
            HLine(Modifier.padding(end = 5.dp).heightIn(min = 56.dp), 0) {
                TinyButton(Glyph.ArrowLeft, uiText(R.string.back), box = if (compact) 42 else 54, size = 23, onClick = back)
                HLine(Modifier.weight(1f), 5) {
                    Label(title, Modifier.weight(1f, false), if (compact) 16 else 18, bold = true)
                    if (index >= 0 && count > 1 && !compact)
                        Label("${index + 1}/$count", size = 12, color = Muted, lines = 1)
                }
                bookmark?.invoke()
                if (index >= 0 && count > 1) {
                    val kind = if (app.preview.messageIndex > 0) uiText(R.string.historysearch_messages) else uiText(R.string.sessions_records)
                    TinyButton(Glyph.ChevronUp, uiText(R.string.detail_previous, kind), box = button, enabled = index > 0) { go(index - 1) }
                    TinyButton(Glyph.ChevronDown, uiText(R.string.detail_next, kind), box = button, enabled = index < count - 1) { go(index + 1) }
                }
                action()
            }
        }
        DividerLine(false)
        Column(Modifier.fillMaxWidth().weight(1f), content = content)
        footer()
    }
}

@Composable
private fun RecordHeader(x: Json) {
    Column(Modifier.fillMaxWidth().gutter().padding(vertical = 13.dp)) {
        HLine(space = 9) {
            Label(x.str("Method").ifEmpty { x.str("Protocol") }, size = 14, mono = true,
                bold = true, color = x.methodColor())
            SelectionContainer(Modifier.weight(1f)) {
                Endpoint(x.str("Path").ifBlank { x.title() }, size = 16, lines = 3)
            }
        }
        Gap(6)
        HLine(space = 6) {
            if (x.str("Origin").startsWith("https://") || x.str("Protocol").startsWith("HTTPS"))
                IconLine(Glyph.LockKeyhole, Muted, 14)
            Label(x.title() + " · " + x.str("Protocol").replace("HTTPS/", "HTTP/"),
                Modifier.weight(1f), 13, Muted, lines = 2)
            Label(stamp(x.optLong("At")), size = 12, color = Muted, mono = true)
        }
    }
}

@Composable
private fun RelatedRequest(count: Int, original: Json?, onClick: () -> Unit) {
    if (original == null && count == 0) return
    Gap(12)
    GroupCard {
        if (original != null) {
            Setting(uiText(R.string.compare_with_original), Glyph.Columns2, subtitle = uiText(R.string.detail_original_request) + stamp(original.optLong("At"), "HH:mm:ss.SSS"),
                tone = Tone.ORANGE, onClick = onClick)
        } else {
            Setting(uiText(R.string.compare_similar_requests), Glyph.Columns2, value = uiText(R.string.count_records, count), subtitle = uiText(R.string.same_site_method_and_path),
                tone = Tone.ORANGE, onClick = onClick)
        }
    }
}

@Composable
internal fun Detail(
    app: CapApp,
    openCertificate: () -> Unit,
    create: (Json) -> Unit,
    openRepeater: (Json, RepeaterRequest) -> Unit,
    showRecords: (String, RecordFilter) -> Unit,
) {
    val focus = LocalFocusManager.current
    LaunchedEffect(Unit) { focus.clearFocus() }
    // Carry only the chosen tab between records. Scroll, expanded fields and edits are per record.
    val selectedTab = rememberSaveable { mutableIntStateOf(-1) }
    key(app.preview) {
        var input by remember { mutableStateOf<ByteArray?>(null) }
        var frame by remember { mutableStateOf<Pair<Int, Json>?>(null) }
        val tab = if (app.preview.messageIndex == 0 && app.preview.initialTab < 0) selectedTab
            else remember { mutableIntStateOf(app.preview.initialTab) }
        val decode: (ByteArray) -> Unit = { input = it }
        // Keep the detail, including its expanded fields and scroll position, under the picker.
        var comparing by retain { mutableStateOf<Pair<Json, Json?>?>(null) }
        Box(Modifier.fillMaxSize()) {
            val covered = input != null || frame != null || comparing != null
            Box(Modifier.behindPage(covered).then(if (covered) Modifier.clearAndSetSemantics {} else Modifier)) {
                RecordDetail(
                    app, tab, openCertificate, create, decode, showRecords, openRepeater,
                    covered = covered, openComparison = { a, b -> comparing = a to b },
                ) { index, m -> frame = index to m }
            }
            comparing?.let { (a, b) -> RecordComparer(app, a, b) { comparing = null } }
            frame?.let { (index, message) ->
                Surface(Modifier.fillMaxSize().then(if (input == null) Modifier else Modifier.clearAndSetSemantics {})) {
                    val mode = BodyMode.HEX.takeIf { message.str("Encoding").isNotEmpty() }
                    BodyReader(uiText(R.string.message_number, index), message, mode, "", false, decode) { frame = null }
                }
            }
            input?.let { bytes ->
                Surface(Modifier.fillMaxSize()) { DecoderPage(bytes) { input = null } }
            }
        }
    }
}

@Composable
private fun RecordDetail(
    app: CapApp,
    selectedTab: MutableIntState,
    openCertificate: () -> Unit,
    create: (Json) -> Unit,
    decode: (ByteArray) -> Unit,
    showRecords: (String, RecordFilter) -> Unit,
    openRepeater: (Json, RepeaterRequest) -> Unit,
    covered: Boolean,
    openComparison: (Json, Json?) -> Unit,
    openMessage: (Int, Json) -> Unit,
) {
    val id = app.selected
    val window = app.currentWindow
    val pagedRow = window?.pageFor(id)?.row(id)
    val summary by remember(id) {
        derivedStateOf { app.inspectionRows.firstOrNull { it.str("ID") == id } }
    }
    val recordSession = remember(id) { pagedRow?.str("Session") ?: summary?.str("Session") ?: app.viewedSession }
    var record by remember { mutableStateOf<Json?>(null) }
    var original by remember { mutableStateOf<Json?>(null) }
    var pending by remember { mutableStateOf<Json?>(null) }
    var issue by remember { mutableStateOf("") }
    var replay by remember { mutableStateOf(false) }
    val menu = remember { OverflowMenu() }
    var sheet by remember { mutableStateOf<DetailSheet?>(null) }
    var passthrough by remember { mutableStateOf<String?>(null) }
    var pluginView by rememberSaveable { mutableStateOf(false) }
    var inspecting by remember { mutableIntStateOf(-1) }
    var scripts by rememberSaveable { mutableStateOf("") }
    var full by remember { mutableStateOf<BodyMode?>(null) }
    var savedBody by remember { mutableStateOf<SavedBody?>(null) }
    var packetTerm by rememberSaveable { mutableStateOf("") }
    var payload by rememberSaveable { mutableStateOf(false) }
    var connection by remember { mutableStateOf(false) }
    val search = if (app.tab == WorkspaceTab.RULES) null
        else app.inlineResults?.takeIf { id in it.ids } ?: app.filter.effective.text
    val messageIndex = app.preview.messageIndex
    // An explicit evidence or diagnosis link always targets the original
    // message, even if a search happened to match a rewritten copy.
    val explicitTab = app.preview.initialTab >= 0
    val hit = (pagedRow?.searchExcerpt() ?: search?.hits?.get(id))?.takeIf { messageIndex == 0 && !explicitTab }
    var compare by rememberSaveable { mutableStateOf(hit == null && !explicitTab) }
    var result by rememberSaveable { mutableStateOf(hit == null && !explicitTab) }
    var showSent by rememberSaveable { mutableStateOf(hit?.version == "Sent") }
    var showDelivered by rememberSaveable { mutableStateOf(hit?.version == "Delivered") }
    fun back() {
        app.selected = ""
    }
    LaunchedEffect(summary, pagedRow?.optLong("RowVersion"), app.storedStatus(recordSession)?.closing,
        sheet == DetailSheet.ANNOTATION) {
        if (sheet == DetailSheet.ANNOTATION) return@LaunchedEffect
        try {
            val x = app.readRecord(recordSession, id)
            record = x
            issue = ""
            if (x.ticket() && pending == null) pending = x
            if (x.str("Parent") != "") original = runCatching { app.readRecord(recordSession, x.str("Parent")) }.getOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = mutationMessage(e.message.orEmpty())
            if (e.message != "history_closing") record = null
        }
    }
    val hold = pending
    if (hold != null) {
        ExchangeEditor(app, hold, false, summary?.str("Ticket") == hold.str("Ticket"), close = ::back)
        return
    }
    // A running capture may evict the selected row. Let the editor discard
    // the preview and keep its draft so the user can pick another sample.
    if (scripts.isNotEmpty()) {
        val sample = record ?: summary ?: json("ID" to id)
        ExtensionCenter(app, sample, selectedTab.intValue != 1 && sample.optInt("Code") > 0,
            start = scripts) { scripts = "" }
        return
    }
    val x = record
    if (x == null) {
        PreviewPage(app, uiText(R.string.record_preview), ::back, backEnabled = !covered) {
            if (issue.isNotEmpty()) Empty(Glyph.Info, issue, "")
            else LoadingProgress()
        }
        return
    }
    val inspectors = remember(x, app.plugins.items) {
        app.plugins.actions.filter { it.kind == "inspectors" && it.plugin.matches(x) }
    }
    if (pluginView && inspectors.isNotEmpty()) {
        PluginInspectors(app, x, inspectors) { pluginView = false }
        return
    }
    val request = x.optJSONObject("Request")
    val response = x.optJSONObject("Response")
    val sent = x.optJSONObject("Sent")
    val delivered = x.optJSONObject("Delivered")
    val shownRequest = x.viewedMessage(response = false, actual = showSent)
    val shownResponse = x.viewedMessage(response = true, actual = showDelivered)
    passthrough?.let { host -> ConfirmPassthrough(app, host) { passthrough = null } }
    fun dismiss() { sheet = null }
    fun addBreakpoint(action: String) {
        dismiss()
        create(x.draft(action, app.number(x)))
    }
    when (sheet) {
        DetailSheet.ANNOTATION -> AnnotationSheet(app, x, ::dismiss)
        DetailSheet.EXPORT -> RecordExportSheet(app, x.str("Session"), listOf(x), close = ::dismiss)
        DetailSheet.BREAKPOINT -> Sheet(uiText(R.string.set_breakpoint), ::dismiss) {
            Note(uiText(R.string.only_future_matching_requests_or_responses))
            Setting(uiText(R.string.request_breakpoint), Glyph.CirclePause, uiText(R.string.pause_before_sending), tone = Tone.ORANGE) { addBreakpoint("request") }
            Setting(uiText(R.string.response_breakpoint), Glyph.CirclePause, uiText(R.string.pause_before_delivery), tone = Tone.ORANGE) { addBreakpoint("response") }
        }
        null -> Unit
    }
    if (inspecting >= 0 && shownRequest != null) {
        InspectorPage(shownRequest, shownResponse, decode, inspecting) { inspecting = -1 }
        return
    }
    if (replay && request != null) {
        ExchangeEditor(app, x, true, true, openRepeater = { openRepeater(x, it) }) { replay = false }
        return
    }
    val parent = original
    if (compare && x.str("Parent") != "") {
        Comparison(app, x, parent, ::back, { compare = false }) { replay = true }
        return
    }
    if (result && x.modified() && (sent != null || delivered != null)) {
        Delivery(app, x, ::back) { result = false }
        return
    }
    val http = request != null && !connection
    val har = x.str("Source") == HAR_SOURCE
    val imported = har || x.str("Source") == JSON_SOURCE
    val observed = x.optBoolean("ReadOnly") && !imported
    val offline = imported || x.str("Source") == "离线明文"
    val readOnly = offline || observed || (app.debug && !app.captureSetup.capabilities.controlsTraffic)
    val socket = !har && x.str("Application") == "WebSocket" && x.optInt("Code") == 101
    val canReplay = x.optBoolean("CanReplay") && x.optLong("RowVersion") > 0
    val relatedCount = remember(x, app.inspectionRows, http, parent) {
        if (http && !socket && parent == null) app.relations(x).sameRoute.size else 0
    }
    val related: @Composable () -> Unit = {
        RelatedRequest(relatedCount, parent) {
            if (parent != null) openComparison(parent, x) else openComparison(x, null)
        }
    }
    val tabs = if (socket) listOf(uiText(R.string.overview), uiText(R.string.request), uiText(R.string.response), uiText(R.string.historysearch_messages), uiText(R.string.comparison_duration)) else listOf(uiText(R.string.overview), uiText(R.string.request), uiText(R.string.response), uiText(R.string.comparison_duration))
    val tab = selectedTab.intValue.takeIf { it in tabs.indices } ?: hit?.tab?.takeIf { it in tabs.indices } ?: when {
        socket -> 3
        response != null -> 2
        delivered != null -> 0
        request != null -> 1
        else -> 0
    }
    val message = if (tab == 2) shownResponse else shownRequest
    val version = if (tab == 2) {
        if (shownResponse === delivered) "Delivered" else "Response"
    } else if (shownRequest === sent) "Sent" else "Request"
    val matching = hit?.takeIf { it.tab == tab && it.version == version }
    if (payload) {
        ConnectionContents(app, x) { payload = false }
        return
    }
    if (packetTerm.isNotEmpty()) {
        PacketBrowser(app, x.str("Session"), { packetTerm = "" }, packetTerm)
        return
    }
    savedBody?.let { body ->
        RecordingSlices(app, body.session, body.index, body.side, body.size, decode) { savedBody = null }
        return
    }
    val info = if (http && tab in 1..2 && message != null && (version == "Request" || version == "Response"))
        rememberBodyInfo(app, x, message) else null
    val stored = remember(info?.value, tab) { info?.value?.savedBody(x, if (tab == 2) "res" else "req") }
    val display = if (http && tab in 1..2 && message != null) rememberBodyDisplay(message, stored) else null
    if (full != null && message != null && display != null) {
        val find = when {
            matching?.field != "body" -> ""
            search?.query?.regex == false -> search.query.term
            matching.match.codePointCount(0, matching.match.length) > 64 -> matching.match.removeSuffix("…")
            else -> matching.match
        }
        BodyReader(
            when (version) {
                "Sent" -> uiText(R.string.sent_body)
                "Delivered" -> if (response == null) uiText(R.string.local_response_body) else uiText(R.string.delivered_body)
                "Response" -> uiText(R.string.response_body)
                else -> uiText(R.string.request_body)
            },
            message,
            full,
            find,
            search?.query?.caseSensitive == true,
            decode,
            display,
            { full = null },
        )
        return
    }
    val editable = !readOnly && !socket
    fun editScript(action: String) {
        selectedTab.intValue = tab
        scripts = action
    }
    fun editHit(rule: Json) {
        if (rule.isBreakpoint()) create(rule) else editScript("script:" + rule.str("ID"))
    }
    fun leave() {
        if (connection) connection = false else back()
    }
    PreviewPage(
        app,
        if (http) uiText(R.string.request_details) else uiText(R.string.connection_details),
        ::leave,
        // A detail reloaded after rotation must not intercept Back from the picker above it.
        backEnabled = !covered,
        bookmark = {
            TinyButton(if (x.annotated()) Glyph.BookmarkCheck else Glyph.Bookmark, uiText(R.string.marks_and_notes),
                if (x.annotated()) Active else Ink, box = 40, size = 20) { sheet = DetailSheet.ANNOTATION }
        },
        action = {
            menu.Button {
                Item(uiText(R.string.marks_and_notes), Glyph.Bookmark) { sheet = DetailSheet.ANNOTATION }
                if (http) {
                    Item(uiText(R.string.parameter_inspector), Glyph.Braces) { inspecting = 0 }
                    Item(uiText(R.string.compare_with_another_record), Glyph.Columns2) { openComparison(x, null) }
                    if (request.str("URL").isNotBlank() && !socket) {
                        if (!imported && !observed) Item(uiText(R.string.quick_edit), Glyph.SquarePen) { editScript("quick") }
                        Item(uiText(R.string.test_with_script), Glyph.Code) { editScript("trial") }
                    }
                }
                if (x.str("Host").isNotEmpty())
                    Item(uiText(R.string.filter_by_this_domain), Glyph.ListFilter) {
                        showRecords(x.str("Session"), RecordFilter(host = x.str("Host"), exactHost = true))
                        back()
                    }
                x.passthroughHost(app.httpsPolicy)?.let { host ->
                    Item(uiText(R.string.pass_through_this_domain), Glyph.LockKeyhole) { passthrough = host }
                }
                Item(uiText(R.string.export_records), Glyph.Share) { sheet = DetailSheet.EXPORT }
                if (http && offline && canReplay)
                    Item(uiText(R.string.replay_full_request_copy), Glyph.Repeat2) { replay = true }
                if (editable) Item(uiText(R.string.block_this_request), Glyph.ShieldBan) { editScript("block") }
                if (http && editable) {
                    Item(uiText(R.string.request_breakpoint), Glyph.ArrowUp) { addBreakpoint("request") }
                    Item(uiText(R.string.response_breakpoint), Glyph.ArrowDown) { addBreakpoint("response") }
                }
                if (x.str("Parent") != "")
                    Item(uiText(R.string.compare_replay), Glyph.Compare) { compare = true }
                if (x.modified())
                    Item(uiText(R.string.result), Glyph.CheckCheck) { result = true }
            }
        },
        footer = {
            if (!http) {
                val label = if (connection) uiText(R.string.back_to_details) else uiText(R.string.back_to_list)
                if (x.canSuggestCertificate()) Footer(uiText(R.string.https_inspection), label, ::leave, click = openCertificate)
                else Footer(label, click = ::leave)
            } else {
                if (!editable) Label(
                    when {
                        app.practice != null -> uiText(R.string.practice_marks_and_notes_are_cleared)
                        imported -> uiText(R.string.read_only_import_replay_and_breakpoints)
                        offline -> uiText(R.string.read_only_import_only_copies_can)
                        socket -> uiText(R.string.read_only_message_stream_replay_and)
                        canReplay -> uiText(R.string.read_only_connection_replay_a_complete)
                        else -> uiText(R.string.read_only_connection_replay_and_breakpoints)
                    },
                    Modifier.fillMaxWidth().gutter().padding(vertical = 5.dp), 12, Muted, align = TextAlign.Center,
                )
                Dock {
                    DockAction(uiText(R.string.compare), Glyph.Columns2, Modifier.weight(1f)) { openComparison(x, null) }
                    if (editable) {
                        DockAction(uiText(R.string.breakpoints), Glyph.CirclePause, Modifier.weight(1f)) { sheet = DetailSheet.BREAKPOINT }
                        DockAction(uiText(R.string.detail_edit), Glyph.SquarePen, Modifier.weight(1f), enabled = request.str("URL").isNotBlank()) {
                            editScript("quick")
                        }
                    } else DockAction(uiText(R.string.codec), Glyph.Binary, Modifier.weight(1f)) {
                        val source = if (tab == 1) shownRequest else shownResponse ?: shownRequest
                        decode(source?.body()?.takeIf { it.isNotEmpty() } ?: x.str("Path").toByteArray())
                    }
                    if (canReplay && !offline)
                        Act(uiText(R.string.replay), Modifier.weight(1.55f), icon = Glyph.Repeat2, height = 42, size = 14) { replay = true }
                    else Act(uiText(R.string.export), Modifier.weight(1.15f), icon = Glyph.Share, height = 42, size = 14) { sheet = DetailSheet.EXPORT }
                }
            }
        },
    ) {
        key(tab, connection) {
            Scroll(Modifier.pageEntrance(tab)) {
                if (http) {
                    RecordHeader(x)
                    Tabs(tabs, tab) { selectedTab.intValue = it }
                } else RequestTitle(app, x)
                if (!http || tab == 0) {
                    ContentLink(app, x) { payload = true }
                    PacketLink(app, x) { packetTerm = it }
                }
                if (x.has("Simulation")) Note(uiText(R.string.simulation) + x.simulationLabel(), true)
                RecordFindings(x) { evidenceTab ->
                    selectedTab.intValue = evidenceTab
                    showSent = false
                    showDelivered = false
                }
                if (inspectors.isNotEmpty())
                    InfoRow(uiText(R.string.plugin_analysis), inspectors.singleOrNull()?.title ?: uiText(R.string.item_count, inspectors.size), icon = Glyph.Package) {
                        pluginView = true
                    }
                if (x.annotated()) AnnotationSummary(x) { sheet = DetailSheet.ANNOTATION }
                if (!http) {
                    DividerLine(false)
                    Connection(app, x, ::editHit, hit?.messageIndex ?: messageIndex, decode, openMessage)
                } else {
                    if (tab == 0 && har) Note(x.str("Note").recordLabel())
                    else if (tab == 0 && observed) Note(uiText(R.string.passive_mode_is_read_only_original))
                    if (tab == 1 && sent != null || tab == 2 && delivered != null && response != null) {
                        Gap(10)
                        Box(Modifier.gutter()) {
                            if (tab == 1)
                                Segments(listOf(uiText(R.string.original_request), uiText(R.string.sent)), if (showSent) 1 else 0, 40) { showSent = it == 1 }
                            else
                                Segments(listOf(uiText(R.string.upstream_response), uiText(R.string.delivered)), if (showDelivered) 1 else 0, 40) { showDelivered = it == 1 }
                        }
                        if (tab == 1 && showSent && !imported) Note(uiText(R.string.showing_the_sent_version_replay_starts))
                    }
                    when {
                        tab == 0 -> {
                            Overview(app, x, ::editHit) { connection = true }
                            related()
                            InfoRow(uiText(R.string.marks_and_notes), if (x.annotated()) uiText(R.string.marked) else "", icon = Glyph.Bookmark) { sheet = DetailSheet.ANNOTATION }
                        }
                        tab == tabs.lastIndex -> RequestTiming(x)
                        socket && tab == 3 -> StreamMessages(x, hit?.messageIndex ?: messageIndex, decode, openMessage)
                        message == null || display == null ->
                            Empty(Glyph.Info, x.str("State").recordLabel(), x.str("Note").recordLabel().ifBlank { uiText(R.string.no_response_yet) })
                        tab == 2 && response == null && delivered != null -> {
                            Note(
                                if (x.str("State") == "发送失败") uiText(R.string.no_upstream_response_the_client_received)
                                else uiText(R.string.the_request_never_reached_the_server),
                                true,
                            )
                            key(tab) {
                                MessageContent(x, delivered, true, matching, { inspecting = 2 }, decode, local = true,
                                    display = display, related = related) { full = it }
                            }
                        }
                        else -> {
                            if (tab == 2 && response != null && delivered != null && !x.modified()) {
                                Note(
                                    uiText(R.string.upstream_returned_the_client_received_locally, statusText(response.optInt("Code")), x.str("State").recordLabel(), statusText(delivered.optInt("Code"))),
                                    true,
                                )
                            }
                            key(tab, version) {
                                MessageContent(x, message, tab == 2, matching, { inspecting = if (tab == 2) 2 else 0 }, decode,
                                    display = display, related = related, bodyActions = {
                                        SavedBodyActions(app, info, stored, message.optLong("Size")) { savedBody = it }
                                    }) { full = it }
                            }
                        }
                    }
                    if (!imported && !socket && !canReplay && !x.optBoolean("CanReplay")) {
                        if (x.optJSONArray("ScriptRuns")?.objects()?.any { it.str("Action") == "responders" } == true)
                            Note(uiText(R.string.replay_is_disabled_for_local_responses))
                        else Note(when (x.str("ReplayUnavailable")) {
                            "closed_history" -> uiText(R.string.load_this_record_into_the_workspace)
                            "in_progress" -> uiText(R.string.exchange_in_progress_check_replay_availability)
                            "protocol_upgrade" -> uiText(R.string.upgraded_connections_cannot_be_replayed)
                            "incomplete_request" -> uiText(R.string.replay_unavailable_request_body_incomplete_or)
                            else -> uiText(R.string.replay_requires_a_complete_reusable_request)
                        }, true)
                    }
                    if (x.str("Source") == "离线明文") Note(x.str("Note").recordLabel())
                    if (x.str("Parent") != "" && parent == null) Note(uiText(R.string.original_record_missing_from_this_session), true)
                }
            }
        }
    }
}

@Composable
private fun HitInfo(app: CapApp, x: Json, create: (Json) -> Unit) {
    x.hits().forEach { h ->
        if (x.str("Source") == JSON_SOURCE) {
            // The original rule may have the same ID as an unrelated local rule.
            InfoRow(uiText(R.string.rules_matched_in_original_session), h.str("Name"))
            return@forEach
        }
        val rewrite = if (h.isBreakpoint()) null else app.scripts.find {
            it.id == h.str("ID") && it.decision?.id == h.str("Action")
        }
        val rule = if (h.isBreakpoint()) app.rules.find { it.str("ID") == h.str("ID") }
            else rewrite?.decisionRule()
        InfoRow(
            uiText(R.string.matched_rules),
            h.str("Name"),
            click =
                if (rule == null) null
                else {
                    { create(rule) }
                },
        )
        if (rule == null) Note(uiText(R.string.this_rule_has_expired_or_was))
        else if (rule.optBoolean("Enabled"))
            Link(uiText(R.string.disable_rule), Danger) {
                if (rewrite != null) app.saveRewrite(rewrite, rewrite.copy(enabled = false))
                else app.update(rule.copy().put("Enabled", false))
            }
    }
}

@Composable
private fun Connection(
    app: CapApp, x: Json, create: (Json) -> Unit, messageIndex: Int,
    decode: (ByteArray) -> Unit, openMessage: (Int, Json) -> Unit,
) {
    val encrypted = x.encryptedConnection()
    val stream = !x.http() && x.has("Messages")
    if (stream && messageIndex > 0) StreamMessages(x, messageIndex, decode, openMessage)
    Gap(18)
    Section(if (encrypted) uiText(R.string.encrypted_connection) else uiText(R.string.connection_info)) {
        if (encrypted) IconLine(Glyph.LockKeyhole, Body, 20)
    }
    if (encrypted) Note(uiText(R.string.replay_requires_a_plain_text_path))
    if (x.str("Note") != "") Note(x.str("Note").recordLabel())
    if (x.has("OriginalSource")) InfoRow(uiText(R.string.original_source), x.str("OriginalSource").sourceLabel())
    InfoRow(uiText(R.string.app), appName(x.str("App").ifBlank { uiText(R.string.unknown_app) }))
    InfoRow(uiText(R.string.protocol), x.str("Protocol"), true)
    ProtocolInfo(x)
    HttpsResult(x)
    if (x.str("Host") != "")
        InfoRow(
            uiText(R.string.domain_source),
            when (x.str("Protocol")) {
                "TLS" -> "TLS SNI"
                "QUIC" -> uiText(R.string.tls_sni_in_quic_handshake)
                "DNS", "mDNS", "LLMNR" -> uiText(R.string.dns_query)
                else -> "HTTP Host"
            },
        )
    InfoRow(uiText(R.string.connection_time), stamp(x.optLong("At"), "HH:mm:ss.SSS"), true)
    InfoRow(uiText(R.string.status), x.str("State").recordLabel())
    if (x.optInt("Code") == 0 && x.deliveredCode() > 0) {
        InfoRow(uiText(R.string.upstream_response), uiText(R.string.unsent_no_upstream_response))
        InfoRow(uiText(R.string.local_delivery), statusText(x.deliveredCode()), true)
    }
    if (x.str("Connection") != "") InfoRow(uiText(R.string.connection_id), x.str("Connection"), true)
    if (x.optLong("Size") > 0)
        InfoRow(
            if (x.has("DNS") && !x.http()) uiText(R.string.query_size)
            else if (x.str("Transport") == "UDP" || x.str("Protocol") == "QUIC") uiText(R.string.first_datagram)
            else if (x.str("Protocol").startsWith("UDP") || x.str("Protocol") == "DNS") uiText(R.string.datagram_size)
            else uiText(R.string.received),
            bytes(x.optLong("Size")),
            true,
        )
    HitInfo(app, x, create)
    if (x.canSuggestCertificate())
        Note(uiText(R.string.after_the_app_trusts_the_capture))
    if (stream && messageIndex == 0) StreamMessages(x, 0, decode, openMessage)
}

@Composable
private fun Overview(app: CapApp, x: Json, create: (Json) -> Unit, connection: () -> Unit) {
    Gap(8)
    val id = x.str("App")
    HLine(Modifier.gutter().heightIn(min = 88.dp), 14) {
        if (id.isNotEmpty() && !id.startsWith("UID ")) {
            AppIdentity(id)
            if (x.str("Source") == JSON_SOURCE) Label(uiText(R.string.import_records), size = 13, color = Muted)
            else if (x.optBoolean("ReadOnly")) Label(uiText(R.string.read_only_passive_mode), size = 13, color = Muted)
            else {
                IconLine(Glyph.CircleCheck, Green, 16)
                Label(uiText(R.string.confirmed), size = 13, color = Muted)
            }
        } else Label(id.ifEmpty { uiText(R.string.unknown_app) }, color = Muted)
    }
    DividerLine()
    if (x.has("OriginalSource")) InfoRow(uiText(R.string.original_source), x.str("OriginalSource").sourceLabel())
    if (x.str("Connection") != "")
        InfoRow(
            uiText(R.string.connections),
            x.str("Connection").take(6) + "  ·  " + x.endpoint(),
            true,
            click = connection,
        )
    InfoRow(uiText(R.string.protocol), x.str("Protocol"), true)
    ProtocolInfo(x)
    HttpsResult(x)
    InfoRow(
        if (x.str("Source") == "离线明文") uiText(R.string.imported_at) else uiText(R.string.start_time),
        stamp(x.optLong("At"), "HH:mm:ss.SSS"),
        true,
    )
    val code = x.optInt("Code")
    val deliveredCode = x.deliveredCode()
    when {
        code > 0 && deliveredCode > 0 -> {
            InfoRow(uiText(R.string.upstream_response), statusText(code), true)
            InfoRow(if (x.modified()) uiText(R.string.edited_before_delivery) else uiText(R.string.local_delivery), statusText(deliveredCode), true)
        }
        code == 0 && deliveredCode > 0 -> {
            InfoRow(uiText(R.string.upstream_response), if (x.str("State") == "发送失败") uiText(R.string.no_upstream_response) else uiText(R.string.unsent_no_upstream_response))
            InfoRow(uiText(R.string.local_delivery), "${statusText(deliveredCode)} · ${x.str("State").recordLabel()}", true)
        }
        else -> InfoRow(uiText(R.string.response_status), x.status(), true)
    }
    if (x.hasTiming()) InfoRow(uiText(R.string.total_duration), "${x.optLong("Duration")} ms", true)
    if (code > 0) InfoRow(uiText(R.string.response_size), bytes(x.optLong("Size")), true)
    listOf("RequestAction" to uiText(R.string.request), "ResponseAction" to uiText(R.string.response)).forEach { (k, label) ->
        if (x.str(k) != "") InfoRow(label, x.str(k))
    }
    ScriptRuns(x)
    HitInfo(app, x, create)
    if (x.str("Note") != "" && x.str("Source") !in listOf("离线明文", HAR_SOURCE)) Note(x.str("Note").recordLabel())
    if (!x.optBoolean("ReadOnly") && x.str("Source") !in listOf("离线明文", HAR_SOURCE) &&
        x.optInt("Code") != 101 && app.methodSetup.capabilities.controlsTraffic)
        Note(uiText(R.string.breakpoints_apply_to_future_requests))
}

@Composable
private fun RequestTiming(x: Json) {
    val total = x.optLong("Duration").coerceAtLeast(0)
    val prep = x.optLong("PreparationMs").coerceIn(0, total)
    val upstream = x.optLong("UpstreamMs").coerceIn(0, total - prep)
    val wait = x.optLong("WaitMs").coerceAtLeast(0)
    val available = x.hasTiming() && !x.ticket() &&
        !(x.optBoolean("ReadOnly") && x.str("Source") != JSON_SOURCE && x.optInt("Code") == 0)
    Section(uiText(R.string.total_duration), if (available) "$total ms" else "—")
    if (available && prep + upstream > 0L) {
        val times = listOf(prep, upstream, total - prep - upstream)
        val colors = listOf(Blue, Accent, Green)
        Row(Modifier.gutter().fillMaxWidth().height(12.dp).clip(CircleShape)) {
            times.forEachIndexed { i, t ->
                if (t > 0) Box(Modifier.weight(t.toFloat()).fillMaxHeight().background(colors[i]))
            }
        }
        Gap(12)
        times.forEachIndexed { index, time ->
            HLine(Modifier.gutter().heightIn(min = 36.dp)) {
                Box(Modifier.size(9.dp).background(colors[index], CircleShape))
                Label(listOf(uiText(R.string.preparing_request), uiText(R.string.waiting_for_upstream), uiText(R.string.transferring_body))[index], Modifier.weight(1f), 14, Body)
                Label("$time ms", size = 14, mono = true)
            }
        }
    } else Notice(if (available) uiText(R.string.no_phase_timing_data_for_this) else uiText(R.string.no_timing_data_available_for_this))
    if (wait > 0) InfoRow(uiText(R.string.breakpoint_wait_excluded_from_total), "$wait ms", true)
    Gap(10)
    DividerLine()
    InfoRow(if (x.str("Source") == "离线明文") uiText(R.string.imported_at) else uiText(R.string.start_time), stamp(x.optLong("At"), "HH:mm:ss.SSS"), true)
    InfoRow(uiText(R.string.server_address), x.endpoint(), true)
    InfoRow(uiText(R.string.protocol), x.str("Protocol"), true)
    if (x.has("Simulation")) Note(uiText(R.string.simulated_network_requests_are_excluded_from))
}

@Composable
fun Metrics(vararg items: Pair<String, String>) {
    HLine(Modifier.gutter().padding(vertical = 20.dp), 12) {
        items.forEach { (label, value) ->
            Column(Modifier.weight(1f)) {
                Label(label, size = 13, color = Muted)
                Gap(5)
                Label(value, mono = true, size = 15)
            }
        }
    }
}

@Composable
private fun Delivery(app: CapApp, x: Json, back: () -> Unit, detail: () -> Unit) {
    val delivered = x.optJSONObject("Delivered")
    val sent = x.optJSONObject("Sent")
    PreviewPage(app, uiText(R.string.result), back, footer = { Footer(uiText(R.string.back_to_list), uiText(R.string.record_details), detail, click = back) }) {
        Scroll {
            RequestTitle(app, x)
            DividerLine(false)
            Section(
                when {
                    x.str("State") != "已修改" -> x.str("State").recordLabel()
                    delivered != null -> uiText(R.string.modified_version_delivered)
                    else -> uiText(R.string.modified_version_sent)
                }
            ) {
                if (x.str("State") == "已修改") IconLine(Glyph.CircleCheck, Green, 19)
            }
            DividerLine()
            Metrics(
                uiText(R.string.status_code) to (delivered ?: x).status(),
                uiText(R.string.transfer_time) to "${x.optLong("Duration")} ms",
                uiText(R.string.breakpoint_wait) to "${x.optLong("WaitMs")} ms",
            )
            DividerLine(false)
            ScriptRuns(x)
            val messages = buildList {
                if (sent != null) {
                    x.optJSONObject("Request")?.let { add(uiText(R.string.original_request) to it) }
                    add(uiText(R.string.modified_request) to sent)
                }
                if (delivered != null) {
                    x.optJSONObject("Response")?.let { add(uiText(R.string.original_server_response) to it) }
                    add((if (x.modified()) uiText(R.string.modified_response) else uiText(R.string.locally_delivered_response)) to delivered)
                }
            }
            messages.forEach { (title, m) ->
                Gap(10)
                Section(title, bytes(m.optLong("Size")))
                if (m.str("URL") != "")
                    Label(m.str("Method") + " " + m.str("URL"), Modifier.gutter(), mono = true)
                m.optJSONObject("Headers")?.let { MessageFields(uiText(R.string.headers), it, false) }
                m.optJSONObject("Trailers")?.let { MessageFields(uiText(R.string.trailers), it, false) }
                val display = rememberBodyDisplay(m)
                val preview = display.preview
                when {
                    display.raw.isEmpty() -> BodyText(if (m.optBoolean("Partial")) uiText(R.string.body_omitted_or_unavailable) else uiText(R.string.empty_body_b))
                    preview == null -> LoadingProgress()
                    preview.image != null -> ImagePreview(preview.image, Modifier.height(220.dp))
                    preview.formatted != null -> BodyText(preview.formatted)
                    else -> {
                        if (preview.imageIssue.isNotEmpty()) Note(preview.imageIssue, true)
                        val hex = preview.displayText(display.raw, BodyMode.HEX)
                        if (hex == null) LoadingProgress()
                        else BodyText(hex, hex = true)
                    }
                }
            }
            Note(uiText(R.string.edits_apply_to_this_exchange_only))
        }
    }
}

package dev.axiomcap

import android.net.InetAddresses
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

private enum class ScriptAction { QUICK, TRY }
private enum class DetailSheet { ANNOTATION, SCOPE, EXPORT, BREAKPOINT }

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
    if (delivered > 0) return statusText(delivered) + "（本地）"
    return str("State")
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
    val bp = action != "block"
    return json(
        "Action" to action,
        "From" to number,
        "App" to pkg,
        "Host" to if (numeric) "" else host,
        "IP" to if (numeric) str("IP").ifBlank { host } else "",
        "Path" to str("Path").substringBefore("?"),
        "Method" to if (bp) str("Method") else "",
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
    BackHandler(enabled = backEnabled, onBack = back)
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
    Column(Modifier.fillMaxSize().background(Paper).semantics { paneTitle = title }) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val compact = maxWidth / androidx.compose.ui.platform.LocalDensity.current.fontScale < 360.dp
            val button = if (compact) 40 else 44
            HLine(Modifier.padding(end = 5.dp).heightIn(min = 56.dp), 0) {
                TinyButton(Glyph.ArrowLeft, "返回", box = if (compact) 42 else 54, size = 23, onClick = back)
                HLine(Modifier.weight(1f), 5) {
                    Label(title, Modifier.weight(1f, false), if (compact) 16 else 18, bold = true)
                    if (index >= 0 && count > 1 && !compact)
                        Label("${index + 1}/$count", size = 12, color = Muted, lines = 1)
                }
                bookmark?.invoke()
                if (index >= 0 && count > 1) {
                    val kind = if (app.preview.messageIndex > 0) "消息" else "记录"
                    TinyButton(Glyph.ChevronUp, "上一条$kind", box = button, enabled = index > 0) { go(index - 1) }
                    TinyButton(Glyph.ChevronDown, "下一条$kind", box = button, enabled = index < count - 1) { go(index + 1) }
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
private fun RecordHeader(x: Json, allowRepeater: Boolean, openRepeater: () -> Unit) {
    val canView = allowRepeater && x.repeaterCandidate()
    Column(Modifier.fillMaxWidth().gutter().padding(vertical = 13.dp)) {
        HLine(space = 9) {
            Label(x.str("Method").ifEmpty { x.str("Protocol") }, size = 14, mono = true,
                bold = true, color = x.methodColor())
            SelectionContainer(Modifier.weight(1f)) {
                Endpoint(x.str("Path").ifBlank { x.title() }, size = 16, lines = 3)
            }
            if (canView) Label(stamp(x.optLong("At")), size = 12, color = Muted, mono = true)
        }
        Gap(6)
        HLine(space = 6) {
            if (x.str("Origin").startsWith("https://") || x.str("Protocol").startsWith("HTTPS"))
                IconLine(Glyph.LockKeyhole, Muted, 14)
            Label(x.title() + " · " + x.str("Protocol").replace("HTTPS/", "HTTP/"),
                Modifier.weight(1f), 13, Muted, lines = 2)
            if (canView)
                Link("发送到重发器", Active, Glyph.Repeat2, openRepeater)
            else Label(stamp(x.optLong("At")), size = 12, color = Muted, mono = true)
        }
    }
}

@Composable
private fun RelatedRequest(count: Int, original: Json?, onClick: () -> Unit) {
    if (original == null && count == 0) return
    Gap(12)
    GroupCard {
        if (original != null) {
            Setting("与原记录对比", Glyph.Columns2, subtitle = "原请求 · " + stamp(original.optLong("At"), "HH:mm:ss.SSS"),
                tone = Tone.ORANGE, onClick = onClick)
        } else {
            Setting("对比同类请求", Glyph.Columns2, value = "$count 条", subtitle = "同一站点、方法和路径",
                tone = Tone.ORANGE, onClick = onClick)
        }
    }
}

@Composable
internal fun Detail(
    app: CapApp,
    openCertificate: () -> Unit,
    create: (Json) -> Unit,
    openRepeater: (Json, RepeaterRequest?) -> Unit,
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
            Box(if (covered) Modifier.clearAndSetSemantics {} else Modifier) {
                RecordDetail(
                    app, tab, openCertificate, create, decode, showRecords, openRepeater,
                    covered = covered, openComparison = { a, b -> comparing = a to b },
                ) { index, m -> frame = index to m }
            }
            comparing?.let { (a, b) -> RecordComparer(app, a, b) { comparing = null } }
            frame?.let { (index, message) ->
                Surface(Modifier.fillMaxSize().then(if (input == null) Modifier else Modifier.clearAndSetSemantics {})) {
                    val mode = BodyMode.HEX.takeIf { message.str("Encoding").isNotEmpty() }
                    BodyReader("消息 #$index", message, mode, "", false, decode) { frame = null }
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
    openRepeater: (Json, RepeaterRequest?) -> Unit,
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
    var scripts by rememberSaveable { mutableStateOf<ScriptAction?>(null) }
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
    if (scripts != null) {
        val sample = record ?: summary ?: json("ID" to id)
        ExtensionCenter(app, sample, selectedTab.intValue != 1 && sample.optInt("Code") > 0,
            startQuick = scripts == ScriptAction.QUICK) { scripts = null }
        return
    }
    val x = record
    if (x == null) {
        PreviewPage(app, "记录预览", ::back, backEnabled = !covered) {
            if (issue.isNotEmpty()) Empty(Glyph.Info, issue, "")
            else LinearProgressIndicator(Modifier.fillMaxWidth())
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
        DetailSheet.SCOPE -> ScopeEditor(app, ::dismiss, initial = x.str("Origin"), path = x.str("Path").substringBefore('?'))
        DetailSheet.BREAKPOINT -> Sheet("设置断点", ::dismiss) {
            Note("只暂停后续匹配的请求或响应。保存前可以修改匹配范围。")
            Setting("请求断点", Glyph.CirclePause, "发送前暂停", tone = Tone.ORANGE) { addBreakpoint("request") }
            Setting("响应断点", Glyph.CirclePause, "交付前暂停", tone = Tone.ORANGE) { addBreakpoint("response") }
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
    val tabs = if (socket) listOf("概览", "请求", "响应", "消息", "耗时") else listOf("概览", "请求", "响应", "耗时")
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
                "Sent" -> "实际发送正文"
                "Delivered" -> if (response == null) "本地响应正文" else "交付响应正文"
                "Response" -> "响应正文"
                else -> "请求正文"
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
    fun editScript(action: ScriptAction) {
        selectedTab.intValue = tab
        scripts = action
    }
    fun leave() {
        if (connection) connection = false else back()
    }
    PreviewPage(
        app,
        if (http) "请求详情" else "连接详情",
        ::leave,
        // A detail reloaded after rotation must not intercept Back from the picker above it.
        backEnabled = !covered,
        bookmark = {
            TinyButton(if (x.annotated()) Glyph.BookmarkCheck else Glyph.Bookmark, "标记与备注",
                if (x.annotated()) Active else Ink, box = 40, size = 20) { sheet = DetailSheet.ANNOTATION }
        },
        action = {
            menu.Button {
                val live = !readOnly && app.debug && x.str("Session") == app.session
                Item("标记与备注", Glyph.Bookmark) { sheet = DetailSheet.ANNOTATION }
                if (http) {
                    Item("参数检查器", Glyph.Braces) { inspecting = 0 }
                    Item("与其他记录对比", Glyph.Columns2) { openComparison(x, null) }
                    if (request.str("URL").isNotBlank() && !socket) {
                        if (!imported && !observed) Item("快速改包", Glyph.SquarePen) { editScript(ScriptAction.QUICK) }
                        Item("用脚本试跑", Glyph.Code) { editScript(ScriptAction.TRY) }
                    }
                }
                if (http && x.str("Origin").isNotEmpty())
                    Item("添加到目标范围", Glyph.Scan) { sheet = DetailSheet.SCOPE }
                if (x.str("Host").isNotEmpty())
                    Item("筛选同域名记录", Glyph.ListFilter) {
                        showRecords(x.str("Session"), RecordFilter(host = x.str("Host"), exactHost = true))
                        back()
                    }
                x.passthroughHost(app.httpsPolicy)?.let { host ->
                    Item("透传此域名", Glyph.LockKeyhole) { passthrough = host }
                }
                Item("导出记录", Glyph.Share) { sheet = DetailSheet.EXPORT }
                if (http && offline && canReplay)
                    Item("重放完整请求副本", Glyph.Repeat2) { replay = true }
                if (live && editable) Item("创建拦截规则", Glyph.ShieldBan) {
                    val draft = x.draft("block", app.number(x))
                    if (draft.str("App").isBlank()) draft.put("UnknownApp", true)
                    create(draft.put("CaptureSession", app.session))
                }
                if (http && editable) {
                    Item("请求断点", Glyph.ArrowUp) { addBreakpoint("request") }
                    Item("响应断点", Glyph.ArrowDown) { addBreakpoint("response") }
                }
                if (x.str("Parent") != "")
                    Item("重放对比", Glyph.Compare) { compare = true }
                if (x.modified())
                    Item("处理结果", Glyph.CheckCheck) { result = true }
            }
        },
        footer = {
            if (!http) {
                val label = if (connection) "返回详情" else "返回列表"
                if (x.canSuggestCertificate()) Footer("HTTPS 解析", label, ::leave, click = openCertificate)
                else Footer(label, click = ::leave)
            } else {
                if (!editable) Label(
                    when {
                        app.practice != null -> "临时练习记录，退出练习后不保留标记和备注"
                        imported -> "导入记录只读，不支持重放或断点"
                        offline -> "导入记录只读，仅可处理副本"
                        socket -> "消息连接只读，不支持重放或断点"
                        canReplay -> "原连接只读，可独立重放完整请求副本"
                        else -> "原连接只读，不支持重放或断点"
                    },
                    Modifier.fillMaxWidth().gutter().padding(vertical = 5.dp), 12, Muted, align = TextAlign.Center,
                )
                Dock {
                    DockAction("对比", Glyph.Columns2, Modifier.weight(1f)) { openComparison(x, null) }
                    if (editable) {
                        DockAction("断点", Glyph.CirclePause, Modifier.weight(1f)) { sheet = DetailSheet.BREAKPOINT }
                        DockAction("改包", Glyph.SquarePen, Modifier.weight(1f), enabled = request.str("URL").isNotBlank()) {
                            editScript(ScriptAction.QUICK)
                        }
                    } else DockAction("编解码", Glyph.Binary, Modifier.weight(1f)) {
                        val source = if (tab == 1) shownRequest else shownResponse ?: shownRequest
                        decode(source?.body()?.takeIf { it.isNotEmpty() } ?: x.str("Path").toByteArray())
                    }
                    if (canReplay && !offline)
                        Act("独立重放", Modifier.weight(1.55f), icon = Glyph.Repeat2, height = 42, size = 14) { replay = true }
                    else Act("导出", Modifier.weight(1.15f), icon = Glyph.Share, height = 42, size = 14) { sheet = DetailSheet.EXPORT }
                }
            }
        },
    ) {
        key(tab, connection) {
            Scroll {
                if (http) {
                    RecordHeader(x, allowRepeater = app.practice == null) { openRepeater(x, null) }
                    Tabs(tabs, tab) { selectedTab.intValue = it }
                } else RequestTitle(app, x)
                if (!http || tab == 0) {
                    ContentLink(app, x) { payload = true }
                    PacketLink(app, x) { packetTerm = it }
                }
                if (x.has("Simulation")) Note("弱网模拟 · " + x.simulationLabel(), true)
                RecordFindings(x) { evidenceTab ->
                    selectedTab.intValue = evidenceTab
                    showSent = false
                    showDelivered = false
                }
                if (inspectors.isNotEmpty())
                    InfoRow("插件分析", inspectors.singleOrNull()?.title ?: "${inspectors.size} 项", icon = Glyph.Package) {
                        pluginView = true
                    }
                if (x.annotated()) AnnotationSummary(x) { sheet = DetailSheet.ANNOTATION }
                if (!http) {
                    DividerLine(false)
                    Connection(app, x, create, hit?.messageIndex ?: messageIndex, decode, openMessage)
                } else {
                    if (tab == 0 && har) Note(x.str("Note"))
                    else if (tab == 0 && observed) Note("旁路只读，无法暂停或修改原始请求。")
                    if (tab == 1 && sent != null || tab == 2 && delivered != null && response != null) {
                        Gap(10)
                        Box(Modifier.gutter()) {
                            if (tab == 1)
                                Segments(listOf("原始请求", "实际发送"), if (showSent) 1 else 0, 40) { showSent = it == 1 }
                            else
                                Segments(listOf("上游响应", "实际交付"), if (showDelivered) 1 else 0, 40) { showDelivered = it == 1 }
                        }
                        if (tab == 1 && showSent && !imported) Note("当前显示发送版本。独立重放从原始请求开始。")
                    }
                    when {
                        tab == 0 -> {
                            Overview(app, x, create) { connection = true }
                            related()
                            InfoRow("标记与备注", if (x.annotated()) "已标记" else "", icon = Glyph.Bookmark) { sheet = DetailSheet.ANNOTATION }
                        }
                        tab == tabs.lastIndex -> RequestTiming(x)
                        socket && tab == 3 -> StreamMessages(x, hit?.messageIndex ?: messageIndex, decode, openMessage)
                        message == null || display == null ->
                            Empty(Glyph.Info, x.str("State"), x.str("Note").ifBlank { "尚未取得响应。" })
                        tab == 2 && response == null && delivered != null -> {
                            Note(
                                if (x.str("State") == "发送失败") "未取得上游响应。以下为本地交付给客户端的响应。"
                                else "请求未发往服务端，无上游响应。以下为本地交付给客户端的响应。",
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
                                    "上游已返回 ${statusText(response.optInt("Code"))}，因「${x.str("State")}」实际向客户端本地返回了 ${statusText(delivered.optInt("Code"))}。",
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
                            Note("本地应答不提供独立重放，以免误发到上游。")
                        else Note(when (x.str("ReplayUnavailable")) {
                            "closed_history" -> "请先将记录载入工作区，再检查能否重放。"
                            "in_progress" -> "交换仍在进行，结束后可重新核对重放条件。"
                            "protocol_upgrade" -> "升级协议的请求无法重放。"
                            "incomplete_request" -> "请求正文不完整或超过 64 KiB，无法重放。"
                            else -> "缺少可复用的完整请求，无法重放。"
                        }, true)
                    }
                    if (x.str("Source") == "离线明文") Note(x.str("Note"))
                    if (x.str("Parent") != "" && parent == null) Note("本次会话中找不到原记录。", true)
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
            InfoRow("原会话命中规则", h.str("Name"))
            return@forEach
        }
        val rule = app.allRules.find { it.str("ID") == h.str("ID") }
        InfoRow(
            "命中规则",
            h.str("Name"),
            click =
                if (rule == null) null
                else {
                    { create(rule) }
                },
        )
        if (rule == null) Note("该规则已失效或已删除")
        else if (rule.optBoolean("Enabled"))
            Link("停用规则", Danger) { app.update(rule.copy().put("Enabled", false)) }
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
    Section(if (encrypted) "加密连接" else "连接信息") {
        if (encrypted) IconLine(Glyph.LockKeyhole, Body, 20)
    }
    if (encrypted) Note("未取得明文请求路径、请求头和正文，无法独立重放。传输时的加密数据仍是密文。")
    if (x.str("Note") != "") Note(x.str("Note"))
    if (x.has("OriginalSource")) InfoRow("原始来源", x.str("OriginalSource").sourceLabel())
    InfoRow("归属应用", appName(x.str("App").ifBlank { "归属未知" }))
    InfoRow("协议", x.str("Protocol"), true)
    ProtocolInfo(x)
    HttpsResult(x)
    if (x.str("Host") != "")
        InfoRow(
            "域名依据",
            when (x.str("Protocol")) {
                "TLS" -> "TLS SNI"
                "QUIC" -> "QUIC 握手中的 TLS SNI"
                "DNS", "mDNS", "LLMNR" -> "DNS 查询"
                else -> "HTTP Host"
            },
        )
    InfoRow("连接时间", stamp(x.optLong("At"), "HH:mm:ss.SSS"), true)
    InfoRow("状态", x.str("State"))
    if (x.optInt("Code") == 0 && x.deliveredCode() > 0) {
        InfoRow("上游响应", "未发送 · 无上游响应")
        InfoRow("本地交付", statusText(x.deliveredCode()), true)
    }
    if (x.str("Connection") != "") InfoRow("连接 ID", x.str("Connection"), true)
    if (x.optLong("Size") > 0)
        InfoRow(
            if (x.has("DNS") && !x.http()) "查询大小"
            else if (x.str("Transport") == "UDP" || x.str("Protocol") == "QUIC") "首个数据报"
            else if (x.str("Protocol").startsWith("UDP") || x.str("Protocol") == "DNS") "数据报大小"
            else "已接收",
            bytes(x.optLong("Size")),
            true,
        )
    HitInfo(app, x, create)
    if (x.canSuggestCertificate())
        Note("应用信任抓包证书后，重新开始抓包可解析受支持的新 HTTPS 连接。HTTP/3 还需要当前抓包方式支持 UDP 转发。")
    if (stream && messageIndex == 0) StreamMessages(x, 0, decode, openMessage)
}

@Composable
private fun Overview(app: CapApp, x: Json, create: (Json) -> Unit, connection: () -> Unit) {
    Gap(8)
    val id = x.str("App")
    HLine(Modifier.gutter().heightIn(min = 88.dp), 14) {
        if (id.isNotEmpty() && !id.startsWith("UID ")) {
            AppIdentity(id)
            if (x.str("Source") == JSON_SOURCE) Label("导入记录", size = 13, color = Muted)
            else if (x.optBoolean("ReadOnly")) Label("旁路只读", size = 13, color = Muted)
            else {
                IconLine(Glyph.CircleCheck, Green, 16)
                Label("已确认", size = 13, color = Muted)
            }
        } else Label(id.ifEmpty { "归属未知" }, color = Muted)
    }
    DividerLine()
    if (x.has("OriginalSource")) InfoRow("原始来源", x.str("OriginalSource").sourceLabel())
    if (x.str("Connection") != "")
        InfoRow(
            "连接",
            x.str("Connection").take(6) + "  ·  " + x.endpoint(),
            true,
            click = connection,
        )
    InfoRow("协议", x.str("Protocol"), true)
    ProtocolInfo(x)
    HttpsResult(x)
    InfoRow(
        if (x.str("Source") == "离线明文") "导入时间" else "开始时间",
        stamp(x.optLong("At"), "HH:mm:ss.SSS"),
        true,
    )
    val code = x.optInt("Code")
    val deliveredCode = x.deliveredCode()
    when {
        code > 0 && deliveredCode > 0 -> {
            InfoRow("上游响应", statusText(code), true)
            InfoRow(if (x.modified()) "修改后交付" else "本地交付", statusText(deliveredCode), true)
        }
        code == 0 && deliveredCode > 0 -> {
            InfoRow("上游响应", if (x.str("State") == "发送失败") "未取得上游响应" else "未发送 · 无上游响应")
            InfoRow("本地交付", "${statusText(deliveredCode)} · ${x.str("State")}", true)
        }
        else -> InfoRow("响应状态", x.status(), true)
    }
    if (x.hasTiming()) InfoRow("总耗时", "${x.optLong("Duration")} ms", true)
    if (code > 0) InfoRow("响应大小", bytes(x.optLong("Size")), true)
    listOf("RequestAction" to "请求", "ResponseAction" to "响应").forEach { (k, label) ->
        if (x.str(k) != "") InfoRow(label, x.str(k))
    }
    ScriptRuns(x)
    HitInfo(app, x, create)
    if (x.str("Note") != "" && x.str("Source") !in listOf("离线明文", HAR_SOURCE)) Note(x.str("Note"))
    if (!x.optBoolean("ReadOnly") && x.str("Source") !in listOf("离线明文", HAR_SOURCE) &&
        x.optInt("Code") != 101 && app.methodSetup.capabilities.controlsTraffic)
        Note("设置断点将作用于后续新请求。")
}

@Composable
private fun RequestTiming(x: Json) {
    val total = x.optLong("Duration").coerceAtLeast(0)
    val prep = x.optLong("PreparationMs").coerceIn(0, total)
    val upstream = x.optLong("UpstreamMs").coerceIn(0, total - prep)
    val wait = x.optLong("WaitMs").coerceAtLeast(0)
    val available = x.hasTiming() && !x.ticket() &&
        !(x.optBoolean("ReadOnly") && x.str("Source") != JSON_SOURCE && x.optInt("Code") == 0)
    Section("总耗时", if (available) "$total ms" else "—")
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
                Label(listOf("准备请求", "等待上游", "传输正文")[index], Modifier.weight(1f), 14, Body)
                Label("$time ms", size = 14, mono = true)
            }
        }
    } else Notice(if (available) "这条记录没有分阶段计时数据。" else "这条记录没有可用的耗时数据。")
    if (wait > 0) InfoRow("断点等待（不计入总耗时）", "$wait ms", true)
    Gap(10)
    DividerLine()
    InfoRow(if (x.str("Source") == "离线明文") "导入时间" else "开始时间", stamp(x.optLong("At"), "HH:mm:ss.SSS"), true)
    InfoRow("服务端地址", x.endpoint(), true)
    InfoRow("协议", x.str("Protocol"), true)
    if (x.has("Simulation")) Note("弱网模拟请求不计入耗时排行和分位数。")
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
    PreviewPage(app, "处理结果", back, footer = { Footer("返回列表", "记录详情", detail, click = back) }) {
        Scroll {
            RequestTitle(app, x)
            DividerLine(false)
            Section(
                when {
                    x.str("State") != "已修改" -> x.str("State")
                    delivered != null -> "修改版已交付"
                    else -> "修改版已发送"
                }
            ) {
                if (x.str("State") == "已修改") IconLine(Glyph.CircleCheck, Green, 19)
            }
            DividerLine()
            Metrics(
                "状态码" to (delivered ?: x).status(),
                "传输耗时" to "${x.optLong("Duration")} ms",
                "断点等待" to "${x.optLong("WaitMs")} ms",
            )
            DividerLine(false)
            ScriptRuns(x)
            val messages = buildList {
                if (sent != null) {
                    x.optJSONObject("Request")?.let { add("原始请求" to it) }
                    add("修改后的请求" to sent)
                }
                if (delivered != null) {
                    x.optJSONObject("Response")?.let { add("服务端原始响应" to it) }
                    add((if (x.modified()) "修改后的响应" else "本地交付响应") to delivered)
                }
            }
            messages.forEach { (title, m) ->
                Gap(10)
                Section(title, bytes(m.optLong("Size")))
                if (m.str("URL") != "")
                    Label(m.str("Method") + " " + m.str("URL"), Modifier.gutter(), mono = true)
                m.optJSONObject("Headers")?.let { MessageFields("头部字段", it, false) }
                m.optJSONObject("Trailers")?.let { MessageFields("尾部字段", it, false) }
                val display = rememberBodyDisplay(m)
                val preview = display.preview
                when {
                    display.raw.isEmpty() -> BodyText(if (m.optBoolean("Partial")) "正文已省略或未采集" else "正文为空  ·  0 B")
                    preview == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    preview.image != null -> ImagePreview(preview.image, Modifier.height(220.dp))
                    preview.formatted != null -> BodyText(preview.formatted)
                    else -> {
                        if (preview.imageIssue.isNotEmpty()) Note(preview.imageIssue, true)
                        val hex = preview.displayText(display.raw, BodyMode.HEX)
                        if (hex == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else BodyText(hex, hex = true)
                    }
                }
            }
            Note("修改仅作用于这次交换。")
        }
    }
}

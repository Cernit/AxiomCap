package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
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
                else tab.issue = "请求已变化，请重新确认。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tab.issue = mutationMessage(e.message ?: "无法预览请求")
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
        TinyButton(Glyph.ArrowLeft, "上一次发送", box = 40, enabled = tab.position > 0) {
            focus.clearFocus()
            tab.show(tab.position - 1)
        }
        DockAction(if (tab.runs.isEmpty()) "发送历史" else "${tab.position + 1} / ${tab.runs.size}",
            Glyph.History, Modifier.weight(1f)) {
            focus.clearFocus()
            history()
        }
        TinyButton(Glyph.ArrowRight, "下一次发送", box = 40, enabled = tab.position in 0 until tab.runs.lastIndex) {
            focus.clearFocus()
            tab.show(tab.position + 1)
        }
        Spacer(Modifier.width(4.dp))
        if (!tab.editable && (tab.archiveOnly || result?.archiveOnly == true)) {
            Act("查看存档", Modifier.weight(1.4f), Style.Alt, enabled = result != null, height = 43, size = 14) {
                result?.let { row ->
                    if (row.archiveOnly) showArchive(row)
                    else app.previewInOrder(PreviewRef(row.str("ID")), emptyList())
                }
            }
        } else if (!tab.editable) {
            val source = tab.source?.id
            val id = tab.result
            Act(if (tab.timelineOnly) "对比最近一次" else "对比原记录", Modifier.weight(1.4f), Style.Alt, height = 43, size = 14,
                enabled = source != null && id != null && id != source && result != null) {
                if (source != null && id != null) compare(source, id)
            }
        } else if (tab.sending) {
            Act(if (tab.canceling) "正在停止" else "停止等待", Modifier.weight(1.4f), Style.DangerAlt,
                enabled = tab.operation.isNotBlank() && !tab.canceling, height = 43, size = 14) { state.cancel(tab) }
        } else {
            Act(if (preparing) "核对中" else "发送", Modifier.weight(1.4f), enabled = !preparing,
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
        val response = if (tab.showingSource) "原始响应" else "响应"
        val label = result?.clientCode()?.takeIf { it > 0 }?.let { "$response  $it" }
            ?: if (tab.sending) "响应 · 等待中" else response
        Tabs(listOf("请求", label), if (tab.response) 1 else 0) {
            focus.clearFocus()
            tab.response = it == 1
        }
    }
    if (preparing || tab.sending) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent)
    Row(Modifier.fillMaxWidth().weight(1f)) {
        if (split || !tab.response) {
            Box(Modifier.weight(1f)) {
                if (tab.editable) RequestPane(tab)
                else key(tab.displayId, result == null) { ResponsePane(app, tab, result, compare, showArchive, requestOnly = true) }
            }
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
        RequestPart.RAW -> "编辑请求原文"
        RequestPart.HEADERS -> "编辑请求头"
        else -> "编辑正文"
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
        headerAction = { Link("完成", Active) { full = false } }) {
        editor(Modifier.fillMaxWidth().weight(1f).padding(vertical = 8.dp))
        if (tab.issue.isNotEmpty()) Note(tab.issue, true)
    }
    Scroll {
        Gap(12)
        if (raw == null) {
            HLine(Modifier.gutter(), 7) {
                Entry(request.method, Modifier.width(85.dp), "方法",
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false)) {
                    tab.edit(request.copy(method = it.trim().uppercase()))
                }
                Entry(request.url, Modifier.weight(1f), "目标地址与参数", multi = true, minRows = 1,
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
                    Section("查询参数", "${query.parameterCount()} 项")
                    ParameterEditor(query, false) { tab.edit(request.copy(url = request.url.withQuery(it))) }
                    if (media.equals(FORM_TYPE, true) && request.body != null &&
                        headers.none { it.substringBefore(':').trim().equals("Content-Encoding", true) }) {
                        DividerLine()
                        Section("表单参数", "${request.body.parameterCount()} 项")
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
                            TinyButton(Glyph.Maximize2, "全屏编辑", box = 40, size = 18) { full = true }
                        }
                        Gap(8)
                    } else {
                        val isJson = code != null && tab.part == RequestPart.BODY && media.contains("json", true)
                        Section(if (tab.part == RequestPart.HEADERS) "请求头" else "请求正文",
                            if (tab.part == RequestPart.HEADERS) "${headers.size} 项"
                            else if (code != null) bytes(code.toByteArray().size.toLong()) else "二进制") {
                            if (isJson) {
                                val valid = remember(code) { validJson(code.orEmpty()) }
                                Tag(if (valid) "JSON 有效" else "JSON 无效", if (valid) Tone.GREEN else Tone.RED)
                            }
                            if (code != null) TinyButton(Glyph.Maximize2, "全屏编辑", box = 40, size = 18) { full = true }
                        }
                    }
                    if (code == null) Notice("将保留原始二进制正文，仍可编辑参数和请求头。")
                    else editor(Modifier.heightIn(min = 180.dp, max = 420.dp))
                    if (raw != null) Note("以路径开头时，协议和 Host 决定目标。正文的长度由引擎计算。")
                    else if (tab.part == RequestPart.HEADERS) Note("每行一个请求头，可重复。Host 与长度由引擎计算。")
                }
            }
        }
        if (tab.source == null)
            Note("填写本机开发接口的完整 HTTP(S) 地址，或切换到「原文」粘贴请求。")
        val source = tab.source
        if (source != null) {
            DividerLine()
            Label("源记录 #${source.id.take(5)}  ·  ${tab.version}", Modifier.gutter().padding(top = 12.dp),
                size = 12, color = Muted, mono = true)
        }
    }
}

@Composable
private fun ResponsePane(
    app: CapApp, tab: RepeaterTab, row: Json?, compare: (String, String) -> Unit,
    showArchive: (Json) -> Unit, requestOnly: Boolean = false,
) {
    val id = tab.displayId
    var detail by remember { mutableStateOf<Json?>(null) }
    var error by remember { mutableStateOf("") }
    var restore by remember { mutableStateOf(false) }
    var showRequest by remember { mutableStateOf(requestOnly) }
    var actual by remember(showRequest) { mutableStateOf(false) }
    var read by remember { mutableIntStateOf(-1) }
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
                (x.str("Parent") == tab.source?.id || tab.source?.id == id ||
                    !tab.editable && id in tab.runs)) { "此记录与当前标签不匹配。" }
            detail = x
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "无法读取响应"
        }
    }
    val x = detail
    val message = x?.viewedMessage(response = !showRequest, actual = actual)
    val decode: (ByteArray) -> Unit = { decoded = it }
    when {
        decoded != null -> DecoderPage(decoded) { decoded = null }
        inspect && x != null -> InspectorPage(x.viewedMessage(false, actual) ?: x.getJSONObject("Request"),
            x.viewedMessage(true, actual), decode, if (showRequest) 0 else 2) { inspect = false }
        read >= 0 && message != null -> BodyReader(if (showRequest) "请求正文" else "响应正文",
            message, read, "", false, decode) { read = -1 }
        id == null && tab.sending -> Note("正在发送…")
        id == null -> Scroll { Empty(Glyph.Send, "尚未发送", "确认发送后，响应会显示在这里。") }
        row == null && app.repeater.archive.loading -> Note("正在读取存档…")
        row == null && !tab.sending -> Note("这次发送的记录已移出内存。请先核对结果，避免重复发送。", true)
        error.isNotEmpty() -> Note(error, true)
        x == null || row == null -> Note(if (tab.canceling) "正在停止等待，服务端可能已收到请求。" else "正在等待响应…")
        else -> {
            val sent = x.getJSONObject("Request")
            fun load() {
                tab.restore(sent.repeaterRequest())
                restore = false
            }
            if (restore) Confirm("载入这次请求？", "未发送的修改会被替换，载入后不会自动发送。",
                "载入", { restore = false }) { load() }
            Scroll {
                HLine(Modifier.gutter().padding(top = 6.dp), 6) {
                    Tag(when {
                        tab.timelineOnly -> "第 ${tab.position + 1} 次"
                        tab.showingSource || !tab.editable && tab.position == 0 -> "原始"
                        !tab.editable -> "记录 ${tab.position + 1}"
                        else -> "第 ${tab.position + 1} 次"
                    })
                    Label(sent.str("Method"), color = sent.methodColor(), mono = true, size = 13)
                    Endpoint(x.str("Path"), Modifier.weight(1f), 13, 2)
                    if (tab.editable && !row.archiveOnly) Link("载入请求", Active) { if (tab.hasUnsentEdits) restore = true else load() }
                    else Label(if (showRequest) "请求" else "响应", color = Muted, size = 13)
                }
                Label(x.str("Origin") + "  ·  " + stamp(x.optLong("At"), "HH:mm:ss.SSS"),
                    Modifier.gutter(), size = 12, color = Muted, lines = 2, mono = true)
                when {
                    tab.timelineOnly -> Note("只读 · ${tab.readOnlyReason}仅显示本标签的发送记录。")
                    !tab.editable && showRequest -> Note("只读 · ${tab.readOnlyReason}")
                    row.archiveOnly -> Note("只读 · 这次发送仅保留在会话存档中。")
                }
                if (tab.editable && (tab.modifiedSinceSend || tab.position != tab.runs.lastIndex))
                    Note("当前显示第 ${tab.position + 1} 次发送的结果，编辑区保留自己的修改。")
                if (tab.editable) HLine(Modifier.fillMaxWidth().padding(horizontal = 9.dp), 0) {
                    val title = when {
                        showRequest -> "查看响应"
                        tab.showingSource -> "原始请求"
                        else -> "已发请求"
                    }
                    DockAction(title, Glyph.FileText, Modifier.weight(1f)) {
                        read = -1
                        showRequest = !showRequest
                    }
                    val source = tab.source?.id
                    val previous = tab.runs.getOrNull(tab.position - 1)
                    if (!row.archiveOnly && source != null && source != id)
                        DockAction("对比原记录", Glyph.Columns2, Modifier.weight(1f)) { compare(source, id) }
                    if (!row.archiveOnly && previous != null && previous != source &&
                        app.rows.any { it.str("ID") == previous && it.str("Session") == tab.source?.session })
                        DockAction("对比上次", Glyph.Compare, Modifier.weight(1f)) { compare(previous, id) }
                }
                DividerLine(false)
                if ((showRequest && !x.isNull("Sent")) ||
                    (!showRequest && !x.isNull("Response") && !x.isNull("Delivered"))) {
                    Box(Modifier.gutter().padding(top = 10.dp)) {
                        Segments(if (showRequest) listOf("原始请求", "实际发送") else listOf("上游响应", "实际交付"),
                            if (actual) 1 else 0, 40) { actual = it == 1 }
                    }
                }
                if (x.str("State") == "重放失败") {
                    Notice(x.str("Note").ifBlank { "未收到完整响应" } + "。请求可能已到达服务端，请先核对结果。", Tone.GOLD,
                        Glyph.TriangleAlert)
                }
                if (message != null) key(message) {
                    val display = rememberBodyDisplay(message)
                    MessageContent(x, message, !showRequest, null, { inspect = true }, decode,
                        local = !showRequest && x.isNull("Response"), display = display) { read = it }
                } else Note("未取得响应。")
                InfoRow("打开记录详情", app.number(x), icon = Glyph.FileCode2) {
                    if (row.archiveOnly) showArchive(row)
                    else app.previewInOrder(PreviewRef(id, initialTab = if (showRequest) 1 else 2), emptyList())
                }
            }
        }
    }
}

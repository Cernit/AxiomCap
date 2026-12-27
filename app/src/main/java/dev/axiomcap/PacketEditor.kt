package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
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
    close: () -> Unit,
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
        id == null -> "选择试跑报文"
        id.isEmpty() -> "内置样本  /v2/items"
        row == null -> "记录已移出内存"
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
                editor.error = "正文超过 64 KiB，保留上一次输入"
                false
            }
        }) { update(edits.copy(body = it.takeUnless { text -> text == original })) }
    }
    if (full && body != null) {
        fun finish() {
            focus.clearFocus()
            full = false
        }
        Page("编辑正文", ::finish, action = { Link("完成", click = ::finish) }) {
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
        "discard" -> Confirm("放弃修改？", "离开后将丢失未保存的改动。", "放弃修改", { confirm = "" }, accept = cancel)
        "sample" -> Confirm("切换报文？", "选用其他报文会重置修改和匹配范围。", "选择报文", { confirm = "" }) {
            choosing = true
        }
        "delete" -> Confirm("删除改包？", "将停用并删除「${initial.name}」，已保存的抓包记录保持不变。", "删除", { confirm = "" }) {
            editor.delete(close)
        }
    }
    if (saving) Sheet("保存快速改包", { if (!editor.busy) saving = false }, footer = {
        if (editor.error.isNotEmpty()) Note(editor.error, true)
        Footer("确认保存", enabled = !editor.busy && !app.busy, click = ::save)
    }) {
        Label(plugin.summary, Modifier.gutter(), color = Active, bold = true)
        Gap(12)
        Entry(script.name, Modifier.fillMaxWidth().gutter(), "改包名称（可选）", mono = false) {
            edit(script.copy(name = it))
        }
        ScriptScope(script, ::edit)
        Note("修改的整段正文和头部值会保存在本机，并用于后续匹配的报文。")
        if (initial.enabled) Note("修改后保存会停用改包，需重新启用。", true)
    }
    source?.let { code ->
        Sheet("生成的 JavaScript", { source = null }) {
            Section(if (response) "响应交付前" else "请求发送前") { CopyTextButton("复制脚本", code) }
            CodeBox(code, javascript = true)
        }
    }
    val keyboard = WindowInsets.isImeVisible
    Page("快速改包", ::back, action = {
        if (edits.changed) Link("查看脚本") { editor.operate {
            source = withContext(Dispatchers.Default) { edits.compile(stage).source }
        } }
        if (!creating) Link("删除", Danger) { confirm = "delete" }
    }, footer = {
        if (editor.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (editor.error.isNotEmpty() && !saving) Note(editor.error, true)
        if (plugin.changed && !keyboard) Label(plugin.summary, Modifier.gutter().padding(vertical = 6.dp), 13, Active)
        FooterRow {
            Act("离线试跑", Modifier.weight(1f), Style.Alt, !editor.busy && edits.changed && message != null,
                size = 15, click = ::preview)
            Act("保存改包", Modifier.weight(1f), enabled = !editor.busy && plugin.changed, size = 15) {
                focus.clearFocus()
                editor.error = ""
                saving = true
            }
        }
    }) {
        if (!keyboard) InfoRow("原始报文", sampleName, mono = true) {
            if (!editor.busy) {
                focus.clearFocus()
                if (creating && plugin.changed) confirm = "sample" else choosing = true
            }
        }
        Tabs(listOf("请求", "响应"), if (response) 1 else 0) {
            if (!editor.busy) {
                focus.clearFocus()
                response = it == 1
                editor.error = ""
            }
        }
        when {
            missing -> Note("记录已移出内存，请重新选择报文。", true)
            id != null && sample == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            sample?.isFailure == true -> Note(sample?.exceptionOrNull()?.message ?: "无法读取报文", true)
            id != null && message == null -> Note("此阶段没有完整报文，或正文超过 64 KiB。")
            id == null -> Note("仅显示已保存的修改。点「原始报文」选择样本即可预览和试跑。")
        }
        if (message != null || edits.changed) key(id, stage) {
            PacketFields(
                message, edits, if (response) responseScroll else requestScroll,
                { editor.error = it }, ::update,
            ) {
                if (body != null || message != null) {
                    Section("正文", if (edits.body != null) "已修改" else "") {
                        if (edits.body != null) Link("还原") { update(edits.copy(body = null)) }
                        if (body != null) TinyButton(Glyph.Maximize2, "全屏编辑正文", Body, 42, 18) {
                            focus.clearFocus()
                            full = true
                        }
                    }
                    if (body == null) Note("此正文不可编辑，仍可修改上方头部。")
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
    LazyColumn(Modifier.fillMaxSize(), state = scroll, contentPadding = PaddingValues(bottom = 16.dp)) {
        if (message != null) item {
            val status = message.optInt("status")
            Label(
                if (status != 0) statusText(status) else message.str("method") + "  " + message.str("url"),
                Modifier.gutter().padding(top = 12.dp), color = Blue, mono = true, lines = 3,
            )
        }
        item {
            Section("头部", "${lines.size} 条")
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
                Entry(value ?: before.orEmpty(), Modifier.weight(1f), "空值", description = "头部 $label") {
                    when {
                        '\r' in it || '\n' in it -> report("头部值不能包含换行")
                        it.toByteArray().size > 32 * 1024 -> report("头部值超过 32 KiB")
                        else -> update(edits.editHeader(line, it.takeUnless { text -> text == before }))
                    }
                }
                if (value != null) TinyButton(Glyph.RotateCcw, "还原 $label", Active, 40, 18) {
                    update(edits.editHeader(line, null))
                }
            }
        }
        item { body() }
        item { Note("只替换修改过的头部。敏感头和传输相关字段由引擎保留。") }
    }
}

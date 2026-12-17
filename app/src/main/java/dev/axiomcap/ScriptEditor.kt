package dev.axiomcap

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.*

private const val SOURCE_LIMIT = 32 * 1024
private val scriptSaver = Saver<UserScript, String>(
    save = { it.toJson().toString() },
    restore = { UserScript.from(Json(it)) },
)
private val scriptNames = setOf("request", "response", "context", "console", "JSON")

// Simple token coloring, independent of evaluation. Limit the number of
// spans on a pasted/minified script so the editor remains responsive.
private val jsToken = Regex(
    """//[^\n]*|/\*[\s\S]*?(?:\*/|$)|"(?:\\.|[^"\\\n])*+"?|'(?:\\.|[^'\\\n])*+'?""" +
        """|\b(?:const|let|var|if|else|function|return|for|while|of|in|try|catch|throw|new|delete|true|false|null|undefined|request|response|context|console|JSON|\d+)\b"""
)

internal fun highlightScript(text: String) = buildAnnotatedString {
    append(text)
    jsToken.findAll(text).take(1000).forEach { token ->
        val color = when {
            token.value.startsWith("/") -> Muted
            token.value.first() in "\"'" -> Green
            token.value in scriptNames -> Blue
            else -> Active
        }
        addStyle(SpanStyle(color = color), token.range.first, token.range.last + 1)
    }
}

@Composable
internal fun ScriptEditor(app: CapApp, initial: UserScript, recordId: String, close: () -> Unit) {
    // Only retain the source, filters and record reference across recreation.
    // Never put captured payloads, logs or runtime errors into saved state.
    var script by rememberSaveable(stateSaver = scriptSaver) { mutableStateOf(initial) }
    var sampleId by rememberSaveable { mutableStateOf(recordId) }
    var result by remember { mutableStateOf<Json?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var choosing by remember { mutableStateOf(false) }
    var help by remember { mutableStateOf(false) }
    var full by rememberSaveable { mutableStateOf(false) }
    var confirm by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val size = remember(script.source) { script.source.toByteArray().size }
    val sample = if (sampleId.isEmpty()) null else app.rows.firstOrNull { it.str("ID") == sampleId }
    val sampleName = when {
        sampleId.isEmpty() -> "内置样本  /v2/items"
        sample == null -> "记录已移出内存"
        else -> app.number(sample) + "  " + sample.title()
    }
    val creating = initial.id.isEmpty()

    fun edit(next: UserScript) {
        if (busy || next == script) return
        error = when {
            next.name.length > maxOf(50, script.name.length) -> "脚本名称最多 50 个字符"
            next.method.length > maxOf(32, script.method.length) -> "HTTP 方法最多 32 个字符"
            next.host.length > maxOf(255, script.host.length) -> "主机名或 IP 最多 255 个字符"
            next.appId.length > maxOf(255, script.appId.length) -> "应用包名最多 255 个字符"
            next.path.length > maxOf(2048, script.path.length) -> "匹配路径最多 2048 个字符"
            else -> ""
        }
        if (error.isEmpty()) script = next
    }
    fun acceptSource(text: String): Boolean {
        if (busy) return false
        if (text.toByteArray().size <= SOURCE_LIMIT) return true
        error = "脚本超过 32 KiB，保留上一次输入"
        return false
    }
    fun back() {
        if (script == initial) close() else confirm = "discard"
    }
    fun operate(job: suspend () -> Unit) {
        if (busy) return
        focus.clearFocus()
        error = ""
        busy = true
        scope.launch {
            try {
                job()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "未能处理脚本"
            } finally {
                busy = false
            }
        }
    }
    fun preview() = operate {
        val draft = script.normalized()
        val id = sampleId
        val output = withContext(Dispatchers.Default) {
            Bridge.invoke("testScript", "Script" to draft.toJson(), "ID" to id)
        }
        if (id == sampleId) result = output
    }
    fun save() = operate {
        val next = script.normalized().copy(
            id = initial.id.ifEmpty { UUID.randomUUID().toString() },
            enabled = initial.enabled && script == initial,
        )
        withContext(Dispatchers.Default) { Bridge.invoke("checkScript", "Script" to next.toJson()) }
        val entries = app.scripts
        app.updateScripts(if (creating) entries + next else entries.map { if (it.id == next.id) next else it })
        close()
        app.message = if (next.enabled) "已保存" else "已保存脚本，开启开关后才会自动执行"
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) operate {
            val (source, name) = withContext(Dispatchers.IO) {
                val resolver = app.contentResolver
                val source = checkNotNull(resolver.openInputStream(uri)).use {
                    it.readBytesLimited(SOURCE_LIMIT).text()?.removePrefix("\uFEFF")
                        ?: error("请选择 UTF-8 文本脚本")
                }
                val name = runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                }.getOrNull()
                source to name.orEmpty().lineSequence().first().take(50)
            }
            script = script.copy(source = source, name = script.name.ifBlank { name })
        }
    }

    if (help) ScriptHelp { help = false }
    if (choosing) ScriptSamples(app, { choosing = false }) {
        sampleId = it
        error = ""
        choosing = false
    }
    when (confirm) {
        "delete" -> Confirm("删除脚本？", "将停用并删除「${initial.name}」，已保存的抓包记录保持不变。", "删除", { confirm = "" }) {
            operate {
                app.updateScripts(app.scripts.filterNot { it.id == initial.id })
                close()
            }
        }
        "discard" -> Confirm("放弃修改？", "离开后将丢失未保存的代码和匹配条件。", "放弃修改", { confirm = "" }, accept = close)
        "load" -> Confirm("从文件替换代码？", "用所选文件替换编辑器中的代码，已有名称和匹配条件保持不变。", "选择文件", { confirm = "" }) {
            picker.launch(arrayOf("*/*"))
        }
    }
    // Captured content lives only in this editor. Discard the preview if its
    // source row is evicted or deleted, including while the script is running.
    val output = result
    if (output != null && sampleId.isNotEmpty() && sample == null) {
        LaunchedEffect(output) {
            result = null
            error = "记录已移出内存，请重新选择试跑数据"
        }
    }
    val ready = !busy && size in 1..SOURCE_LIMIT && script.source.isNotBlank()
    // Keep the cursor and scroll position intact when inspecting output.
    Box(Modifier.fillMaxSize()) {
        Box(if (output == null) Modifier else Modifier.clearAndSetSemantics {}) {
            Page(
                if (full) "编辑 JavaScript" else if (creating) "新建脚本" else "编辑脚本",
                if (full) ({ full = false }) else ::back,
                action = {
                    TinyButton(Glyph.Info, "脚本说明") { help = true }
                    if (full) Link("完成") { full = false }
                    else if (!creating) Link("删除", Danger) { confirm = "delete" }
                },
                footer = {
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (error.isNotEmpty()) Note(error, true)
                    FooterRow {
                        Act("离线试跑", Modifier.weight(1f), Style.Alt, ready, icon = Glyph.Code, size = 15, click = ::preview)
                        Act("保存脚本", Modifier.weight(1f), enabled = ready && !app.busy, size = 15, click = ::save)
                    }
                },
            ) {
                val formScroll = rememberScrollState()
                val form = if (full) Modifier else Modifier.verticalScroll(formScroll)
                Column(Modifier.fillMaxSize().then(form).padding(bottom = if (full) 8.dp else 16.dp)) {
                    if (!full) {
                        Gap(8)
                        Entry(script.name, Modifier.fillMaxWidth().gutter(), "脚本名称", mono = false) {
                            edit(script.copy(name = it))
                        }
                        Gap(12)
                        Box(Modifier.gutter()) {
                            Segments(listOf("请求发送前", "响应交付前"), if (script.response) 1 else 0) {
                                val source = if (script.source == scriptExample(script.response)) scriptExample(it == 1) else script.source
                                edit(script.copy(response = it == 1, source = source))
                            }
                        }
                    }
                    HLine(Modifier.fillMaxWidth().padding(start = 20.dp, end = 6.dp), 0) {
                        Label(if (full) script.phase else "JavaScript", Modifier.weight(1f), 16, bold = true)
                        Link("导入") {
                            if (script.source.isBlank() || script.source == scriptExample(script.response))
                                picker.launch(arrayOf("*/*"))
                            else confirm = "load"
                        }
                        CopyTextButton("复制脚本", script.source)
                        if (!full) TinyButton(Glyph.Maximize2, "全屏编辑脚本", Body, 44, 18) { full = true }
                    }
                    CodeBox(
                        script.source,
                        if (full) Modifier.weight(1f) else Modifier.heightIn(max = 280.dp),
                        javascript = true,
                        acceptEdit = ::acceptSource,
                    ) { edit(script.copy(source = it)) }
                    Gap(8)
                    Label(
                        (if (script.response) "response 可写，request 只读" else "request 可写，response 为 null") +
                            "  ·  " + bytes(size.toLong()) + " / 32 KiB",
                        Modifier.gutter(), 12, Muted,
                    )
                    if (!full) {
                        Gap(6)
                        InfoRow("试跑数据", sampleName, icon = Glyph.Code) {
                            if (!busy) {
                                focus.clearFocus()
                                choosing = true
                            }
                        }
                        Section("匹配范围", "留空表示不限")
                        Column(Modifier.gutter(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            HLine {
                                Entry(script.method, Modifier.width(88.dp), "方法") { edit(script.copy(method = it)) }
                                Entry(script.host, Modifier.weight(1f), "主机名或 IP") { edit(script.copy(host = it)) }
                            }
                            Entry(script.path, Modifier.fillMaxWidth(), "路径，如 /v2/items", description = "匹配路径") {
                                edit(script.copy(path = it))
                            }
                            Entry(script.appId, Modifier.fillMaxWidth(), "应用包名") { edit(script.copy(appId = it)) }
                        }
                        Note("所有条件同时满足才自动执行。路径精确匹配，忽略查询参数。试跑只使用所选数据的副本。")
                        if (initial.enabled) Note("更改后保存会停用脚本，需重新启用。", true)
                    }
                }
            }
        }
        if (output != null && (sampleId.isEmpty() || sample != null))
            Surface(Modifier.fillMaxSize()) { ScriptResult(output, sampleName) { result = null } }
    }
}

@Composable
private fun ScriptSamples(app: CapApp, close: () -> Unit, select: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val records = app.rows.filter { x ->
        x.str("Method").isNotBlank() &&
            listOf("Path", "Host", "Method", "App").any { x.str(it).contains(query.trim(), true) }
    }
    Sheet("试跑数据", close, scrollable = false) {
        InfoRow("内置样本", "GET  /v2/items", mono = true) { select("") }
        Gap(10)
        Search(query, "搜索内存中的 HTTP 记录", Modifier.gutter()) { query = it }
        Gap(6)
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
            if (records.isEmpty()) item { Note("暂无匹配的 HTTP 记录，可用内置样本试跑。") }
            items(records, key = { it.str("ID") }) { x ->
                Column(
                    Modifier.fillMaxWidth().clickable { select(x.str("ID")) }.gutter().padding(vertical = 12.dp)
                ) {
                    Label("${x.str("Method")}  ${x.str("Path")}", mono = true, lines = 2)
                    Gap(4)
                    Label(app.number(x) + "  ·  " + x.title() + "  ·  " + x.status(), color = Muted, lines = 2)
                }
                DividerLine()
            }
        }
    }
}

@Composable
private fun ScriptResult(output: Json, sample: String, close: () -> Unit) {
    val changed = output.optBoolean("Changed")
    var tab by remember { mutableIntStateOf(if (changed) 1 else 0) }
    val msg = output.getJSONObject(if (tab == 0) "Before" else "After")
    val log = output.str("Log")
    Page("试跑结果", close, action = { Link("继续编辑", click = close) }) {
        Scroll {
            Section(if (changed) "有改动" else "无改动", "${output.optLong("Duration")} ms") {
                Pill("离线", color = Green)
            }
            Label(sample, Modifier.gutter(), color = Body, mono = true, lines = 2)
            if (!output.optBoolean("Matches")) Note("所选样本不符合匹配条件。试跑忽略这些条件，自动执行时会跳过。", true)
            else Note("样本符合匹配条件。没有发送请求或修改原记录。")
            if (log.isNotEmpty()) {
                Section("控制台") { CopyTextButton("复制输出", log) }
                BodyText(log)
            }
            Gap(14)
            Box(Modifier.gutter()) { Segments(listOf("原始", "试跑后"), tab) { tab = it } }
            Gap(14)
            val status = msg.optInt("status")
            if (status != 0) InfoRow("状态码", statusText(status), mono = true)
            else Label(msg.str("method") + "  " + msg.str("url"), Modifier.gutter(), mono = true)
            val headers = remember(msg) { json("Headers" to msg.getJSONObject("headers")).headers() }
            if (headers.isNotEmpty()) {
                Section("可编辑头部")
                BodyText(headers)
            }
            val body = msg.str("body")
            Section("正文") { if (body.isNotEmpty()) CopyTextButton("复制试跑正文", body) }
            when {
                msg.isNull("body") -> Note("二进制、压缩或不完整的正文只读，脚本中为 null。")
                body.isEmpty() -> Note("正文为空")
                else -> BodyText(body)
            }
        }
    }
}

@Composable
private fun ScriptHelp(close: () -> Unit) {
    Sheet("脚本说明", close) {
        Note("直接写同步 JavaScript。请求阶段可修改 request，响应阶段可修改 response 并读取原始 request。修改对象即可，无需返回。")
        Section("可用字段")
        BodyText("request.method  request.url\nresponse.status\nrequest.headers  request.body\nresponse.headers  response.body\ncontext.stage  context.app\ncontext.host  context.protocol")
        Note("头部名称用小写，值为字符串或字符串数组。用 delete 移除字段。常见敏感头和传输相关字段由引擎保留。地址只能改同站点的路径和查询参数。")
        Section("修改 JSON 响应")
        val example = """
            if (response.body) {
              const data = JSON.parse(response.body)
              if (data.items?.[1]) {
                data.items[1].stock = 9
                response.body = JSON.stringify(data)
              }
            }
        """.trimIndent()
        CodeBox(example, javascript = true)
        HLine(Modifier.gutter()) {
            Label("内置样本可用", Modifier.weight(1f), color = Muted)
            CopyTextButton("复制响应示例", example)
        }
        Note("正文为 UTF-8 文本，无法读取时为 null。修改解压后的响应将移除压缩编码。试跑会显示 console.log 和返回值，自动执行时不保留输出。")
        Note("每次执行独立，限时 150 ms，内存限额 8 MiB。没有网络或文件接口。失败时保留原报文，跳过流式或超过 64 KiB 的报文。")
    }
}

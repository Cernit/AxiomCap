package dev.axiomcap

import android.content.ClipData
import android.util.Base64
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal fun transformBytes(action: String, input: ByteArray): ByteArray {
    val response = Bridge.invoke(
        "transform",
        "Action" to action,
        "Data" to Base64.encodeToString(input, Base64.NO_WRAP),
    )
    return Base64.decode(response.str("Data"), Base64.DEFAULT)
}

private val codecs = linkedMapOf(
    "url" to "URL",
    "form" to "表单",
    "base64" to "Base64",
    "base64url" to "Base64URL",
    "hex" to "十六进制",
    "gzip" to "Gzip",
    "zlib" to "Zlib",
    "html" to "HTML 实体",
    "json" to "JSON 字符串",
)

private val formats = linkedMapOf(
    "json.pretty" to "格式化 JSON",
    "json.compact" to "紧凑 JSON",
    "sha256" to "SHA-256",
)

private data class Step(val description: String, val result: ByteArray)

private fun smartDecode(bytes: ByteArray, remaining: Int): List<Step> =
    Bridge.invoke(
        "smartDecode",
        "Data" to Base64.encodeToString(bytes, Base64.NO_WRAP),
        "MaxSteps" to remaining,
    ).getJSONArray("Steps").objects().map {
        Step(codecs.getValue(it.str("Codec")) + " 解码", Base64.decode(it.str("Data"), Base64.DEFAULT))
    }

@Composable
fun CopyTextButton(label: String, value: String?, showLabel: Boolean = false) {
    val clipboard = LocalClipboard.current
    val app = LocalContext.current.applicationContext as CapApp
    val scope = rememberCoroutineScope()
    fun copy() {
        if (value == null) return
        if (value.length > 384 * 1024) {
            app.message = "文本超过剪贴板上限，请选中片段复制"
            return
        }
        scope.launch {
            val clip = ClipData.newPlainText(label, value)
            try {
                clipboard.setClipEntry(ClipEntry(clip))
                if (showLabel && android.os.Build.VERSION.SDK_INT < 33) app.message = "已复制"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                app.message = "复制失败，请选中片段复制"
            }
        }
    }
    if (showLabel && value != null) Link(label, Active, Glyph.Copy, ::copy)
    else TinyButton(Glyph.Copy, label, Body, 44, 18, enabled = value != null, onClick = ::copy)
}

@Composable
fun DecoderPage(initial: ByteArray?, close: () -> Unit) {
    // Never save captured bytes to a Bundle. Keep binary input as bytes even
    // when the display falls back to a hexadecimal representation.
    val plugins = (LocalContext.current.applicationContext as CapApp).plugins
    val initialText = remember { initial?.takeIf { it.size <= 8192 }?.text() }
    var source by remember { mutableStateOf(initial?.takeIf { initialText == null }) }
    var input by remember { mutableStateOf(initialText.orEmpty()) }
    var steps by remember { mutableStateOf(emptyList<Step>()) }
    var tab by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(if ((initial?.size ?: 0) > 256 * 1024) "输入超过 256 KiB" else "") }
    var busy by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val inputBytes = remember(source, input) { source ?: input.toByteArray() }
    val output = steps.lastOrNull()?.result
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    LaunchedEffect(Unit) { focus.clearFocus() }
    val tabs = listOf("解码", "编码", "格式与摘要")
    val ready = !busy && steps.size < 12 && (output != null || inputBytes.size in 1..256 * 1024)
    fun run(action: String, description: String, extension: PluginAction? = null) {
        if (busy || !ready) return
        val bytes = output ?: inputBytes
        val remaining = 12 - steps.size
        val version = revision
        busy = true
        error = ""
        focus.clearFocus()
        scope.launch {
            try {
                val additions = withContext(Dispatchers.Default) {
                    if (action == "smart") smartDecode(bytes, remaining)
                    else {
                        val result = extension?.run(data = bytes)?.pluginData() ?: transformBytes(action, bytes)
                        listOf(Step(description, result))
                    }
                }
                if (version == revision) steps = steps + additions
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (version == revision) error = description + "失败，" + (e.message ?: "请核对输入")
            } finally {
                busy = false
            }
        }
    }
    Page(
        "编解码",
        close,
        action = {
            Link("清空") {
                revision++
                source = null
                input = ""
                steps = emptyList()
                error = ""
            }
        },
    ) {
        Scroll {
            Section("输入", bytes(inputBytes.size.toLong())) {
                Act("智能解码", style = Style.Alt, enabled = ready, height = 40, size = 14) {
                    run("smart", "智能解码")
                }
            }
            if (source == null)
                Entry(input, Modifier.gutter().fillMaxWidth(), "输入或粘贴文本", true, minRows = 3) {
                    revision++
                    input = it
                    error = if (it.toByteArray().size > 256 * 1024) "输入超过 256 KiB" else ""
                    steps = emptyList()
                }
            else {
                val preview = remember(inputBytes) {
                    inputBytes.text()?.take(200) ?: renderBody(inputBytes.copyOf(minOf(inputBytes.size, 32)), 2)
                }
                Label(
                    preview, Modifier.fillMaxWidth().background(Base).gutter().padding(vertical = 12.dp),
                    mono = true, lines = 4,
                )
                if (inputBytes.size > 32) Note("此处预览部分内容，每一步使用完整的选中数据。")
                else Note("以十六进制显示，转换时使用原始字节。")
            }
            Gap(14)
            Box(Modifier.gutter()) { Segments(tabs, tab, 40) { tab = it } }
            Gap(10)
            val actions = if (tab == 2) formats else codecs
            Column(Modifier.gutter(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                actions.entries.chunked(3).forEach { group ->
                    HLine(space = 8) {
                        group.forEach { (key, label) ->
                            Act(
                                label, Modifier.weight(1f), Style.Alt,
                                ready,
                                height = 43, size = 13,
                            ) {
                                val op = when (tab) {
                                    0 -> "$key.decode"
                                    1 -> "$key.encode"
                                    else -> key
                                }
                                run(op, if (tab == 2) label else "$label ${tabs[tab]}")
                            }
                        }
                        repeat(3 - group.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            if (tab != 2) {
                val kind = if (tab == 0) "decoders" else "encoders"
                val extensions = plugins.actions.filter { it.kind == kind }
                if (extensions.isNotEmpty()) {
                    Section("插件${tabs[tab]}")
                    extensions.forEach { action ->
                        InfoRow(action.title, action.plugin.pkg.name, icon = Glyph.Package,
                            click = if (ready) ({ run("", action.title, action) }) else null)
                    }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            if (error.isNotEmpty()) Note(error, true)
            if (output != null) {
                HLine(Modifier.gutter().heightIn(min = 54.dp)) {
                    Label(
                        steps.joinToString("  →  ") { it.description },
                        Modifier.weight(1f),
                        13,
                        Active,
                    )
                    Link("撤销", icon = Glyph.RotateCcw) {
                        revision++
                        steps = steps.dropLast(1)
                        error = ""
                    }
                }
                val text = remember(output) { output.text() }
                var hex by remember(output) { mutableStateOf(text == null) }
                val displayed = remember(output, hex) { if (hex) output.toHexString() else text.orEmpty() }
                DividerLine(false)
                Section("结果", bytes(output.size.toLong())) {
                    if (text != null)
                        Pill(if (hex) "显示文本" else "显示十六进制") { hex = !hex }
                    CopyTextButton(if (hex) "复制十六进制" else "复制结果", displayed)
                }
                if (text == null) Note("二进制结果以十六进制显示，下一步使用原始字节。")
                if (displayed.isEmpty()) Note("转换结果为空。") else BodyText(displayed)
                Note(if (steps.size == 12) "已达到 12 步上限，可撤销或清空。" else "继续选择操作可处理上一步的结果。")
            } else {
                Gap(8)
                if (tab != 2) Note("URL 按单个参数处理，保留加号。表单解码将加号转为空格。")
                Note("智能解码每次最多尝试 6 层，可逐步撤销。仅在本机处理，每步上限 256 KiB。")
            }
        }
    }
}

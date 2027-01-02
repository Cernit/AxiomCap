package dev.axiomcap

import android.content.ClipData
import android.util.Base64
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import kotlinx.coroutines.*

internal fun transformBytes(action: String, input: ByteArray): ByteArray {
    val response = Bridge.invoke(
        "transform",
        "Action" to action,
        "Data" to Base64.encodeToString(input, Base64.NO_WRAP),
    )
    return Base64.decode(response.str("Data"), Base64.DEFAULT)
}

private val codecs get() = linkedMapOf(
    "url" to "URL",
    "form" to uiText(R.string.form),
    "base64" to "Base64",
    "base64url" to "Base64URL",
    "hex" to uiText(R.string.hex),
    "gzip" to "Gzip",
    "zlib" to "Zlib",
    "html" to uiText(R.string.html_entities),
    "json" to uiText(R.string.json_string),
)

private val formats get() = linkedMapOf(
    "json.pretty" to uiText(R.string.format_json),
    "json.compact" to uiText(R.string.compact_json),
    "sha256" to "SHA-256",
)

private data class Step(val description: String, val result: ByteArray)

private fun smartDecode(bytes: ByteArray, remaining: Int): List<Step> =
    Bridge.invoke(
        "smartDecode",
        "Data" to Base64.encodeToString(bytes, Base64.NO_WRAP),
        "MaxSteps" to remaining,
    ).getJSONArray("Steps").objects().map {
        Step(codecs.getValue(it.str("Codec")) + uiText(R.string.decoder_decode), Base64.decode(it.str("Data"), Base64.DEFAULT))
    }

@Composable
fun CopyTextButton(label: String, value: String?, showLabel: Boolean = false) {
    val clipboard = LocalClipboard.current
    val app = LocalContext.current.applicationContext as CapApp
    val scope = rememberCoroutineScope()
    fun copy() {
        if (value == null) return
        if (value.length > 384 * 1024) {
            app.message = uiText(R.string.clipboard_limit_exceeded_select_a_smaller)
            return
        }
        scope.launch {
            val clip = ClipData.newPlainText(label, value)
            try {
                clipboard.setClipEntry(ClipEntry(clip))
                if (showLabel && android.os.Build.VERSION.SDK_INT < 33) app.message = uiText(R.string.copied)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                app.message = uiText(R.string.copy_failed_select_a_section_to)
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
    var error by remember { mutableStateOf(if ((initial?.size ?: 0) > 256 * 1024) uiText(R.string.input_exceeds_kib) else "") }
    var busy by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val inputBytes = remember(source, input) { source ?: input.toByteArray() }
    val output = steps.lastOrNull()?.result
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    LaunchedEffect(Unit) { focus.clearFocus() }
    val tabs = listOf(uiText(R.string.decode), uiText(R.string.encode), uiText(R.string.format_and_hash))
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
                if (version == revision) error = description + uiText(R.string.decoder_failed) + (e.message ?: uiText(R.string.check_the_input))
            } finally {
                busy = false
            }
        }
    }
    Page(
        uiText(R.string.codec),
        close,
        action = {
            Link(uiText(R.string.clear)) {
                revision++
                source = null
                input = ""
                steps = emptyList()
                error = ""
            }
        },
    ) {
        Scroll {
            Section(uiText(R.string.input), bytes(inputBytes.size.toLong())) {
                Act(uiText(R.string.smart_decode), style = Style.Alt, enabled = ready, height = 40, size = 14) {
                    run("smart", uiText(R.string.smart_decode))
                }
            }
            if (source == null)
                Entry(input, Modifier.gutter().fillMaxWidth(), uiText(R.string.enter_or_paste_text), true, minRows = 3) {
                    revision++
                    input = it
                    error = if (it.toByteArray().size > 256 * 1024) uiText(R.string.input_exceeds_kib) else ""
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
                if (inputBytes.size > 32) Note(uiText(R.string.partial_preview_each_step_uses_all))
                else Note(uiText(R.string.displayed_in_hex_conversions_use_the))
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
                    Section(uiText(R.string.decoder_plugin, tabs[tab]))
                    extensions.forEach { action ->
                        InfoRow(action.title, action.plugin.pkg.displayName, icon = Glyph.Package,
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
                    Link(uiText(R.string.undo), icon = Glyph.RotateCcw) {
                        revision++
                        steps = steps.dropLast(1)
                        error = ""
                    }
                }
                val text = remember(output) { output.text() }
                var hex by remember(output) { mutableStateOf(text == null) }
                val displayed = remember(output, hex) { if (hex) output.toHexString() else text.orEmpty() }
                DividerLine(false)
                Section(uiText(R.string.pluginviews_result), bytes(output.size.toLong())) {
                    if (text != null)
                        Pill(if (hex) uiText(R.string.show_text) else uiText(R.string.show_hex)) { hex = !hex }
                    CopyTextButton(if (hex) uiText(R.string.copy_hex) else uiText(R.string.copy_result), displayed)
                }
                if (text == null) Note(uiText(R.string.binary_results_appear_in_hex_the))
                if (displayed.isEmpty()) Note(uiText(R.string.empty_result)) else BodyText(displayed)
                Note(if (steps.size == 12) uiText(R.string.step_limit_reached_undo_or_clear) else uiText(R.string.choose_another_action_to_process_the))
            } else {
                Gap(8)
                if (tab != 2) Note(uiText(R.string.url_mode_treats_input_as_one))
                Note(uiText(R.string.smart_decode_tries_up_to_six))
            }
        }
    }
}

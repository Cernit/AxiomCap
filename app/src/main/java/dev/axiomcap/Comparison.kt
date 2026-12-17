package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONTokener

private fun Json.fields(tab: Int): Map<String, String> {
    if (tab == 0) {
        val url = optJSONObject("Request")?.str("URL") ?: return emptyMap()
        val uri = url.toUri()
        return uri.queryParameterNames.associateWith {
            uri.getQueryParameters(it).joinToString(", ")
        }
    }
    val m = optJSONObject("Response") ?: return emptyMap()
    if (tab == 1) {
        return buildMap {
            for (group in listOf("Headers", "Trailers")) {
                val fields = m.optJSONObject(group) ?: continue
                val prefix = if (group == "Trailers") "尾部 · " else ""
                fields.keys().asSequence().forEach { k ->
                    put(prefix + k, if (k.lowercase() in sensitiveHeaders) "••••••" else fields.str(k))
                }
            }
        }
    }
    val data = m.body()
    if (data.isEmpty()) return mapOf("正文" to "0 B")
    val text = m.formattedBody(data)
    if (!validJson(text)) return mapOf("正文" to text.take(500))
    val values = linkedMapOf<String, String>()
    fun flatten(path: String, value: Any) {
        if (values.size >= 500) return
        when {
            value is Json && value.length() > 0 ->
                value.keys().asSequence().forEach { k ->
                    flatten(if (path == "") k else "$path.$k", value.get(k))
                }
            value is JSONArray && value.length() > 0 ->
                for (i in 0 until value.length()) flatten("$path[$i]", value.get(i))
            else ->
                values[path.ifBlank { "正文" }] =
                    if (value is String) Json.quote(value) else value.toString()
        }
    }
    flatten("", JSONTokener(text).nextValue())
    return values
}

@Composable
fun Comparison(
    app: CapApp,
    x: Json,
    parent: Json?,
    back: () -> Unit,
    detail: () -> Unit,
    edit: () -> Unit,
) {
    var tab by remember { mutableIntStateOf(2) }
    var only by remember { mutableStateOf(true) }
    val fields by
        produceState<Pair<Map<String, String>, Map<String, String>>?>(null, parent, x, tab) {
            value =
                withContext(Dispatchers.Default) { parent?.fields(tab).orEmpty() to x.fields(tab) }
        }
    PreviewPage(
        app,
        "重放对比",
        back,
        action = { TinyButton(Glyph.History, "重放记录详情", onClick = detail) },
        footer = {
            Footer(
                "再次编辑",
                if (parent == null) "返回列表" else "查看原记录",
                { if (parent != null) app.selected = parent.str("ID") else back() },
                x.optBoolean("CanReplay"),
                edit,
            )
        },
    ) {
        LazyColumn {
            item {
                RequestTitle(app, x)
                DividerLine(false)
                if (parent == null) Note("原记录不在当前内存中。", true)
                if (x.str("State") != "已完成") Note(x.str("State") + "  " + x.str("Note"), true)
                listOf(
                        Triple(
                            "响应",
                            if (parent == null) "原记录" else "原记录 " + app.number(parent),
                            "重放",
                        ),
                        Triple("状态码", parent?.status(), x.status()),
                        Triple(
                            "耗时",
                            parent?.let { "${it.optLong("Duration")} ms" },
                            "${x.optLong("Duration")} ms",
                        ),
                        Triple(
                            "正文大小",
                            parent?.let { bytes(it.optLong("Size")) },
                            bytes(x.optLong("Size")),
                        ),
                    )
                    .forEachIndexed { i, (field, a, b) ->
                        HLine(Modifier.gutter().heightIn(min = 46.dp)) {
                            Label(field, Modifier.weight(.75f), color = Muted)
                            Label(a ?: "—", Modifier.weight(1f), mono = i != 0, lines = 2)
                            Label(b, Modifier.weight(1f), mono = i != 0, lines = 2)
                        }
                        DividerLine()
                    }
                Tabs(listOf("请求参数", "响应头", "响应正文"), tab) { tab = it }
            }
            val pair = fields
            if (pair != null) {
                val (before, after) = pair
                val keys = before.keys + after.keys
                val diff = keys.filter { before[it] != after[it] }
                val visible = if (only) diff else keys.toList()
                item {
                    Section("${diff.size} 处变化", "仅看差异") { Toggle(only, "仅看差异") { only = it } }
                    if (
                        tab == 2 &&
                            (x.optBoolean("Partial") || parent?.optBoolean("Partial") == true)
                    )
                        Note("内容不完整，仅比较已采集部分。", true)
                    if (tab == 1) Note("敏感头已遮盖。")
                    if (tab == 2 && (before.size >= 500 || after.size >= 500)) Note("仅比较前 500 个字段。")
                    if (tab == 2 && "正文" in keys) Note("文本仅预览前 500 字符，二进制内容请查看记录详情。")
                    HLine(
                        Modifier.fillMaxWidth().background(Base).gutter().padding(vertical = 6.dp)
                    ) {
                        Label("字段", Modifier.weight(1f), 13, Muted)
                        Label("原值 / 重放值", size = 13, color = Muted)
                    }
                    if (visible.isEmpty()) Note("没有可显示的字段差异。")
                }
                items(visible) { key ->
                    val changed = before[key] != after[key]
                    Column(Modifier.gutter().padding(vertical = 10.dp)) {
                        Label(key, color = Body, mono = true)
                        Gap(6)
                        HLine {
                            Box(Modifier.weight(1f)) {
                                Label(
                                    before[key] ?: "—",
                                    Modifier.background(if (changed) Rose else Base, Soft)
                                        .padding(5.dp),
                                    14,
                                    if (changed) Danger else Body,
                                    mono = true,
                                )
                            }
                            IconLine(Glyph.ArrowRight, Faint, 16)
                            Box(Modifier.weight(1f)) {
                                Label(
                                    after[key] ?: "—",
                                    Modifier.background(if (changed) Pale else Base, Soft)
                                        .padding(5.dp),
                                    14,
                                    if (changed) Green else Body,
                                    mono = true,
                                )
                            }
                        }
                    }
                    DividerLine()
                }
            }
            item {
                Gap(12)
                InfoRow("查看重放请求与响应", "记录详情", click = detail)
            }
        }
    }
}

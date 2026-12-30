package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class RewriteKind(
    val id: String,
    val title: String,
    val hint: String,
    val responseOnly: Boolean? = null,
) {
    REPLACE("replace", "替换正文文本", "区分大小写，替换全部相同文本。替换内容留空表示删除。"),
    JSON("json", "修改 JSON 字段", "只改已有字段。新值可填数字、true、null 或带双引号的文字。"),
    BODY("body", "重写整个正文", "替换完整的文本正文，留空会清空正文。"),
    HEADER("header", "设置头部", "新增或覆盖同名头部。敏感头和传输相关头部受保护。"),
    REMOVE_HEADER("removeHeader", "删除头部", "移除所有同名头部。敏感头和传输相关头部受保护。"),
    QUERY("query", "设置查询参数", "填写解码后的名称和值。更新全部同名参数，没有时添加。", false),
    PATH("path", "修改请求路径", "只改同站点路径，保留查询参数。", false),
    METHOD("method", "修改请求方法", "不能使用 CONNECT 或切换 HEAD 方法。", false),
    BLOCK("block", "阻断请求", "匹配后不转发。可解析的 HTTP 请求在本地返回 403，按域名或 IP 也可阻断连接。阻断优先于断点和其他改写。", false),
    ALLOW("allow", "放行请求", "记录命中并继续正常处理。放行不会覆盖阻断，也不会跳过断点或其他改写。", false),
    STATUS("status", "修改状态码", "可填 200 至 599。204、205、304 不能带正文。", true);

    val decision get() = this == BLOCK || this == ALLOW
    fun supports(response: Boolean) = responseOnly == null || responseOnly == response
}

internal data class Rewrite(
    val kind: RewriteKind = RewriteKind.REPLACE,
    val key: String = "",
    val value: String = "",
) {
    fun toJson() = json("Kind" to kind.id, "Key" to key, "Value" to value)

    companion object {
        fun from(j: Json) = Rewrite(
            RewriteKind.entries.first { it.id == j.str("Kind") }, j.str("Key"), j.str("Value")
        )
    }
}

@Composable
internal fun RewriteForm(
    script: UserScript,
    sampleId: String?,
    showSource: () -> Unit,
    update: (List<Rewrite>) -> Unit,
) {
    val changes = script.changes
    var choosing by remember { mutableIntStateOf(-1) }
    var picking by remember { mutableIntStateOf(-1) }
    fun change(index: Int, item: Rewrite) {
        update(changes.toMutableList().apply { set(index, item) })
    }
    changes.forEachIndexed { index, item ->
        val kind = item.kind
        Gap(6)
        HLine(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp), 0) {
            HLine(Modifier.weight(1f).clickable { choosing = index }.heightIn(min = 48.dp)) {
                if (changes.size > 1) Label("${index + 1}", color = Muted, mono = true)
                Label(kind.title, size = 16, bold = true)
                IconLine(Glyph.ChevronDown, Muted, 18)
            }
            if (index > 0) TinyButton(Glyph.ArrowUp, "上移第 ${index + 1} 项", Muted, 40, 18) {
                update(changes.toMutableList().apply { add(index - 1, removeAt(index)) })
            }
            if (changes.size > 1) TinyButton(Glyph.CircleMinus, "移除第 ${index + 1} 项", Muted, 40, 18) {
                update(changes.toMutableList().apply { removeAt(index) })
            }
        }
        if (!kind.supports(script.response)) {
            Note("此项不适用于当前阶段，请点上方名称更换修改方式。", true)
        } else key(kind) {
            Column(Modifier.gutter(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val keyHint = when (kind) {
                    RewriteKind.JSON -> "字段路径，如 items[1].stock"
                    RewriteKind.HEADER, RewriteKind.REMOVE_HEADER -> "头部名称"
                    RewriteKind.QUERY -> "查询参数名"
                    else -> null
                }
                if (keyHint != null) HLine(space = 0) {
                    Entry(item.key, Modifier.weight(1f), keyHint) { change(index, item.copy(key = it)) }
                    if (sampleId != null) Link("从报文选", Active) { picking = index }
                }
                if (kind == RewriteKind.REPLACE)
                    Entry(item.key, Modifier.fillMaxWidth(), "查找文本", multi = true, minRows = 1) {
                        change(index, item.copy(key = it))
                    }
                val hint = when (kind) {
                    RewriteKind.REPLACE -> "替换为"
                    RewriteKind.JSON -> "新值，如 9 或 \"Lime\""
                    RewriteKind.BODY -> "新正文"
                    RewriteKind.HEADER -> "头部值"
                    RewriteKind.REMOVE_HEADER, RewriteKind.BLOCK, RewriteKind.ALLOW -> null
                    RewriteKind.QUERY -> "查询参数值"
                    RewriteKind.PATH -> "新路径，如 /v2/items"
                    RewriteKind.METHOD -> "新方法，如 POST"
                    RewriteKind.STATUS -> "新状态码，如 201"
                }
                if (hint != null) Entry(
                    item.value, Modifier.fillMaxWidth(), hint,
                    multi = kind == RewriteKind.REPLACE || kind == RewriteKind.JSON || kind == RewriteKind.BODY,
                    minRows = if (kind == RewriteKind.BODY) 4 else 1,
                ) { change(index, item.copy(value = it)) }
            }
            Note(kind.hint)
        }
        DividerLine()
    }
    if (script.decision == null) HLine(Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
        Link("添加修改", Active, Glyph.Plus) { choosing = changes.size }
        Spacer(Modifier.weight(1f))
        Link("查看脚本", icon = Glyph.Code, click = showSource)
    }
    if (choosing >= 0) Sheet("选择修改方式", { choosing = -1 }) {
        RewriteKind.entries.filter {
            // A decision replaces the only step and selects the request phase.
            if (it.decision) changes.size == 1 && choosing == 0
            else it.supports(script.response)
        }.forEach { kind ->
            HLine(Modifier.fillMaxWidth().clickable {
                if (choosing == changes.size) update(changes + Rewrite(kind))
                else if (changes[choosing].kind != kind) change(choosing, Rewrite(kind))
                choosing = -1
            }.gutter().heightIn(min = 52.dp)) {
                Label(kind.title, Modifier.weight(1f), 16)
                if (kind.decision && script.response) Label("请求发送前", size = 12, color = Muted)
                if (changes.getOrNull(choosing)?.kind == kind) IconLine(Glyph.Check, Active)
            }
            DividerLine()
        }
    }
    if (picking >= 0) {
        val item = changes[picking]
        if (sampleId == null) LaunchedEffect(Unit) { picking = -1 }
        else RewriteFields(item.kind, script.response, sampleId, { picking = -1 }) { name ->
            change(picking, item.copy(key = name))
            picking = -1
        }
    }
}

// Inspect the same sanitized, decompressed original as the offline preview.
// Only the selected name, never the sample value, enters the saved draft.
private fun rewriteFields(kind: RewriteKind, response: Boolean, id: String): Map<String, String> {
    val msg = Bridge.forRecord(id, "scriptSample", "ID" to id).optJSONObject(if (response) "response" else "request")
        ?: error("没有可用的完整报文")
    return when (kind) {
        RewriteKind.JSON -> jsonFields(msg.str("body")).orEmpty().filterKeys { it != "$" }
        RewriteKind.QUERY -> parameters(msg.str("url").encodedQuery()).take(PARAMETER_LIMIT)
            .filter { it.name.isNotEmpty() }.associate { it.decode(it.name) to it.decode(it.value) }
        else -> {
            val headers = msg.getJSONObject("headers")
            headers.keys().asSequence().sorted().associateWith { headers.getJSONArray(it).optString(0) }
        }
    }
}

@Composable
private fun RewriteFields(
    kind: RewriteKind,
    response: Boolean,
    id: String,
    close: () -> Unit,
    select: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val fields by produceState<Result<Map<String, String>>?>(null, kind, response, id) {
        value = withContext(Dispatchers.Default) { runCatching { rewriteFields(kind, response, id) } }
    }
    val rows = fields?.getOrNull()?.filterKeys { it.contains(query.trim(), true) }.orEmpty().toList()
    Sheet("从原始报文选择", close, scrollable = false) {
        Search(query, "搜索名称", Modifier.gutter()) { query = it }
        Gap(8)
        when {
            fields == null -> Note("正在读取报文…")
            fields?.isFailure == true -> Note(fields?.exceptionOrNull()?.message ?: "读取报文失败", true)
            rows.isEmpty() -> Note("没有可选字段，可返回手动填写。")
            else -> LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(rows) { (name, value) ->
                    Column(Modifier.fillMaxWidth().clickable { select(name) }.gutter().padding(vertical = 10.dp)) {
                        Label(name.preview(160), color = Blue, mono = true)
                        Gap(4)
                        Label(value.preview(160).ifEmpty { "（空值）" }, mono = true, lines = 3)
                    }
                    DividerLine()
                }
            }
        }
    }
}

@Composable
internal fun RewriteScopePreview(app: CapApp, draft: UserScript) {
    if (!draft.hasScope) {
        Note("填写匹配条件后，可用已捕获的请求预览范围。")
        return
    }
    val candidates = remember(app.viewedRows) {
        app.viewedRows
            .filter {
                !it.isReplay() &&
                    it.str("Source") != "离线明文" && it.str("Source") != JSON_SOURCE &&
                    it.str("Path") != ""
            }
            .distinctBy {
                listOf(
                    it.str("App"),
                    it.title(),
                    it.str("IP"),
                    it.str("Path").substringBefore("?"),
                    it.str("Method"),
                )
            }
    }
    if (candidates.isEmpty()) {
        Label(draft.scope, Modifier.gutter(), 14, mono = true)
        return
    }
    val matched = remember(candidates, draft) {
        val samples = JSONArray(candidates.take(500).map { x ->
            json("App" to x.str("App"), "Host" to x.str("Host"), "IP" to x.str("IP"),
                "Path" to x.str("Path"), "Method" to x.str("Method"), "Code" to x.optInt("Code"))
        })
        val results = Bridge.invoke("workspaceRulePreview", "Read" to json("Rule" to draft.decisionRule(), "Samples" to samples))
            .getJSONArray("results")
        candidates.take(results.length()).withIndex().groupBy({ results.getString(it.index) }, { it.value })
    }
    val block = draft.decision == RewriteKind.BLOCK
    val samples = matched["match"].orEmpty().take(2) + matched["miss"].orEmpty().take(1)
    if (!matched["unknown"].isNullOrEmpty()) Note("部分样本缺少匹配字段，无法判定。")
    samples.forEach { x ->
        val applies = matched["match"]?.contains(x) == true
        val color = if (!applies) Muted else if (block) Danger else Green
        HLine(Modifier.gutter().heightIn(min = 42.dp)) {
            if (applies) IconLine(if (block) Glyph.Ban else Glyph.CircleCheck, color, 16)
            else Label("—", color = Muted)
            Label(
                x.title() + x.str("Path").substringBefore("?"),
                Modifier.weight(1f),
                13,
                Body,
                mono = true,
            )
            Label(if (!applies) "不匹配" else if (block) "阻断" else "放行", size = 13, color = color)
        }
    }
    Note("以上按已捕获请求预览本条规则，实际执行还取决于抓包方式及其他规则。")
}

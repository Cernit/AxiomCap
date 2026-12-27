package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import java.util.UUID
import kotlinx.coroutines.*

@Composable
internal fun ExchangeEditor(
    app: CapApp, x: Json, replay: Boolean, live: Boolean, initialKey: String = x.str("ID"),
    openRepeater: ((RepeaterRequest) -> Unit)? = null, close: () -> Unit,
) {
    val source = remember(x.str("Session"), x.str("ID"), x.str("Ticket")) { x }
    val request = replay || source.str("State") == "等待请求"
    val focus = LocalFocusManager.current
    val m = source.getJSONObject(if (request) "Request" else "Response")
    val id = x.str("ID")
    var draftKey by remember { mutableStateOf(initialKey) }
    fun draft(key: String) = app.replayDrafts[key]?.takeIf { it.matches(source) }
    val initial = remember { if (replay) draft(initialKey)?.edit ?: m else m }
    var saveAs by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var unsaved by remember { mutableStateOf(false) }
    val raw = remember { m.body().text() }
    var method by remember { mutableStateOf(initial.str("Method")) }
    var url by remember { mutableStateOf(initial.str("URL")) }
    var code by remember { mutableStateOf(initial.str("Code")) }
    var headers by remember { mutableStateOf(initial.headers()) }
    var body by remember { mutableStateOf(initial.body().text().orEmpty()) }
    var error by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<ReviewedReplay?>(null) }
    var submitting by remember { mutableStateOf(false) }
    var full by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(true) }
    var tab by remember {
        mutableIntStateOf(if (replay || request && raw.isNullOrEmpty()) 0 else 2)
    }
    val seconds = if (replay) 0 else x.seconds(rememberNow())
    val expired = !replay && (!live || seconds <= 0)
    val originalHeaders = remember(m) { m.headers() }
    val changed =
        body != raw.orEmpty() ||
            method != m.str("Method") ||
            url != m.str("URL") ||
            code != m.str("Code") ||
            headers != originalHeaders
    val isJson =
        raw != null &&
            (m.type().contains("json", true) ||
                raw.trimStart().startsWith("{") ||
                raw.trimStart().startsWith("["))
    val valid = remember(body) { !isJson || validJson(body) }
    fun queue() {
        close()
        app.filterSession = ""
        app.tab = WorkspaceTab.RULES
        app.ruleTab = RuleTab.BREAKPOINTS
    }
    fun load(version: Json) {
        focus.clearFocus()
        method = version.str("Method")
        url = version.str("URL")
        code = version.str("Code")
        headers = version.headers()
        body = version.body().text().orEmpty()
        unsaved = false
        error = ""
    }
    fun reset() {
        if (draftKey == id && draft(id) != null) app.replayDrafts.remove(id)
        load(draft(draftKey)?.edit ?: m)
    }
    fun copyEdit() = buildEdit(source, replay, json(
        "Method" to method, "URL" to url, "Code" to code, "Headers" to headers, "Body" to body,
    ))
    fun changeDraft(next: String) {
        if (submitting || next == draftKey) return
        if (unsaved) {
            val copy = runCatching { copyEdit() }.getOrElse {
                error = mutationMessage(it.message.orEmpty())
                return
            }
            error = app.storeDraft(source, copy, draftKey).orEmpty()
            if (error.isNotEmpty()) return
        }
        draftKey = next
        load(draft(next)?.edit ?: m)
    }
    fun commit(action: String, reviewed: ReviewedReplay? = null) {
        if (submitting || expired) return
        val edit =
            reviewed?.edit ?: if (action == "修改放行" || replay)
                runCatching { copyEdit() }
                    .getOrElse {
                        error = mutationMessage(it.message.orEmpty())
                        return
                    }
            else null
        if (action == "保存副本") {
            error = app.storeDraft(source, checkNotNull(edit), draftKey).orEmpty()
            if (error.isEmpty()) {
                unsaved = false
                app.message = "副本已暂存，可从「工具 → 重放草稿」继续编辑"
            }
            return
        }
        submitting = true
        app.work {
            try {
                if (replay && reviewed == null) {
                    confirm = withContext(Dispatchers.Default) { previewReplay(source, checkNotNull(edit)) }
                } else if (reviewed != null) {
                    app.replay(source, reviewed)
                    if (draftKey == id && draft(id) != null) app.replayDrafts.remove(id)
                } else {
                    withContext(Dispatchers.Default) { resolveReference(source, action, edit) }
                    close()
                    app.refresh()
                    app.message = action
                }
            } catch (e: IllegalStateException) {
                error = mutationMessage(e.message.orEmpty())
            } finally {
                submitting = false
            }
        }
    }
    if (saveAs) DraftNameSheet(null, { saveAs = false }) { name, group, note ->
        val next = UUID.randomUUID().toString()
        runCatching {
            app.storeDraft(source, copyEdit(), next, name, group, note).also { issue ->
                if (issue == null) {
                    focus.clearFocus()
                    draftKey = next
                    unsaved = false
                    error = ""
                }
            }
        }.getOrElse { mutationMessage(it.message ?: "无法创建副本") }
    }
    if (history) ReplayVersionSheet(app, x, { history = false }) { previous ->
        val data = previous.body()
        require(if (raw == null) data.contentEquals(m.body()) else data.text() != null) {
            "该版本的二进制正文不同，请直接打开对应的重放记录"
        }
        load(previous)
        unsaved = true
    }
    confirm?.let { review ->
        ReplayConfirmation(
            review, m.str("URL"), { confirm = null },
            if (draftKey != id && unsaved) "本次编辑尚未保存，命名副本会保留上次保存的版本。" else "",
        ) { commit("重放", review) }
    }
    if (full && !expired) {
        Page("编辑正文", { full = false }, action = { Link("完成") { full = false } }) {
            Scroll {
                if (isJson) Section(if (valid) "JSON 有效" else "JSON 无效")
                CodeBox(body, original = raw) { body = it; unsaved = true }
            }
        }
        return
    }
    val title =
        when {
            replay -> "独立重放"
            else -> "处理断点"
        }
    Page(
        title,
        close,
        action = {
            if (replay) {
                TinyButton(Glyph.History, "发送历史", enabled = !submitting) { history = true }
                Link("另存为") { if (!submitting) saveAs = true }
                Link("存为草稿", Active, Glyph.BookmarkPlus) { if (!submitting) commit("保存副本") }
            } else Link("队列 (${app.pending.size})") { queue() }
        },
        footer = {
            if (error != "" && !expired) Note(error, true)
            when {
                expired -> Footer("返回等待队列") { queue() }
                replay -> Dock {
                    Act(if (draftKey == id) "重置" else "还原", Modifier.weight(1f), Style.Alt, enabled = !submitting,
                        height = 46) { reset() }
                    Act("确认发送", Modifier.weight(1.4f), enabled = !submitting, icon = Glyph.Send, height = 46) { commit("预览重放") }
                }
                else ->
                    FooterRow {
                        Act(
                            if (request) "终止请求" else "终止交付",
                            Modifier.weight(100f),
                            Style.DangerAlt,
                            !submitting,
                            size = 14,
                        ) {
                            commit("已终止")
                        }
                        Act("原样放行", Modifier.weight(102f), Style.Alt, !submitting, size = 14) {
                            commit("原样放行")
                        }
                        Act(
                            "修改后放行",
                            Modifier.weight(150f),
                            enabled = !submitting && changed,
                            size = 14,
                        ) {
                            commit("修改放行")
                        }
                    }
            }
        },
    ) {
        if (replay) DraftTabs(app, source, draftKey, ::changeDraft)
        Scroll {
            if (replay) {
                if (openRepeater != null && source.optBoolean("RepeaterEditable")) {
                    InfoRow("发送到重发器", "带入当前编辑", icon = Glyph.Repeat2) {
                        if (!submitting) openRepeater(RepeaterRequest(method, url, headers, body.takeIf { raw != null }))
                    }
                } else Notice("正在编辑独立副本，保留原始请求。")
                InfoRow("查看原记录", app.number(x) + " · " + x.str("Source").sourceLabel(), icon = Glyph.FileCode2, click = close)
                draft(draftKey)?.note?.takeIf { it.isNotBlank() }?.let { Note(it) }
                Gap(12)
                Section("请求地址")
                HLine(Modifier.gutter()) {
                    Entry(method, Modifier.width(86.dp), "方法") { method = it.uppercase().trim(); unsaved = true }
                    Entry(url, Modifier.weight(1f), "目标地址与参数", multi = true, minRows = 1) {
                        url = it.trim()
                        unsaved = true
                    }
                }
                Gap(18)
            } else {
                if (!expired) {
                    HLine(Modifier.fillMaxWidth().background(Wash).gutter().heightIn(min = 42.dp)) {
                        Label(if (request) "请求发出前" else "响应交付前", Modifier.weight(1f), 14, Active, bold = true)
                        Label("$seconds s", color = Active, mono = true, bold = true)
                    }
                    Countdown(seconds)
                }
                RequestTitle(app, x)
                DividerLine(false)
                if (expired) {
                    HLine(Modifier.gutter().padding(top = 18.dp)) {
                        IconLine(Glyph.CircleOff, Muted, 20)
                        val latest = app.rows.find { it.str("ID") == id }
                        Label(
                            latest
                                ?.str(if (request) "RequestAction" else "ResponseAction")
                                .orEmpty()
                                .ifBlank { "等待已结束" },
                            Modifier.weight(1f),
                            16,
                            bold = true,
                        )
                        Label("已失效", color = Muted)
                    }
                    Note("编辑内容未发送，无法继续放行或终止。")
                } else {
                    HLine(Modifier.gutter().heightIn(min = 42.dp)) {
                        Label(if (request) "请求尚未发送" else "响应尚未交付", Modifier.weight(1f), 13, Muted)
                        Label("等待超时将终止" + if (request) "请求" else "交付", size = 13, color = Muted)
                    }
                }
            }
            val query = remember(url) { url.encodedQuery() }
            val queryCount = remember(query) { query.parameterCount() }
            val form = request && raw != null && !m.encoded() && headers.lineSequence().any {
                it.substringBefore(':').trim().equals("Content-Type", true) &&
                    it.substringAfter(':').substringBefore(';').trim().equals(FORM_TYPE, true)
            }
            val prefix = if (request) "请求" else "响应"
            val count = headers.lines().count { it.isNotBlank() }
            Tabs(
                listOf(
                    if (request) "参数  $queryCount" else "状态码  $code",
                    "${prefix}头  $count",
                    "${prefix}正文",
                ),
                tab,
            ) {
                tab = it
            }
            when (tab) {
                0 -> {
                    Gap(12)
                    if (expired) BodyText(if (request) "$method $url" else code, dim = true)
                    else if (request) {
                        if (!replay) {
                            HLine(Modifier.gutter()) {
                                Entry(method, Modifier.width(86.dp), "方法") {
                                    method = it.uppercase().trim()
                                }
                                Entry(
                                    url,
                                    Modifier.weight(1f),
                                    "目标地址与参数",
                                    multi = true,
                                    minRows = 1,
                                ) {
                                    url = it.trim()
                                }
                            }
                        }
                        Section("查询参数")
                        ParameterEditor(query, false) { url = url.withQuery(it); unsaved = true }
                        if (form) {
                            Gap(10)
                            Section("表单参数")
                            ParameterEditor(body, true) { body = it; unsaved = true }
                            Note("表单参数和请求正文同步更新，加号按空格处理。")
                        }
                    } else
                        Entry(code, Modifier.gutter().fillMaxWidth(), "响应状态") { code = it.trim() }
                }
                1 -> {
                    Gap(14)
                    if (expired) BodyText(headers, dim = true)
                    else {
                        Entry(headers, Modifier.gutter().fillMaxWidth(), "头部（每行一项）", true) {
                            headers = it
                            unsaved = true
                        }
                        Note("Host 与长度自动计算。编辑器显示真实字段，请留意认证信息。")
                    }
                }
                2 -> {
                    Section(if (!replay && !request) "上游响应正文" else "原始正文", m.type().take(18)) {
                        Pill(
                            if (expanded) "收起" else "展开",
                            if (expanded) Glyph.ChevronUp else Glyph.ChevronDown,
                        ) {
                            expanded = !expanded
                        }
                    }
                    if (expanded) BodyText(raw?.ifEmpty { "正文为空  ·  0 B" } ?: "二进制或压缩内容")
                    Gap(6)
                    when {
                        raw == null -> Note("将保留原二进制正文，不支持文本改写。", true)
                        expired -> {
                            Section("未发送的修改")
                            BodyText(body, dim = true)
                        }
                        else -> {
                            HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 50.dp), 5) {
                                Label("编辑正文", Modifier.weight(1f), 15, bold = true)
                                if (isJson)
                                    Pill(
                                        if (valid) "JSON 有效" else "JSON 无效",
                                        if (valid) Glyph.CircleCheck else Glyph.CircleX,
                                        if (valid) Green else Danger,
                                    )
                                Pill("全屏", Glyph.Maximize2) { full = true }
                                Pill("还原", Glyph.RotateCcw) { body = raw; unsaved = true }
                            }
                            CodeBox(body, original = raw) { body = it; unsaved = true }
                            if (!replay) Notice("原文 ${raw.toByteArray().size} B · 修改后 ${body.toByteArray().size} B" +
                                if (isJson) (if (valid) " · JSON 有效" else " · JSON 无效") else "",
                                if (valid) Tone.GREEN else Tone.GOLD, if (valid) Glyph.CircleCheck else Glyph.TriangleAlert)
                        }
                    }
                }
            }
            Gap(20)
            if (expired) Note("此交换已失效，仅保留修改内容供核对。")
            else {
                if (replay) {
                    DividerLine(false)
                    Gap(12)
                    Section("修改预览", if (changed) "已修改" else "无改动")
                    val before = m.str("Method") + " " + m.str("URL")
                    val after = "$method $url"
                    ChangePreview("原请求", before, after, true)
                    ChangePreview("重放", after, before, false)
                }
                if (raw != null && body != raw) {
                    val first = raw.commonPrefixWith(body).count { it == '\n' } + 1
                    Label(
                        "已修改正文（${raw.toByteArray().size} B 改为 ${body.toByteArray().size} B，第 $first 行起）。",
                        Modifier.gutter(),
                        14,
                        bold = true,
                    )
                }
                if (headers != originalHeaders) Note("已修改${prefix}头。")
                Note(
                    when {
                        replay -> "使用 AxiomCap 当前的网络出口。新响应只在重放记录中显示。"
                        request -> "放行后将发往服务端，终止后服务端不会收到本次请求。"
                        else -> "响应将交付原应用。终止交付无法撤销服务端已执行的操作。"
                    }
                )
            }
        }
    }
}

@Composable
internal fun ParameterEditor(input: String, form: Boolean, update: (String) -> Unit) {
    val pairs = remember(input, form) { parameters(input, form).take(65).toList() }
    if (pairs.size > 64) {
        Note(if (form) "表单超过 64 项，请直接编辑正文。" else "查询参数超过 64 项，请直接编辑地址。")
        return
    }
    val label = if (form) "表单" else "参数"
    val keyboard = KeyboardOptions(autoCorrectEnabled = false)
    fun save(at: Int, replacement: String?) {
        val next = pairs.map { it.raw }.toMutableList()
        if (replacement == null) next.removeAt(at)
        else if (at == pairs.size) next.add(replacement)
        else next[at] = replacement
        update(next.joinToString("&"))
    }
    pairs.forEachIndexed { i, pair ->
        HLine(Modifier.gutter().padding(vertical = 5.dp)) {
            Entry(pair.decode(pair.name), Modifier.weight(1f), "${label}名", keyboardOptions = keyboard) {
                save(i, pair.rename(it))
            }
            Entry(pair.decode(pair.value), Modifier.weight(1.1f), "${label}值", keyboardOptions = keyboard) {
                save(i, pair.replaceValue(it))
            }
            TinyButton(Glyph.CircleMinus, "删除${label}", Muted, 36, 20) {
                save(i, null)
            }
        }
    }
    Box(Modifier.padding(horizontal = 10.dp)) {
        Link(if (form) "添加表单参数" else "添加参数", icon = Glyph.Plus) { save(pairs.size, "=") }
    }
}

@Composable
private fun ChangePreview(title: String, text: String, other: String, before: Boolean) {
    val sameMethodAndHost =
        text.substringBefore("://") == other.substringBefore("://") &&
            text.substringAfter("://").substringBefore('/') ==
                other.substringAfter("://").substringBefore('/')
    fun short(s: String) =
        if (sameMethodAndHost) "/" + s.substringAfter("://").substringAfter('/', "") else s
    val value = short(text)
    val reference = short(other)
    val start = value.commonPrefixWith(reference).length
    val end = value.length - value.drop(start).commonSuffixWith(reference.drop(start)).length
    HLine(Modifier.gutter().heightIn(min = 40.dp)) {
        Label(title, Modifier.width(76.dp), color = Muted)
        Text(
            buildAnnotatedString {
                append(value)
                if (start < end)
                    addStyle(
                        SpanStyle(
                            color = if (before) Danger else Green,
                            background = if (before) Rose else Pale,
                        ),
                        start,
                        end,
                    )
            },
            color = Ink,
            fontFamily = Mono,
            fontSize = 15.sp,
        )
    }
}

@Composable
internal fun ReplayConfirmation(
    review: ReviewedReplay, originalUrl: String?, close: () -> Unit,
    extra: String = "", destination: RepeaterDestination? = null, send: () -> Unit,
) {
    val target = review.report.getString("URL").toUri()
    val demo = target.host.equals("demo.axiomcap.invalid", true) && target.port == -1
    val origin = originalUrl?.toUri()
    val changed = origin != null && (!origin.scheme.equals(target.scheme, true) ||
        !origin.encodedAuthority.equals(target.encodedAuthority, true))
    Confirm(
        if (demo) "运行离线示例？" else if (origin == null) "确认发送新请求？" else "确认独立重放？",
        (if (demo) "示例在手机内生成响应，无需联网。"
            else if (origin == null) "将从手机发送这条请求。"
            else "服务端将再次收到请求，可能重复提交数据。原应用不会收到新响应。") + extra,
        "发送新请求", close,
        preview = {
            if (destination != null) {
                Label("记录到「${destination.title}」", size = 15, bold = true, lines = 2)
                Label(destination.detail, size = 13, color = if (destination.warning) Gold else Muted)
            }
            Label("${target.scheme}://${target.encodedAuthority}", color = if (changed) Danger else Ink,
                size = 16, mono = true, bold = true)
            if (changed) Label("目标已更改，请核对 Cookie、认证头和正文是否适合发送到此地址。", color = Danger)
            val path = target.encodedPath.orEmpty().ifEmpty { "/" } +
                target.encodedQuery?.let { "?$it" }.orEmpty()
            Label(review.report.getString("Method") + "  " + path, size = 15, mono = true)
            Label("正文 ${review.report.getInt("Bytes")} B", size = 13, color = Muted)
            EvictionWarning(review.report)
        }, accept = send,
    )
}

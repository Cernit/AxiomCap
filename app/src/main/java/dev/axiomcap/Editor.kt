package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import io.github.suqi8.coui.kmp.basic.Text
import kotlinx.coroutines.*

@Composable
internal fun ExchangeEditor(
    app: CapApp, x: Json, replay: Boolean, live: Boolean,
    openRepeater: ((RepeaterRequest) -> Unit)? = null, close: () -> Unit,
) {
    val source = remember(x.str("Session"), x.str("ID"), x.str("Ticket")) { x }
    val request = replay || source.str("State") == "等待请求"
    val focus = LocalFocusManager.current
    val m = source.getJSONObject(if (request) "Request" else "Response")
    val id = x.str("ID")
    var history by remember { mutableStateOf(false) }
    val raw = remember { m.body().text() }
    var method by remember { mutableStateOf(m.str("Method")) }
    var url by remember { mutableStateOf(m.str("URL")) }
    var code by remember { mutableStateOf(m.str("Code")) }
    var headers by remember { mutableStateOf(m.headers()) }
    var body by remember { mutableStateOf(raw.orEmpty()) }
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
        app.book.select(app.session)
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
        error = ""
    }
    fun copyEdit() = buildEdit(source, replay, json(
        "Method" to method, "URL" to url, "Code" to code, "Headers" to headers, "Body" to body,
    ))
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
        submitting = true
        app.work {
            try {
                if (replay && reviewed == null) {
                    confirm = withContext(Dispatchers.Default) { previewReplay(source, checkNotNull(edit)) }
                } else if (reviewed != null) {
                    app.replay(source, reviewed)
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
    if (history) ReplayVersionSheet(app, x, { history = false }) { previous ->
        val data = previous.body()
        require(if (raw == null) data.contentEquals(m.body()) else data.text() != null) {
            uiText(R.string.binary_body_differs_open_that_replay)
        }
        load(previous)
    }
    confirm?.let { review ->
        ReplayConfirmation(review, m.str("URL"), { confirm = null }) { commit("重放", review) }
    }
    if (full && !expired) {
        Page(uiText(R.string.edit_body), { full = false }, action = { Link(uiText(R.string.done)) { full = false } }) {
            Scroll {
                if (isJson) Section(if (valid) uiText(R.string.valid_json) else uiText(R.string.invalid_json))
                CodeBox(body, original = raw) { body = it }
            }
        }
        return
    }
    val title =
        when {
            replay -> uiText(R.string.capturemethodguide_replay)
            else -> uiText(R.string.review_breakpoint)
        }
    Page(
        title,
        close,
        action = {
            if (replay) {
                TinyButton(Glyph.History, uiText(R.string.send_history), enabled = !submitting) { history = true }
            } else Link(uiText(R.string.queue, app.pending.size)) { queue() }
        },
        footer = {
            if (error != "" && !expired) Note(error, true)
            when {
                expired -> Footer(uiText(R.string.back_to_queue)) { queue() }
                replay -> Dock {
                    Act(uiText(R.string.reset), Modifier.weight(1f), Style.Alt, enabled = !submitting,
                        height = 46) { load(m) }
                    Act(uiText(R.string.confirm_send), Modifier.weight(1.4f), enabled = !submitting, icon = Glyph.Send, height = 46) { commit("预览重放") }
                }
                else ->
                    FooterRow {
                        Act(
                            if (request) uiText(R.string.end_request) else uiText(R.string.end_delivery),
                            Modifier.weight(100f),
                            Style.DangerAlt,
                            !submitting,
                            size = 14,
                        ) {
                            commit("已终止")
                        }
                        Act(uiText(R.string.allow_as_is), Modifier.weight(102f), Style.Alt, !submitting, size = 14) {
                            commit("原样放行")
                        }
                        Act(
                            uiText(R.string.editor_edit_and_allow),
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
        Scroll {
            if (replay) {
                if (openRepeater != null) {
                    InfoRow(uiText(R.string.send_to_repeater), uiText(R.string.include_edits), icon = Glyph.Repeat2) {
                        if (!submitting) openRepeater(RepeaterRequest(method, url, headers, body.takeIf { raw != null }))
                    }
                } else Notice(uiText(R.string.the_original_request_will_stay_unchanged))
                InfoRow(uiText(R.string.comparison_view_original), app.number(x) + " · " + x.str("Source").sourceLabel(), icon = Glyph.FileCode2, click = close)
                Gap(12)
                Section(uiText(R.string.request_url))
                HLine(Modifier.gutter()) {
                    Entry(method, Modifier.width(86.dp), uiText(R.string.repeatereditor_method)) { method = it.uppercase().trim() }
                    Entry(url, Modifier.weight(1f), uiText(R.string.target_url_and_parameters), multi = true, minRows = 1) {
                        url = it.trim()
                    }
                }
                Gap(18)
            } else {
                if (!expired) {
                    HLine(Modifier.fillMaxWidth().background(Wash).gutter().heightIn(min = 42.dp)) {
                        Label(if (request) uiText(R.string.before_sending) else uiText(R.string.before_delivery), Modifier.weight(1f), 14, Active, bold = true)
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
                                .ifBlank { uiText(R.string.wait_ended) },
                            Modifier.weight(1f),
                            16,
                            bold = true,
                        )
                        Label(uiText(R.string.expired), color = Muted)
                    }
                    Note(uiText(R.string.edits_were_not_sent_this_exchange))
                } else {
                    HLine(Modifier.gutter().heightIn(min = 42.dp)) {
                        Label(if (request) uiText(R.string.request_not_yet_sent) else uiText(R.string.response_not_yet_delivered), Modifier.weight(1f), 13, Muted)
                        Label(uiText(R.string.timeout_ends) + if (request) uiText(R.string.request) else uiText(R.string.delivery), size = 13, color = Muted)
                    }
                }
            }
            val query = remember(url) { url.encodedQuery() }
            val queryCount = remember(query) { query.parameterCount() }
            val form = request && raw != null && !m.encoded() && headers.lineSequence().any {
                it.substringBefore(':').trim().equals("Content-Type", true) &&
                    it.substringAfter(':').substringBefore(';').trim().equals(FORM_TYPE, true)
            }
            val prefix = if (request) uiText(R.string.request) else uiText(R.string.response)
            val count = headers.lines().count { it.isNotBlank() }
            Tabs(
                listOf(
                    if (request) uiText(R.string.editor_parameters, queryCount) else uiText(R.string.editor_status, code),
                    uiText(R.string.editor_headers, prefix, count),
                    uiText(R.string.editor_body, prefix),
                ),
                tab,
            ) {
                tab = it
            }
            Column(Modifier.fillMaxWidth().pageEntrance(tab)) {
                when (tab) {
                    0 -> {
                        Gap(12)
                        if (expired) BodyText(if (request) "$method $url" else code, dim = true)
                        else if (request) {
                            if (!replay) {
                                HLine(Modifier.gutter()) {
                                    Entry(method, Modifier.width(86.dp), uiText(R.string.repeatereditor_method)) {
                                        method = it.uppercase().trim()
                                    }
                                    Entry(
                                        url,
                                        Modifier.weight(1f),
                                        uiText(R.string.target_url_and_parameters),
                                        multi = true,
                                        minRows = 1,
                                    ) {
                                        url = it.trim()
                                    }
                                }
                            }
                            Section(uiText(R.string.query_parameters))
                            ParameterEditor(query, false) { url = url.withQuery(it) }
                            if (form) {
                                Gap(10)
                                Section(uiText(R.string.form_parameters))
                                ParameterEditor(body, true) { body = it }
                                Note(uiText(R.string.form_parameters_and_body_stay_in))
                            }
                        } else
                            Entry(code, Modifier.gutter().fillMaxWidth(), uiText(R.string.response_status)) { code = it.trim() }
                    }
                    1 -> {
                        Gap(14)
                        if (expired) BodyText(headers, dim = true)
                        else {
                            Entry(headers, Modifier.gutter().fillMaxWidth(), uiText(R.string.headers_one_per_line), true) {
                                headers = it
                            }
                            Note(uiText(R.string.host_and_length_are_calculated_automatically))
                        }
                    }
                    2 -> {
                        Section(if (!replay && !request) uiText(R.string.upstream_response_body) else uiText(R.string.original_body), m.type().take(18)) {
                            Pill(
                                if (expanded) uiText(R.string.collapse) else uiText(R.string.expand),
                                if (expanded) Glyph.ChevronUp else Glyph.ChevronDown,
                            ) {
                                expanded = !expanded
                            }
                        }
                        if (expanded) BodyText(raw?.ifEmpty { uiText(R.string.empty_body_b) } ?: uiText(R.string.binary_or_compressed_data))
                        Gap(6)
                        when {
                            raw == null -> Note(uiText(R.string.original_binary_body_preserved_text_editing), true)
                            expired -> {
                                Section(uiText(R.string.unsent_edits))
                                BodyText(body, dim = true)
                            }
                            else -> {
                                HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 50.dp), 5) {
                                    Label(uiText(R.string.edit_body), Modifier.weight(1f), 15, bold = true)
                                    if (isJson)
                                        Pill(
                                            if (valid) uiText(R.string.valid_json) else uiText(R.string.invalid_json),
                                            if (valid) Glyph.CircleCheck else Glyph.CircleX,
                                            if (valid) Green else Danger,
                                        )
                                    Pill(uiText(R.string.full_screen), Glyph.Maximize2) { full = true }
                                    Pill(uiText(R.string.restore), Glyph.RotateCcw) { body = raw }
                                }
                                CodeBox(body, original = raw) { body = it }
                                if (!replay) Notice(uiText(R.string.original_b_edited_b, raw.toByteArray().size, body.toByteArray().size) +
                                    if (isJson) (if (valid) uiText(R.string.editor_valid_json) else uiText(R.string.editor_invalid_json)) else "",
                                    if (valid) Tone.GREEN else Tone.GOLD, if (valid) Glyph.CircleCheck else Glyph.TriangleAlert)
                            }
                        }
                    }
                }
            }
            Gap(20)
            if (expired) Note(uiText(R.string.exchange_expired_edits_remain_available_for))
            else {
                if (replay) {
                    DividerLine(false)
                    Gap(12)
                    Section(uiText(R.string.preview_edits), if (changed) uiText(R.string.modified) else uiText(R.string.unchanged))
                    val before = m.str("Method") + " " + m.str("URL")
                    val after = "$method $url"
                    ChangePreview(uiText(R.string.editor_original_request), before, after, true)
                    ChangePreview(uiText(R.string.replay), after, before, false)
                }
                if (raw != null && body != raw) {
                    val first = raw.commonPrefixWith(body).count { it == '\n' } + 1
                    Label(
                        uiText(R.string.body_changed_from_b_to_b, raw.toByteArray().size, body.toByteArray().size, first),
                        Modifier.gutter(),
                        14,
                        bold = true,
                    )
                }
                if (headers != originalHeaders) Note(uiText(R.string.headers_changed, prefix))
                Note(
                    when {
                        replay -> uiText(R.string.uses_axiomcaps_current_network_connection_the)
                        request -> uiText(R.string.allow_to_send_to_the_server)
                        else -> uiText(R.string.the_response_goes_to_the_original)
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
        Note(if (form) uiText(R.string.over_form_fields_edit_the_body) else uiText(R.string.over_query_parameters_edit_the_url))
        return
    }
    val label = if (form) uiText(R.string.form) else uiText(R.string.parameters)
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
            Entry(pair.decode(pair.name), Modifier.weight(1f), uiText(R.string.name, label), keyboardOptions = keyboard) {
                save(i, pair.rename(it))
            }
            Entry(pair.decode(pair.value), Modifier.weight(1.1f), uiText(R.string.value, label), keyboardOptions = keyboard) {
                save(i, pair.replaceValue(it))
            }
            TinyButton(Glyph.CircleMinus, uiText(R.string.editor_delete, label), Muted, 36, 20) {
                save(i, null)
            }
        }
    }
    Box(Modifier.padding(horizontal = 10.dp)) {
        Link(if (form) uiText(R.string.add_form_parameter) else uiText(R.string.add_parameter), icon = Glyph.Plus) { save(pairs.size, "=") }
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
    destination: RepeaterDestination? = null, send: () -> Unit,
) {
    val target = review.report.getString("URL").toUri()
    val demo = target.host.equals("demo.axiomcap.invalid", true) && target.port == -1
    val origin = originalUrl?.toUri()
    val changed = origin != null && (!origin.scheme.equals(target.scheme, true) ||
        !origin.encodedAuthority.equals(target.encodedAuthority, true))
    Confirm(
        if (origin == null) uiText(R.string.send_new_request) else uiText(R.string.replay_request),
        if (demo) uiText(R.string.processed_locally_without_network_access)
            else if (origin == null) uiText(R.string.this_request_will_be_sent_from)
            else uiText(R.string.the_server_will_receive_another_request),
        uiText(R.string.editor_send_new_request), close,
        preview = {
            if (destination != null) {
                Label(uiText(R.string.save_to, destination.title), size = 15, bold = true, lines = 2)
                Label(destination.detail, size = 13, color = if (destination.warning) Gold else Muted)
            }
            Label("${target.scheme}://${target.encodedAuthority}", color = if (changed) Danger else Ink,
                size = 16, mono = true, bold = true)
            if (changed) Label(uiText(R.string.target_changed_check_that_cookies_authentication), color = Danger)
            val path = target.encodedPath.orEmpty().ifEmpty { "/" } +
                target.encodedQuery?.let { "?$it" }.orEmpty()
            Label(review.report.getString("Method") + "  " + path, size = 15, mono = true)
            Label(uiText(R.string.body_b, review.report.getInt("Bytes")), size = 13, color = Muted)
            EvictionWarning(review.report)
        }, accept = send,
    )
}

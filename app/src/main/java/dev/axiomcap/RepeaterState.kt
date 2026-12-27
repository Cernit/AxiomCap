package dev.axiomcap

import androidx.compose.runtime.*
import java.util.UUID
import kotlinx.coroutines.*

internal const val REPEATER_LIMIT = 12
private const val MAX_EDITOR_BYTES = 256 * 1024
private val inProgressStates = setOf("发送中", "等待上游", "等待请求", "等待响应")

internal data class RepeaterSource(val session: String, val id: String) {
    fun matches(row: Json) = row.str("Session") == session && row.str("ID") == id
}

internal fun Json.isReplay() = str("Parent").isNotEmpty() || str("Source") == "重发器"
internal fun Json.repeaterWorkspace() = if (optBoolean("RepeaterTemporary")) "" else str("Session")

// A timeline belongs to one tab, not to an endpoint. Two copies of the
// same original may be edited and sent independently.
internal data class RepeaterTimeline(
    val session: String, val group: String, val source: String, val rows: List<Json>,
) {
    val latest get() = rows.last()
}

internal fun repeaterTimelines(rows: List<Json>, workspace: String): List<RepeaterTimeline> =
    rows.asSequence().filter {
        it.repeaterWorkspace() == workspace && it.str("RepeaterID").isNotBlank() && it.repeaterCandidate()
    }.groupBy { it.str("Session") to it.str("RepeaterID") }.map { (key, newestFirst) ->
        val latest = newestFirst.first()
        val source = latest.str("Parent").ifEmpty { latest.str("ID") }
        RepeaterTimeline(key.first, key.second, source, newestFirst.asReversed().filter {
            it.str("Parent").ifEmpty { it.str("ID") } == source
        })
    }

private fun Json.canEditInRepeater() = optBoolean("CanReplay") && !optBoolean("ReadOnly") && optBoolean("RepeaterEditable")

private fun Json.httpVersion() = when (str("Protocol").substringAfter('/')) {
    "3", "3.0" -> "HTTP/3"
    "2", "2.0" -> "HTTP/2"
    else -> "HTTP/1.1"
}

// Summaries label the picker. Open a tab from fresh detail only, and let
// the engine revalidate permissions before it accepts each change.
internal fun Json.repeaterCandidate(): Boolean {
    if (ticket() || str("State") in inProgressStates) return false
    val request = optJSONObject("Request")
    return if (request == null) optBoolean("CanReplay") || optBoolean("IsHTTP") && str("Method").isNotEmpty()
    else request.str("URL").let { it.startsWith("https://", true) || it.startsWith("http://", true) }
}

internal fun Json.repeaterRequest() = RepeaterRequest(
    getString("Method"), getString("URL"), headers(), body().text(),
)

private fun Json.readOnlyRequest() =
    RepeaterRequest(str("Method"), str("URL").substringBefore('?').substringBefore('#'), body = null)

private const val ARCHIVE_REASON = "这条记录仅保留在会话存档中。"

private fun Json.repeaterReason(): String = when (val reason = str("RepeaterUnavailable")) {
    "closed_history" -> ARCHIVE_REASON
    "non_loopback" -> "重发器仅向本机开发接口发送请求。支持的地址为 127.0.0.1 和 [::1]。"
    "read_only_source" -> "此记录来自只读采集，无法在重发器中编辑。"
    "imported_session" -> "导入会话仅供查看。"
    "in_progress" -> "请求仍在进行中。"
    "no_request" -> "没有可用的请求。"
    "incomplete_request" -> "请求正文不完整或超过 64 KiB。"
    "protocol_upgrade" -> "不支持 WebSocket 或协议升级请求。"
    "unsupported_scope" -> "此来源不支持重放。"
    "" -> "此记录仅支持查看请求和响应。"
    else -> reason.trimEnd('。') + "。"
}

internal enum class RequestPart(val title: String) {
    PARAMETERS("参数"), HEADERS("请求头"), BODY("正文"), RAW("原文"),
}

internal class RepeaterTab(
    val number: Int,
    source: RepeaterSource?,
    val version: String,
    original: RepeaterRequest,
    initial: RepeaterRequest,
    name: String = "",
    val editable: Boolean = true,
    history: List<String> = emptyList(),
    dirty: Boolean = false,
    val workspace: String = source?.session.orEmpty(),
    val group: String = UUID.randomUUID().toString().replace("-", "").take(24),
    val timelineOnly: Boolean = false,
    val archiveOnly: Boolean = false,
    val readOnlyReason: String = "",
) {
    var source by mutableStateOf(source)
        private set
    var original by mutableStateOf(original)
        private set
    var name by mutableStateOf(name)
    var request by mutableStateOf(initial)
        private set
    var part by mutableStateOf(RequestPart.PARAMETERS)
        private set
    var raw by mutableStateOf<String?>(null)
        private set
    var scheme by mutableStateOf(initial.scheme)
        private set
    var revision by mutableIntStateOf(0)
        private set
    private var baseline by mutableIntStateOf(if (dirty) -1 else 0)
    private var sent by mutableIntStateOf(if (editable && history.isNotEmpty()) 0 else -1)
    val hasUnsentEdits get() = revision != baseline && revision != sent
    val modifiedSinceSend get() = sent >= 0 && revision != sent

    // Keep IDs here. Message bytes are read from the working set or the
    // selected archive. Copies of the same original have separate histories.
    var runs by mutableStateOf(history)
        private set
    var position by mutableIntStateOf(if (editable || timelineOnly || history.isEmpty()) history.lastIndex else 0)
        private set
    val result get() = runs.getOrNull(position)
    val displayId get() = result ?: source?.id?.takeUnless { sending }
    val showingSource get() = editable && result == null && displayId != null
    var response by mutableStateOf(false)
    var issue by mutableStateOf("")
    var sending by mutableStateOf(false)
        private set
    var operation by mutableStateOf("")
        private set
    var canceling by mutableStateOf(false)
    val title get() = name.ifBlank {
        if (request.url.isBlank()) "新请求" else request.path.substringBefore('?').takeUnless { it == "/" }
            ?: request.authority.substringAfterLast('@')
    }

    private fun fits(vararg fields: String): Boolean {
        // Three bytes per UTF-16 code unit is the worst case. Avoid copying
        // all fields on every keystroke when the total is well below the cap.
        val chars = fields.sumOf { it.length.toLong() }
        if (chars <= MAX_EDITOR_BYTES / 3 ||
            chars <= MAX_EDITOR_BYTES && fields.sumOf { it.toByteArray().size } <= MAX_EDITOR_BYTES) return true
        issue = "编辑内容超过 256 KiB，已保留上次输入。发送时请求头和正文各限 64 KiB。"
        return false
    }

    // Reject a paste before the text field retains the oversized value
    // or moves its cursor. Keep the same limit for non-UI edits below.
    fun acceptsCode(text: String): Boolean = editable && when (part) {
        RequestPart.RAW -> fits(text)
        RequestPart.HEADERS -> fits(request.method, request.url, text, request.body.orEmpty())
        RequestPart.BODY -> request.body != null && fits(request.method, request.url, request.headers, text)
        RequestPart.PARAMETERS -> false
    }

    fun edit(next: RepeaterRequest) {
        if (!editable || !fits(next.method, next.url, next.headers, next.body.orEmpty())) return
        request = next
        scheme = next.scheme
        revision++
        issue = ""
    }

    fun editRaw(text: String, protocol: String = scheme) {
        if (!editable || !fits(text)) return
        raw = text
        scheme = protocol
        revision++
        issue = ""
    }

    fun current(): RepeaterRequest {
        val text = raw ?: return request
        if (request.url.isNotEmpty() && scheme == request.scheme && text == request.raw(version)) return request
        return parseRepeaterRequest(text, scheme, version)
    }

    fun select(next: RequestPart) {
        if (!editable || next == part) return
        issue = ""
        if (next == RequestPart.RAW) {
            if (request.body == null) {
                issue = "二进制正文将按原始字节保留，请在参数和请求头中编辑。"
                return
            }
            if (request.url.isNotEmpty() && (!request.url.startsWith("$scheme://", true) ||
                    request.authority.isBlank() || '#' in request.url)) {
                issue = "请先填写完整的 HTTP(S) 网址，或清空地址后粘贴原文。"
                return
            }
            val message = request.raw(version)
            if (!fits(message)) return
            raw = message
        } else if (part == RequestPart.RAW) {
            // Returning from an untouched raw view must not rewrite fields.
            if (raw != request.raw(version) || scheme != request.scheme) {
                try {
                    request = current()
                } catch (e: IllegalArgumentException) {
                    issue = e.message.orEmpty()
                    return
                }
            }
            raw = null
        }
        part = next
    }

    fun restore(value: RepeaterRequest) {
        if (!editable) return
        request = value
        scheme = value.scheme
        raw = null
        part = RequestPart.PARAMETERS
        revision++
        response = false
        issue = ""
    }

    fun reset() {
        restore(original)
        baseline = revision
    }

    fun show(index: Int) {
        if (index !in runs.indices) return
        position = index
        response = true
    }

    fun copyAs(next: Int) = RepeaterTab(next, source, version, original, request,
        name = if (name.isBlank()) "" else name.take(28) + " 副本",
        editable = editable, history = if (editable) emptyList() else runs, workspace = workspace,
        timelineOnly = timelineOnly, archiveOnly = archiveOnly, readOnlyReason = readOnlyReason).also {
        it.raw = raw
        it.scheme = scheme
        it.part = part
        if (hasUnsentEdits || request != original || raw?.let { text -> text != original.raw(version) } == true) it.revision++
        if (!editable) it.position = position
    }

    fun begin() {
        sending = true
        issue = ""
    }

    fun submitted(review: RepeaterReview) {
        operation = review.preview.report.getString("operationId")
    }

    fun accepted(review: RepeaterReview, id: String) {
        if (source == null) {
            source = RepeaterSource(review.preview.report.getString("Session"), id)
            original = review.request
        }
        sent = review.revision
        runs = (runs + id).takeLast(500)
        position = runs.lastIndex
        if (sent == revision) {
            request = review.request
            scheme = request.scheme
            response = true
        }
    }

    fun finish() {
        sending = false
        canceling = false
        operation = ""
    }
}

internal class RepeaterReview(
    val owner: RepeaterTab, val row: Json?, val request: RepeaterRequest,
    val preview: ReviewedReplay, val revision: Int,
) {
    var submitted = false
}

// Unsent edits belong only to live tabs. The request list remembers source IDs
// and reconstructs completed timelines from the session's own records.
internal class RepeaterState(private val app: CapApp) {
    val tabs = mutableStateListOf<RepeaterTab>()
    private val sources = RepeaterSources(app)

    val archive = RepeaterArchive(app)
    val records get() = archive.records
    fun entries() = repeaterEntries(records, workspace, visibleTabs, sources.links(workspace))

    fun refreshArchive(retry: Boolean = false) {
        archive.load(workspace, sources.links(workspace), retry)
    }

    fun openHistory(id: String) {
        choose(id)
        overview()
    }

    fun overview() {
        active = null
    }

    // Empty means a temporary workspace. A tab's own destination never
    // changes as the user navigates or starts another capture.
    var workspace by mutableStateOf("")
        private set
    private var lastContext: String? = null
    private val currentSession get() = app.session.takeIf { app.debug || app.reviewing }
        ?: app.analysisSource.takeIf { id -> id.isNotBlank() && app.rows.any { it.str("Session") == id } }.orEmpty()
    private val lastTab = mutableMapOf<String, Int>()
    val visibleTabs get() = tabs.filter { it.workspace == workspace }
    var active by mutableStateOf<RepeaterTab?>(null)
        private set
    private var next = 1
    val full get() = tabs.size >= REPEATER_LIMIT

    fun enter() {
        val current = currentSession
        when {
            app.filterSession.isNotBlank() -> openHistory(app.filterSession)
            app.tab == WorkspaceTab.ANALYSIS && app.analysisSource.isNotBlank() -> choose(app.analysisSource)
            current.isNotBlank() && current != lastContext -> choose(current)
            workspace.isNotEmpty() && workspace != current && app.rows.none { it.str("Session") == workspace } &&
                app.saved.none { it.session == workspace } && active == null -> choose(current)
        }
        lastContext = current
    }

    fun choose(session: String) {
        val temporary = app.rows.any { it.str("Session") == session && it.optBoolean("RepeaterTemporary") }
        workspace = if (temporary) "" else session
        refreshArchive()
        lastContext = currentSession
        active = visibleTabs.let { visible ->
            visible.find { it.number == lastTab[workspace] } ?: visible.lastOrNull()
        }
    }

    fun select(tab: RepeaterTab) {
        if (tab !in tabs) return
        if (workspace != tab.workspace) {
            workspace = tab.workspace
            refreshArchive()
        }
        lastContext = currentSession
        active = tab
        lastTab[workspace] = tab.number
    }

    private fun add(create: (Int) -> RepeaterTab): Boolean {
        if (full) {
            app.message = "最多打开 $REPEATER_LIMIT 个重发标签，请先关闭一个。"
            return false
        }
        val tab = create(next++)
        tabs.add(tab)
        select(tab)
        return true
    }

    fun blank(): Boolean {
        val request = RepeaterRequest()
        return add { RepeaterTab(it, null, "HTTP/1.1", request, request, workspace = workspace) }
    }

    private fun relatedHistory(source: RepeaterSource, row: Json) = listOf(source.id) +
        replayFamily(records, row, includeOriginal = true).filterNot(source::matches)
            .sortedBy { it.optLong("At") }.map { it.str("ID") }

    fun open(x: Json, initial: RepeaterRequest? = null): Boolean {
        val source = RepeaterSource(x.str("Session"), x.str("ID"))
        if (!x.repeaterCandidate() || x.isNull("Request") || app.rows.none(source::matches)) {
            app.message = "请求已移出或无法查看，请重新选择。"
            return false
        }
        val editable = x.canEditInRepeater()
        if (!editable && initial != null) {
            app.message = "此来源只支持查看原记录和历史响应，无法带入编辑内容。"
            return false
        }
        val request = x.getJSONObject("Request")
        val original = if (editable) request.repeaterRequest() else request.readOnlyRequest()
        val history = if (editable) emptyList() else relatedHistory(source, x)
        val destination = x.repeaterWorkspace()
        return add {
            val tab = RepeaterTab(it, source, x.httpVersion(), original, initial ?: original, editable = editable, history = history,
                dirty = initial != null && initial != original, workspace = destination,
                readOnlyReason = if (editable) "" else x.repeaterReason())
            sources.add(destination, RepeaterLink(source.id, tab.group))
            tab
        }
    }

    fun openArchived(row: Json, timeline: RepeaterTimeline? = null): Boolean {
        val ref = RepeaterSource(row.str("Session"), row.str("ID"))
        check(row.archiveOnly && ref.session == workspace && records.any { it === row }) { "存档已变化，请重新选择。" }
        val group = timeline?.group ?: sources.links(workspace).first { it.id == ref.id }.group
        val request = RepeaterRequest(row.str("Method"), row.str("Origin") + row.str("Path"), body = null)
        val history = timeline?.rows?.map { it.str("ID") } ?: relatedHistory(ref, row)
        return add { RepeaterTab(it, ref, row.httpVersion(), request, request, editable = false, history = history,
            workspace = workspace, group = group, timelineOnly = timeline != null,
            archiveOnly = true, readOnlyReason = ARCHIVE_REASON) }
    }

    suspend fun resume(timeline: RepeaterTimeline): Boolean {
        val session = timeline.session
        fun existing() = tabs.find { it.source?.session == session && it.group == timeline.group }
        existing()?.let { select(it); return true }
        if (timeline.latest.archiveOnly) return openArchived(timeline.latest, timeline)
        val latest = timeline.latest.str("ID")
        val source = RepeaterSource(session, timeline.source)
        val hasSource = app.rows.any(source::matches)
        val (base, last) = withContext(Dispatchers.Default) {
            val sent = localDetail(latest)
            val origin = if (hasSource && latest != source.id) localDetail(source.id) else sent
            origin to sent
        }
        check(last.str("Session") == session && last.str("RepeaterID") == timeline.group &&
            last.repeaterWorkspace() == workspace && last.repeaterCandidate() &&
            app.rows.any { it.str("ID") == latest && it.str("Session") == session }) { "发送记录已变化，请重新选择。" }
        existing()?.let { select(it); return true }
        val history = timeline.rows.map { it.str("ID") }
        // Never substitute another source for an evicted or read-only one.
        if (!source.matches(base) || !base.canEditInRepeater() || !last.canEditInRepeater() ||
            app.rows.none(source::matches)) {
            val reason = when {
                records.any { it.archiveOnly && source.matches(it) } -> "原请求已存档，可从标签菜单查看。"
                !source.matches(base) || app.rows.none(source::matches) -> "原请求已移出内存。"
                !base.canEditInRepeater() -> base.repeaterReason()
                else -> last.repeaterReason()
            }
            val preview = last.getJSONObject("Request").readOnlyRequest()
            return add { RepeaterTab(it, RepeaterSource(session, latest), last.httpVersion(), preview, preview,
                editable = false, history = history, workspace = workspace, group = timeline.group,
                timelineOnly = true, readOnlyReason = reason) }
        }
        val original = base.getJSONObject("Request").repeaterRequest()
        val request = last.getJSONObject("Request").repeaterRequest()
        return add { RepeaterTab(it, source, base.httpVersion(), original, request,
            history = history, workspace = workspace, group = timeline.group) }
    }

    fun duplicate(tab: RepeaterTab) = add { tab.copyAs(it) }

    fun close(tab: RepeaterTab) {
        val index = visibleTabs.indexOf(tab)
        if (!tabs.remove(tab)) return
        if (lastTab[tab.workspace] == tab.number) lastTab.remove(tab.workspace)
        if (active === tab) {
            val remaining = visibleTabs
            active = remaining.getOrNull(minOf(index, remaining.lastIndex))
        }
    }

    fun retain(rows: List<Json>) {
        if (tabs.isEmpty()) return
        val removed = tabs.filter { tab ->
            !tab.archiveOnly && tab.source?.let { source -> rows.none(source::matches) } == true
        }
        if (active in removed && app.tab == WorkspaceTab.REPEATER) {
            app.message = "原记录已移出，关联的重发标签已关闭。"
        }
        removed.forEach(::close)
    }

    fun forget(session: String) {
        sources.forget(session)
        tabs.filter { it.source?.session == session || it.workspace == session }.forEach(::close)
        if (workspace == session) choose(app.session.takeUnless { it == session }.orEmpty())
    }

    private fun row(tab: RepeaterTab): Json? = tab.source?.let { source ->
        checkNotNull(app.rows.find(source::matches)) { "原记录已移出内存，请重新选择。" }
    }

    suspend fun review(tab: RepeaterTab): RepeaterReview {
        check(tab in tabs && tab.editable && !tab.sending) { "此标签当前无法发送。" }
        val row = row(tab)
        val revision = tab.revision
        val request = tab.current()
        return withContext(Dispatchers.Default) {
            val edit = request.build(tab, row)
            val preview = ReviewedReplay(edit, Bridge.invoke("replayPreview", *tab.args(row), "Edit" to edit))
            RepeaterReview(tab, row, request, preview, revision)
        }
    }

    fun send(tab: RepeaterTab, review: RepeaterReview) {
        if (tab !in tabs || !tab.editable || tab.sending || review.submitted) return
        if (tab !== review.owner || tab.revision != review.revision || (tab.source == null) != (review.row == null) ||
            review.row != null && tab.source?.matches(review.row) != true) {
            tab.issue = "请求已变化，请重新确认。"
            return
        }
        review.submitted = true
        tab.begin()
        // A change of tab or rotation must never resubmit or lose a commit.
        app.tasks.launch {
            try {
                val preview = review.preview
                val id = withContext(Dispatchers.Default) {
                    val reply = Bridge.invoke("replay", *tab.args(review.row),
                        "Token" to preview.report.getString("operationId"), "Edit" to preview.edit)
                    reply.getString("ID")
                }
                tab.submitted(review)
                // Publish the newly allocated root before binding to it. An
                // older, still in-flight delta must not prune a brand new tab.
                app.refresh()
                tab.accepted(review, id)
                retain(app.rows)
                val token = tab.operation
                // Receipts outlive evicted children. Poll the original ID only,
                // even after losing a response or stopping the wait.
                val outcome = withTimeoutOrNull(50_000) {
                    var result = receipt(token)
                    while (result == "executing") {
                        delay(350)
                        result = receipt(token)
                    }
                    result
                }
                app.refresh()
                if (outcome != "succeeded" && app.rows.none { it.str("ID") == id && it.str("State") == "重放失败" })
                    tab.issue = mutationMessage("outcome_unknown")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tab.issue = if (tab.operation.isNotBlank()) mutationMessage("outcome_unknown")
                    else mutationMessage(e.message ?: "无法重发请求")
            } finally {
                tab.finish()
            }
        }
    }

    private suspend fun receipt(token: String) = withContext(Dispatchers.Default) {
        Bridge.invoke("operations_get", "Read" to json("operationId" to token)).getString("state")
    }

    fun cancel(tab: RepeaterTab) {
        val token = tab.operation
        if (token.isEmpty() || tab.canceling) return
        tab.canceling = true
        app.tasks.launch {
            try {
                withContext(Dispatchers.Default) { Bridge.invoke("replayCancel", "Token" to token) }
            } catch (e: IllegalStateException) {
                // Completion can win the race. Its receipt is authoritative.
                if (tab.operation == token && e.message != "not_found") {
                    tab.canceling = false
                    tab.issue = mutationMessage(e.message.orEmpty())
                }
            }
        }
    }
}

private fun RepeaterTab.args(row: Json?): Array<out Pair<String, Any?>> {
    val tab = "RepeaterID" to group
    return when {
        row != null -> arrayOf(*row.trafficArgs(), "Action" to "repeater", tab)
        workspace.isNotEmpty() -> arrayOf("Session" to workspace, "Action" to "composeInSession", tab)
        else -> arrayOf("Action" to "compose", tab)
    }
}

private fun RepeaterRequest.build(tab: RepeaterTab, row: Json?): Json {
    val fields = json("Method" to method, "URL" to url, "Headers" to headers, "Body" to body.orEmpty(), "Code" to "")
    return Bridge.invoke("editorBuild", *tab.args(row), "Read" to fields)
}

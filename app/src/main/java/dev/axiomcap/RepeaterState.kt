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
        val ordered = newestFirst.asReversed()
        val source = ordered.first().str("Parent").ifEmpty { ordered.first().str("ID") }
        RepeaterTimeline(key.first, key.second, source, ordered)
    }

private fun Json.httpVersion() = when (str("Protocol").substringAfter('/')) {
    "3", "3.0" -> "HTTP/3"
    "2", "2.0" -> "HTTP/2"
    else -> "HTTP/1.1"
}

// Summaries label the picker. Open a tab from fresh detail or disk archive,
// and let the engine validate the HTTP request before each send.
internal fun Json.repeaterCandidate(): Boolean {
    if (ticket() || str("State") in inProgressStates) return false
    if (optInt("Code") == 101 || str("Application") == "WebSocket") return false
    val request = optJSONObject("Request")
    return if (request == null) optBoolean("CanReplay") || optBoolean("IsHTTP") && str("Method").isNotEmpty()
    else request.str("URL").let { it.startsWith("https://", true) || it.startsWith("http://", true) }
}

internal fun Json.repeaterRequest(archived: Boolean = false): RepeaterRequest {
    val partial = optBoolean("Partial") || optLong("Size") > body().size
    val text = body().text()
    return RepeaterRequest(
        getString("Method"), getString("URL"), headers(),
        if ((partial || archived) && text == null) "" else text,
    )
}

internal enum class RequestPart(private val titleRes: Int) {
    PARAMETERS(R.string.parameters), HEADERS(R.string.request_headers), BODY(R.string.body), RAW(R.string.repeaterstate_raw);

    val title get() = uiText(titleRes)
}

internal class RepeaterTab(
    val number: Int,
    source: RepeaterSource?,
    val version: String,
    original: RepeaterRequest,
    initial: RepeaterRequest,
    name: String = "",
    history: List<String> = emptyList(),
    dirty: Boolean = false,
    val workspace: String = source?.session.orEmpty(),
    val group: String = UUID.randomUUID().toString().replace("-", "").take(24),
    val archivedSource: Boolean = false,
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
    var revision by mutableIntStateOf(if (dirty) 1 else 0)
        private set
    private var baseline by mutableIntStateOf(0)
    private var sent by mutableIntStateOf(if (history.isNotEmpty()) 0 else -1)
    val hasUnsentEdits get() = revision != baseline && revision != sent
    val modifiedSinceSend get() = sent >= 0 && revision != sent

    // Keep IDs here. Message bytes are read from the working set or the
    // selected archive. Copies of the same original have separate histories.
    var runs by mutableStateOf(history)
        private set
    var position by mutableIntStateOf(history.lastIndex)
        private set
    val result get() = runs.getOrNull(position)
    val displayId get() = result ?: source?.id?.takeUnless { sending }
    val showingSource get() = result == null && displayId != null
    var response by mutableStateOf(false)
    var issue by mutableStateOf("")
    var sending by mutableStateOf(false)
        private set
    var operation by mutableStateOf("")
        private set
    var canceling by mutableStateOf(false)
    val title get() = name.ifBlank {
        if (request.url.isBlank()) uiText(R.string.new_request) else request.path.substringBefore('?').takeUnless { it == "/" }
            ?: request.authority.substringAfterLast('@')
    }

    private fun fits(vararg fields: String): Boolean {
        // Three bytes per UTF-16 code unit is the worst case. Avoid copying
        // all fields on every keystroke when the total is well below the cap.
        val chars = fields.sumOf { it.length.toLong() }
        if (chars <= MAX_EDITOR_BYTES / 3 ||
            chars <= MAX_EDITOR_BYTES && fields.sumOf { it.toByteArray().size } <= MAX_EDITOR_BYTES) return true
        issue = uiText(R.string.edit_exceeds_kib_previous_input_kept)
        return false
    }

    // Reject a paste before the text field retains the oversized value
    // or moves its cursor. Keep the same limit for non-UI edits below.
    fun acceptsCode(text: String): Boolean = when (part) {
        RequestPart.RAW -> fits(text)
        RequestPart.HEADERS -> fits(request.method, request.url, text, request.body.orEmpty())
        RequestPart.BODY -> request.body != null && fits(request.method, request.url, request.headers, text)
        RequestPart.PARAMETERS -> false
    }

    fun edit(next: RepeaterRequest) {
        if (!fits(next.method, next.url, next.headers, next.body.orEmpty())) return
        request = next
        scheme = next.scheme
        revision++
        issue = ""
    }

    fun editRaw(text: String, protocol: String = scheme) {
        if (!fits(text)) return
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
        if (next == part) return
        issue = ""
        if (next == RequestPart.RAW) {
            if (request.body == null) {
                issue = uiText(R.string.original_binary_bytes_preserved_edit_parameters)
                return
            }
            if (request.url.isNotEmpty() && (!request.url.startsWith("$scheme://", true) ||
                    request.authority.isBlank() || '#' in request.url)) {
                issue = uiText(R.string.repeaterstate_enter_a_full_http_s_url)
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
        request = value
        scheme = value.scheme
        raw = null
        part = RequestPart.PARAMETERS
        revision++
        response = false
        issue = ""
    }

    internal fun restoreDisplay(page: RequestPart, text: String?, protocol: String, index: Int, showResponse: Boolean) {
        part = page
        raw = text
        scheme = protocol
        position = index.coerceIn(-1, runs.lastIndex)
        response = showResponse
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
        name = if (name.isBlank()) "" else name.take(28) + uiText(R.string.repeaterstate_copy),
        workspace = workspace, archivedSource = archivedSource).also {
        it.raw = raw
        it.scheme = scheme
        it.part = part
        if (hasUnsentEdits || request != original || raw?.let { text -> text != original.raw(version) } == true) it.revision++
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
    val owner: RepeaterTab, val source: RepeaterSource?, val row: Json?, val request: RepeaterRequest,
    val preview: ReviewedReplay, val revision: Int,
) {
    var submitted = false
}

// The request list reconstructs completed timelines from the session’s own records.
internal class RepeaterState(private val app: CapApp) {
    val tabs = mutableStateListOf<RepeaterTab>()
    private val sources = RepeaterSources(app)

    val archive = RepeaterArchive(app)
    val records get() = archive.records
    fun entries() = repeaterEntries(records, workspace, visibleTabs, sources.links(workspace))

    fun refreshArchive(retry: Boolean = false) {
        archive.load(workspace, sources.links(workspace), retry)
    }

    fun overview() {
        active = null
        lastTab.remove(workspace)
    }

    // UI selection follows the session book. The immutable destination on
    // each tab is still used by work that is already in progress.
    val workspace get() = app.personalSession.let { id ->
        if (id.isNotEmpty() && app.rows.any { it.str("Session") == id && it.optBoolean("RepeaterTemporary") }) "" else id
    }
    private val lastTab = mutableStateMapOf<String, Int>()
    val visibleTabs get() = tabs.filter { it.workspace == workspace }
    var active by mutableStateOf<RepeaterTab?>(null)
        private set
    private var next = 1
    val full get() = tabs.size >= REPEATER_LIMIT

    fun focusedGroup(id: String) = tabs.find { it.workspace == id && it.number == lastTab[id] }?.group

    fun restoreTabs(id: String, drafts: List<Json>, originals: Map<String, RepeaterRequest>, focused: String): List<Json> {
        val waiting = drafts.filter { data ->
            val ref = data.str("source")
            when {
                tabs.any { it.workspace == id && it.group == data.str("group") } -> false
                full || ref.isNotEmpty() && ref !in originals -> true
                else -> {
                    val original = originals[ref] ?: RepeaterRequest()
                    tabs.add(data.restoreTab(next++, id, original))
                    false
                }
            }
        }
        tabs.find { it.workspace == id && it.group == focused }?.let { lastTab[id] = it.number }
        return waiting
    }

    fun bind() {
        refreshArchive()
        active = visibleTabs.find { it.number == lastTab[workspace] }
    }

    fun select(tab: RepeaterTab) {
        if (tab !in tabs) return
        if (workspace != tab.workspace) app.book.select(tab.workspace)
        active = tab
        lastTab[workspace] = tab.number
    }

    private fun add(create: (Int) -> RepeaterTab): Boolean {
        if (full) {
            app.message = uiText(R.string.limit_of_tabs_reached_close_one, REPEATER_LIMIT)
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

    fun open(x: Json, initial: RepeaterRequest? = null): Boolean {
        val source = RepeaterSource(x.str("Session"), x.str("ID"))
        val archived = x.optLong("RowVersion") < 0 && app.storedStatus(source.session) != null
        if (!x.repeaterCandidate() || x.isNull("Request") || !archived && app.rows.none(source::matches)) {
            app.message = uiText(R.string.request_unavailable_select_again)
            return false
        }
        val request = x.getJSONObject("Request")
        val original = request.repeaterRequest(archived = archived)
        val destination = x.repeaterWorkspace()
        return add {
            val tab = RepeaterTab(it, source, x.httpVersion(), original, initial ?: original,
                dirty = initial != null && initial != original, workspace = destination, archivedSource = archived)
            sources.add(destination, RepeaterLink(source.id, tab.group))
            tab
        }
    }

    suspend fun openArchived(row: Json, timeline: RepeaterTimeline? = null): Boolean {
        val ref = RepeaterSource(row.str("Session"), row.str("ID"))
        check(row.archiveOnly && ref.session == workspace && records.any { it === row }) { uiText(R.string.archive_changed_select_again) }
        val group = timeline?.group ?: sources.links(workspace).first { it.id == ref.id }.group
        fun existing() = tabs.find { it.workspace == workspace && it.group == group }
        existing()?.let { select(it); return true }
        val sourceId = timeline?.source ?: ref.id
        val sourceRow = if (sourceId != ref.id) records.find { it.str("Session") == ref.session && it.str("ID") == sourceId } else null
        val (base, last) = withContext(Dispatchers.IO) {
            val detail = app.recordings.read("recordDetail", ref.session, "ID" to ref.id,
                "Rev" to row.getLong("Offset"), "Action" to "view").getJSONObject("Row")
            val origin = when {
                sourceRow == null -> detail
                sourceRow.archiveOnly -> app.recordings.read("recordDetail", ref.session, "ID" to sourceId,
                    "Rev" to sourceRow.getLong("Offset"), "Action" to "view").getJSONObject("Row")
                else -> localDetail(sourceId)
            }
            origin to detail
        }
        check(ref.matches(last) && ref.session == workspace && records.any { it === row } && !last.isNull("Request")) {
            uiText(R.string.archive_changed_select_again)
        }
        existing()?.let { select(it); return true }
        val liveOrigin = sourceRow != null && !sourceRow.archiveOnly &&
            app.rows.any { it.str("Session") == ref.session && it.str("ID") == sourceId }
        val original = base.optJSONObject("Request")?.repeaterRequest(archived = !liveOrigin)
            ?: last.getJSONObject("Request").repeaterRequest(archived = !liveOrigin)
        val request = last.getJSONObject("Request").repeaterRequest(archived = !liveOrigin)
        val history = timeline?.rows?.map { it.str("ID") }.orEmpty()
        val tabSource = if (sourceRow != null) RepeaterSource(ref.session, sourceId) else ref
        return add {
            RepeaterTab(it, tabSource, last.httpVersion(), original, request, history = history,
                workspace = workspace, group = group, archivedSource = !liveOrigin)
        }
    }

    suspend fun resume(timeline: RepeaterTimeline): Boolean {
        val session = timeline.session
        fun existing() = tabs.find { it.source?.session == session && it.group == timeline.group }
        existing()?.let { select(it); return true }
        if (timeline.latest.archiveOnly) return openArchived(timeline.latest, timeline)
        val latest = timeline.latest.str("ID")
        val source = RepeaterSource(session, timeline.source)
        val liveSource = app.rows.any(source::matches)
        val archivedSource = if (liveSource) null else records.find { it.archiveOnly && source.matches(it) }
        val (base, last) = withContext(Dispatchers.IO) {
            val sent = localDetail(latest)
            val origin = when {
                liveSource && latest != source.id -> localDetail(source.id)
                archivedSource != null -> app.recordings.read("recordDetail", session,
                    "ID" to source.id, "Rev" to archivedSource.getLong("Offset"), "Action" to "view").getJSONObject("Row")
                else -> sent
            }
            origin to sent
        }
        check(last.str("Session") == session && last.str("RepeaterID") == timeline.group &&
            last.repeaterWorkspace() == workspace && last.repeaterCandidate() &&
            app.rows.any { it.str("ID") == latest && it.str("Session") == session }) { uiText(R.string.send_history_changed_select_again) }
        existing()?.let { select(it); return true }
        val history = timeline.rows.map { it.str("ID") }
        val archivedOrigin = archivedSource != null
        val original = base.optJSONObject("Request")?.repeaterRequest(archived = archivedOrigin)
            ?: last.getJSONObject("Request").repeaterRequest(archived = archivedOrigin)
        val request = last.getJSONObject("Request").repeaterRequest(archived = archivedOrigin)
        val tabSource = if (liveSource || archivedOrigin) source else RepeaterSource(session, latest)
        return add {
            RepeaterTab(it, tabSource, last.httpVersion(), original, request,
                history = history, workspace = workspace, group = timeline.group, archivedSource = archivedOrigin)
        }
    }

    fun duplicate(tab: RepeaterTab) = add { tab.copyAs(it) }

    fun close(tab: RepeaterTab) {
        val index = visibleTabs.indexOf(tab)
        if (!tabs.remove(tab)) return
        if (lastTab[tab.workspace] == tab.number) lastTab.remove(tab.workspace)
        if (active === tab) {
            val remaining = visibleTabs
            active = remaining.getOrNull(minOf(index, remaining.lastIndex))
            active?.let { lastTab[workspace] = it.number }
        }
    }

    fun retain(rows: List<Json>) {
        if (tabs.isEmpty()) return
        val removed = tabs.filter { tab ->
            val source = tab.source ?: return@filter false
            rows.none(source::matches) && app.storedStatus(source.session) == null
        }
        if (active in removed && app.tab == WorkspaceTab.REPEATER) {
            app.message = uiText(R.string.original_record_removed_linked_repeater_tabs)
        }
        removed.forEach(::close)
    }

    fun forget(session: String) {
        sources.forget(session)
        tabs.filter { it.source?.session == session || it.workspace == session }.forEach(::close)
        lastTab.remove(session)
    }

    private fun row(tab: RepeaterTab): Json? {
        val source = tab.source ?: return null
        app.rows.find(source::matches)?.let { return it }
        if (tab.archivedSource && app.storedStatus(source.session) != null) return null
        error(uiText(R.string.repeaterstate_original_record_no_longer_in_memory))
    }

    suspend fun review(tab: RepeaterTab): RepeaterReview {
        check(tab in tabs && !tab.sending) { uiText(R.string.this_tab_cant_send_right_now) }
        val row = row(tab)
        val source = tab.source
        val revision = tab.revision
        val request = tab.current()
        return withContext(Dispatchers.Default) {
            val edit = request.build(tab, row)
            val preview = ReviewedReplay(edit, Bridge.invoke("replayPreview", *tab.args(row), "Edit" to edit))
            RepeaterReview(tab, source, row, request, preview, revision)
        }
    }

    fun send(tab: RepeaterTab, review: RepeaterReview) {
        if (tab !in tabs || tab.sending || review.submitted) return
        if (tab !== review.owner || tab.revision != review.revision || tab.source != review.source ||
            review.row != null && tab.source?.matches(review.row) != true) {
            tab.issue = uiText(R.string.request_changed_confirm_again)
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
                    else mutationMessage(e.message ?: uiText(R.string.cant_resend_request))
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

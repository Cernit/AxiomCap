package dev.axiomcap

import androidx.compose.runtime.*
import androidx.core.content.edit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import org.json.JSONArray

// The service owns CapApp.session. Only this class selects what the user is looking at.
// A physical recording remains the unit of reads, writes, deletion and export.
internal class SessionBook(private val app: CapApp) {
    private val journal by lazy { SessionJournal(app) }
    private val prefs by lazy { app.getSharedPreferences("session_book", 0) }
    private val views = mutableMapOf<String, SessionView>()
    var nameRevision by mutableIntStateOf(0)
        private set
    private var choice by mutableStateOf<String?>(null)
    private var generation = 0L
    var loading by mutableStateOf(false)
        private set
    var issue by mutableStateOf("")
        private set
    var continuing by mutableStateOf("")
        private set
    val id get() = choice ?: app.session
    val viewingCapture get() = id.isNotEmpty() && id == app.session
    val backgroundCapture get() = app.debug && !viewingCapture
    val current get() = view(id)

    fun view(id: String) = views.getOrPut(id) { SessionView() }

    fun name(id: String): String {
        // Compose observes the revision, including renames of sibling rounds.
        nameRevision
        return prefs.getString("name.${family(id)}", "").orEmpty()
    }

    fun rename(id: String, title: String) {
        val key = family(id)
        val value = title.trim().take(48)
        prefs.edit { putString("name.$key", value) }
        nameRevision++
    }

    fun family(id: String) = prefs.getString("family.$id", null) ?: id
    fun round(id: String) = prefs.getInt("round.$id", 1)
    fun siblings(id: String): List<String> {
        val key = family(id)
        return (app.saved.map { it.session } + app.rows.map { it.str("Session") } + app.session + id).distinct()
            .filter { it.isNotEmpty() && family(it) == key }.sortedBy(::round)
    }

    // The manager can show a draft badge without opening every encrypted
    // journal. Never cache editor fields, query terms or record IDs here.
    fun draftCount(id: String): Int {
        val view = views[id]
        if (id.isNotEmpty() && (view == null || view.unreadable)) return prefs.getInt("drafts.$id", 0)
        return app.repeater.tabs.count { it.workspace == id && it.hasUnsentEdits } +
            view?.waiting.orEmpty().count { it.optBoolean("dirty") }
    }

    fun continueFrom(id: String) {
        if (id.isEmpty() || id != this.id || app.debug || app.busy) return
        continuing = id
        app.tab = WorkspaceTab.CAPTURE
    }

    fun cancelContinuation() { continuing = "" }

    // The engine assigns a real, memory-only ID to the temporary workspace
    // when it first has a record. Make it visible in the other local tabs too.
    fun bindTemporary() {
        if (app.tab != WorkspaceTab.REPEATER || id.isNotEmpty()) return
        val temp = app.rows.firstOrNull { it.optBoolean("RepeaterTemporary") }?.str("Session") ?: return
        if (temp.isNotEmpty()) select(temp, WorkspaceTab.REPEATER)
    }

    fun started(id: String, previous: String, remote: Boolean) {
        if (previous.isNotEmpty()) {
            val key = family(previous)
            val next = maxOf(prefs.getInt("last.$key", 1), round(previous)) + 1
            prefs.edit {
                putString("family.$id", key)
                putInt("round.$id", next)
                putInt("last.$key", next)
            }
            nameRevision++
        }
        continuing = ""
        view(id).setup = app.captureSetup
        recordRules(id)
        watch(id)
        // Background launches should not pull the reader out of another session.
        if (!remote) select(id, WorkspaceTab.CAPTURE)
        else if (choice.isNullOrEmpty()) select(id, WorkspaceTab.CAPTURE.takeIf { app.tab.inSession })
    }

    // Store the last local tab separately from global tools and rules.
    fun select(id: String, page: WorkspaceTab? = null) {
        generation++
        loading = false
        issue = ""
        continuing = ""
        val changed = id != this.id
        if (changed) {
            app.selected = ""
            app.recordWindow = null
        }
        choice = id
        app.repeater.bind()
        if (page != null) app.tab = page
        rememberSelection()
    }

    fun followCapture() {
        select(app.session)
        choice = null
    }

    private fun rememberSelection() {
        val saved = id.takeIf { it.isNotEmpty() && app.storedStatus(it) != null }
        prefs.edit { putString("selected", saved) }
    }

    fun cancelOpen() {
        generation++
        loading = false
        issue = ""
    }

    suspend fun open(id: String, target: WorkspaceTab? = null, onOpened: () -> Unit = {}) {
        val ticket = ++generation
        loading = true
        issue = ""
        try {
            if (id.isNotEmpty()) app.loadSession(id)
            if (ticket != generation) return
            check(id.isEmpty() || id == app.session || app.storedStatus(id) != null ||
                app.rows.any { it.str("Session") == id }) { "会话已移除，请重新选择。" }
            val view = view(id)
            if (app.storedStatus(id) != null && view.writer == null) {
                try {
                    val data = journal.read(id)
                    if (ticket != generation) return
                    if (data != null) {
                        view.restore(data)
                        app.personalLists.restore(id, data.getJSONObject("filter"))
                    }
                    view.unreadable = false
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (ticket != generation) return
                    view.unreadable = true
                    app.message = "无法读取工作现场，已保留原文件。"
                }
            }
            if (view.waiting.isNotEmpty()) {
                val originals = readOriginals(id, view.waiting)
                if (ticket != generation) return
                view.waiting = app.repeater.restoreTabs(id, view.waiting, originals, view.focus)
            }
            select(id, target ?: view.page)
            watch(id)
            onOpened()
            restoreSearch(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (ticket == generation) {
                issue = e.message ?: "无法打开会话"
                app.message = issue
            }
        } finally {
            if (ticket == generation) loading = false
        }
    }

    suspend fun restoreLast() {
        if (generation != 0L || app.openQueue != 0 || app.debug || app.tab != WorkspaceTab.CAPTURE) return
        val last = prefs.getString("selected", null) ?: return
        if (app.saved.any { it.session == last }) open(last)
    }

    private suspend fun restoreSearch(id: String) {
        val text = app.filter.text?.takeIf { it.stale } ?: return
        try {
            val result = text.query.search(app)
            if (this.id == id && app.filter.text === text) app.filter = app.filter.copy(text = result)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (this.id == id && app.filter.text === text) app.message = "全文搜索未恢复，请重新搜索。"
        }
    }

    private suspend fun readOriginals(id: String, tabs: List<Json>): Map<String, RepeaterRequest> =
        withContext(Dispatchers.IO) {
            val result = mutableMapOf<String, RepeaterRequest>()
            for (ref in tabs.map { it.str("source") }.filter(String::isNotBlank).distinct()) {
                try {
                    val detail = app.readRecord(id, ref)
                    if (detail.str("Session") == id && detail.str("ID") == ref)
                        result[ref] = detail.getJSONObject("Request").repeaterRequest(archived = true)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Keep this draft pending and restore the rest. */ }
            }
            result
        }

    fun recordRules(id: String = app.session) {
        if (id.isBlank()) return
        val view = view(id)
        val snapshot = app.ruleSnapshot()
        val last = view.snapshots.lastOrNull()
        if (last == null || last.str("items") != snapshot.str("items") ||
            last.str("extensions") != snapshot.str("extensions") || last.str("rules") != snapshot.str("rules")) {
            view.snapshots = view.snapshots + snapshot
        }
    }

    // One serialized writer per opened recording. A navigation change cannot
    // redirect a delayed write or a background completion to the new selection.
    fun watch(id: String) {
        if (id.isEmpty() || app.storedStatus(id) == null) return
        val view = view(id)
        if (view.writer != null || view.unreadable) return
        view.writer = app.tasks.launch {
            snapshotFlow {
                val data = view.snapshot(app, id)
                data.toString() to data.getJSONArray("tabs").objects().count { it.optBoolean("dirty") }
            }.flowOn(Dispatchers.Default).conflate().collect { (data, count) ->
                try {
                    journal.write(id, data)
                    if (prefs.getInt("drafts.$id", 0) != count) prefs.edit { putInt("drafts.$id", count) }
                    view.writeFailed = false
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (!view.writeFailed) app.message = "工作现场保存失败，草稿暂存于内存。"
                    view.writeFailed = true
                }
                delay(250)
            }
        }
    }

    suspend fun forget(id: String) {
        val key = family(id)
        val others = siblings(id) - id
        cancelOpen()
        nameRevision++
        views.remove(id)?.writer?.cancelAndJoin()
        journal.delete(id)
        prefs.edit {
            remove("drafts.$id")
            remove("family.$id")
            remove("round.$id")
            if (others.isEmpty()) {
                remove("name.$key")
                remove("last.$key")
            }
            if (prefs.getString("selected", null) == id) remove("selected")
        }
        if (this.id == id) select(app.session.takeUnless { it == id }.orEmpty(),
            if (app.tab == WorkspaceTab.HISTORY) WorkspaceTab.HISTORY else WorkspaceTab.CAPTURE)
        if (continuing == id) continuing = ""
    }
}

internal class SessionView {
    var page by mutableStateOf(WorkspaceTab.CAPTURE)
    var writer: Job? = null
    var writeFailed by mutableStateOf(false)
    var unreadable by mutableStateOf(false)
    var setup by mutableStateOf<Setup?>(null)
    var snapshots by mutableStateOf(emptyList<Json>())
    var scroll by mutableStateOf(0 to 0)
    var waiting by mutableStateOf(emptyList<Json>())
    var focus = ""
    var analysisTab by mutableStateOf(AnalysisTab.SITES)
    val analysis = AnalysisView()
    var timeline by mutableStateOf(true)

    fun snapshot(app: CapApp, id: String): Json {
        val tabs = app.repeater.tabs.filter { it.workspace == id }
        return json(
            "version" to 1, "tab" to page.name, "analysis" to analysis.snapshot(),
            "analysisTab" to analysisTab.name, "timeline" to timeline,
            "filter" to app.personalLists.snapshot(id), "row" to scroll.first, "offset" to scroll.second,
            "setup" to setup?.let { json("apps" to it.apps.selection(), "backend" to it.backend, "https" to it.https) },
            "rules" to JSONArray(snapshots), "tabs" to JSONArray(tabs.map { it.draft() } + waiting),
            "focus" to (app.repeater.focusedGroup(id) ?: focus.takeIf { waiting.isNotEmpty() }),
        )
    }

    fun restore(data: Json) {
        page = WorkspaceTab.entries.find { it.name == data.str("tab") && it.inSession } ?: WorkspaceTab.CAPTURE
        analysisTab = AnalysisTab.entries.find { it.name == data.str("analysisTab") } ?: AnalysisTab.SITES
        timeline = data.optBoolean("timeline", true)
        scroll = data.optInt("row").coerceAtLeast(0) to data.optInt("offset").coerceAtLeast(0)
        setup = data.optJSONObject("setup")?.let {
            Setup(it.getString("backend"), it.getJSONObject("apps").selection(), it.optBoolean("https"))
        }
        snapshots = data.optJSONArray("rules")?.objects().orEmpty()
        analysis.restore(data.getJSONObject("analysis"))
        waiting = data.optJSONArray("tabs")?.objects().orEmpty()
        focus = data.str("focus")
    }
}

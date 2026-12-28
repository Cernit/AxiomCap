package dev.axiomcap

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable

internal enum class WorkspacePage(val modal: Boolean = false) {
    MORE(true), METHOD(true), TARGET(true), CERTIFICATE(true), UNPIN(true), OPTIONS(true), IMPORT(true),
    SEARCH(true), EXPORT(true), SESSION(true), MARKS(true), SOURCES(true), PRACTICE(true), QUESTIONS(true), NO_SESSION(true),
    RULE_SNAPSHOT(true), NOTIFICATIONS(true), NEW_CAPTURE(true), PROTOBUF(true),
    RULE_GROUPS, FIND, GUIDE, FILTER, SELECT, TAGS, SITES, CHECKS, DIAGNOSIS, SCOPE, MESSAGES, TIMELINE,
    COMPARE, REPLAY_HISTORY, DECODER, RECORDED_REPLAYS, PRACTICE_RECORDS, REMOTE, OPEN_SOURCE, PACKETS,
}

@Stable
internal class WorkspaceNavigator(
    val app: CapApp,
    val extensions: ExtensionState,
    restored: List<WorkspacePage> = emptyList(),
) {
    var previousTab = WorkspaceTab.CAPTURE
    var recording by mutableStateOf("")
    var stack by mutableStateOf(restored)
        private set

    val page get() = stack.lastOrNull()
    val practicing get() = WorkspacePage.PRACTICE in stack
    val history get() = app.browsingArchive
    val hasCapture get() = app.book.continuing.isEmpty() && app.book.viewingCapture && (app.debug || app.reviewing || app.storedStatus(app.session) != null)
    val active get() = page != null || extensions.active || app.selected.isNotEmpty()

    fun push(next: WorkspacePage) {
        if (page != next) stack = stack + next
    }

    fun back() {
        if (page == WorkspacePage.PRACTICE) app.leavePractice()
        if (stack.isNotEmpty()) stack = stack.dropLast(1)
    }

    fun reset() {
        app.leavePractice()
        stack = emptyList()
        extensions.reset()
    }

    fun navigate(tab: WorkspaceTab) {
        if (app.tab == WorkspaceTab.HISTORY || app.book.loading) app.book.cancelOpen()
        if (tab == WorkspaceTab.HISTORY && app.tab != tab) previousTab = app.tab
        reset()
        app.tab = tab
        if (tab == WorkspaceTab.REPEATER) {
            app.book.bindTemporary()
            app.repeater.refreshArchive()
        }
    }

    fun sessions() = navigate(WorkspaceTab.HISTORY)

    fun closeSessions() = navigate(previousTab)

    fun switchSession(id: String, tab: WorkspaceTab? = null) {
        app.work { app.book.open(id, tab, ::reset) }
    }

    fun compareRounds(previous: String, id: String) {
        app.work {
            app.book.open(id, WorkspaceTab.ANALYSIS) {
                reset()
                val view = app.book.view(id)
                view.analysisTab = AnalysisTab.COMPARE
                with(view.analysis) {
                    archived = null
                    route = null
                    trace = null
                    visiting = null
                    compareMode = 2
                    sessions = previous to id
                }
            }
        }
    }

    fun openRepeater(record: Json, initial: RepeaterRequest? = null) {
        fun openTab() {
            if (!app.repeater.open(record, initial)) return
            app.selected = ""
            navigate(WorkspaceTab.REPEATER)
        }
        val id = record.str("Session")
        if (id == app.personalSession) openTab()
        else app.work {
            app.book.open(id) {
                reset()
                openTab()
            }
        }
    }

    fun openRepeaterSession(id: String) = switchSession(id, WorkspaceTab.REPEATER)

    fun rules(tab: RuleTab) {
        navigate(WorkspaceTab.RULES)
        app.ruleTab = tab
        if (tab == RuleTab.GUARD) app.guardTab = 0
    }

    fun tools(tab: ToolsTab) {
        navigate(WorkspaceTab.TOOLS)
        app.toolsTab = tab
    }

    fun analysis(tab: AnalysisTab) {
        navigate(WorkspaceTab.ANALYSIS)
        app.analysisTab = tab
    }

    fun list(filter: RecordFilter, category: Int = 0) {
        if (practicing) {
            app.filter = filter
            app.category = category
            push(WorkspacePage.PRACTICE_RECORDS)
            return
        }
        val id = app.viewedSession
        reset()
        app.showRecords(id, filter, category)
    }

    private fun sessionPage(next: WorkspacePage) {
        if (app.viewedSession.isEmpty()) push(WorkspacePage.NO_SESSION)
        else push(next)
    }

    fun launch(feature: Feature) {
        if (page == WorkspacePage.FIND || page == WorkspacePage.MORE ||
            page == WorkspacePage.SESSION || page == WorkspacePage.NO_SESSION) back()
        app.recentFeatures = (listOf(feature) + (app.recentFeatures - feature)).take(4)
        when (feature) {
            Feature.HTTPS -> push(WorkspacePage.CERTIFICATE)
            Feature.UNPIN -> push(WorkspacePage.UNPIN)
            Feature.METHOD -> push(WorkspacePage.METHOD)
            Feature.GUIDE -> {
                push(WorkspacePage.METHOD)
                push(WorkspacePage.GUIDE)
            }
            Feature.OPTIONS -> push(WorkspacePage.OPTIONS)
            Feature.TARGET -> push(if (hasCapture) WorkspacePage.SESSION else WorkspacePage.TARGET)
            Feature.NEW -> if (app.debug) push(WorkspacePage.NEW_CAPTURE) else {
                reset()
                app.newCapture()
            }
            Feature.SCOPE -> push(WorkspacePage.SCOPE)
            Feature.SEARCH, Feature.FILTER, Feature.SELECT -> {
                navigate(WorkspaceTab.CAPTURE)
                sessionPage(when (feature) {
                    Feature.SEARCH -> WorkspacePage.SEARCH
                    Feature.FILTER -> WorkspacePage.FILTER
                    else -> WorkspacePage.SELECT
                })
            }
            Feature.RANK, Feature.TIMELINE -> {
                app.timelineMode = feature == Feature.TIMELINE
                sessionPage(WorkspacePage.TIMELINE)
            }
            Feature.SITES -> analysis(AnalysisTab.SITES)
            Feature.PRACTICE -> {
                navigate(WorkspaceTab.ANALYSIS)
                push(WorkspacePage.PRACTICE)
            }
            Feature.DATA -> analysis(AnalysisTab.DATA)
            Feature.OPERATIONS -> analysis(AnalysisTab.OPERATIONS)
            Feature.CHECKS -> push(WorkspacePage.CHECKS)
            Feature.DIAGNOSIS -> sessionPage(WorkspacePage.DIAGNOSIS)
            Feature.MESSAGES -> sessionPage(WorkspacePage.MESSAGES)
            Feature.COMPARE -> sessionPage(WorkspacePage.COMPARE)
            Feature.BREAKPOINTS -> rules(RuleTab.BREAKPOINTS)
            Feature.REWRITES -> rules(RuleTab.REWRITES)
            Feature.INTERCEPT -> rules(RuleTab.INTERCEPT)
            Feature.GUARD -> rules(RuleTab.GUARD)
            Feature.QUICK -> extensions.quickRewrite()
            Feature.SCRIPT -> extensions.create("js")
            Feature.ORDER -> extensions.order()
            Feature.REPEATER -> navigate(WorkspaceTab.REPEATER)
            Feature.REPLAY_HISTORY -> push(WorkspacePage.REPLAY_HISTORY)
            Feature.WEAK -> extensions.bundled("weak-network")
            Feature.MOCK -> extensions.bundled("local-mock")
            Feature.JSON -> extensions.bundled("json-tools")
            Feature.DECODER -> push(WorkspacePage.DECODER)
            Feature.REMOTE -> push(WorkspacePage.REMOTE)
            Feature.OPEN_SOURCE -> push(WorkspacePage.OPEN_SOURCE)
            Feature.PROTOBUF -> push(WorkspacePage.PROTOBUF)
            Feature.LIBRARY -> tools(ToolsTab.CATALOG)
            Feature.INSTALLED -> tools(ToolsTab.INSTALLED)
            Feature.IMPORT_PLUGIN -> extensions.importPlugin()
            Feature.PLUGIN_TOOLS -> extensions.tools()
            Feature.IMPORT -> push(WorkspacePage.IMPORT)
            Feature.EXPORT -> sessionPage(WorkspacePage.EXPORT)
            Feature.HISTORY -> navigate(WorkspaceTab.HISTORY)
        }
    }
}

@Composable
internal fun rememberWorkspaceNavigator(app: CapApp): WorkspaceNavigator {
    val extensions = rememberExtensions(app)
    return rememberSaveable(saver = listSaver(
        save = { nav: WorkspaceNavigator -> listOf(nav.recording, nav.previousTab.name) + nav.stack.map { it.name } },
        restore = { saved ->
            val stack = saved.drop(2).mapNotNull { name ->
                WorkspacePage.entries.find { it.name == name }
            }
            // A process restart has no temporary engine or underlying analysis.
            WorkspaceNavigator(app, extensions, if (app.practice != null) stack
                else stack.takeWhile { it != WorkspacePage.PRACTICE }).apply {
                recording = saved[0]
                previousTab = WorkspaceTab.entries.find { it.name == saved[1] } ?: app.book.current.page
            }
        },
    )) { WorkspaceNavigator(app, extensions) }
}

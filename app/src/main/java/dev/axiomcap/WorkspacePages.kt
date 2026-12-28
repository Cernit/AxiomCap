package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

private fun Modifier.covered(hidden: Boolean) = if (hidden) clearAndSetSemantics {} else this

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkspacePages(nav: WorkspaceNavigator, change: (String) -> Unit, edit: (Json) -> Unit) {
    val app = nav.app
    val pages = rememberSaveableStateHolder()
    val preview = app.selected.isNotEmpty()
    val overlay = nav.stack.lastOrNull { !it.modal && it != WorkspacePage.ARCHIVE_ANALYSIS }
    val covered = preview || nav.extensions.fullScreen
    // Keep the original list composed under record and filter pages.
    // A notification can change the workspace without dismissing a system permission request.
    Box(Modifier.fillMaxSize().covered(covered || overlay != null || nav.archive)) {
        if (nav.history) {
            // Suspend the list for the entire archive analysis visit. Recreating
            // its back handler on exit from practice would cover the analysis one.
            key(app.filterSession) {
                val history = rememberSaveableStateHolder()
                if (!nav.archive) history.SaveableStateProvider("history") { HistoryRecords(nav) }
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f)) {
                    pages.SaveableStateProvider(app.tab.name) {
                        when (app.tab) {
                            WorkspaceTab.CAPTURE -> Traffic(nav, change)
                            WorkspaceTab.ANALYSIS -> SessionAnalysis(nav)
                            WorkspaceTab.REPEATER -> RepeaterPage(nav)
                            WorkspaceTab.RULES -> Rules(nav, change, edit)
                            WorkspaceTab.TOOLS -> Tools(nav)
                            WorkspaceTab.HISTORY -> Sessions(nav)
                        }
                    }
                }
                if (app.remote.state.port != 0 || app.remote.reconnecting) RemoteIndicator(nav)
                if (app.pending.isNotEmpty() &&
                    (app.tab != WorkspaceTab.RULES || app.ruleTab != RuleTab.BREAKPOINTS)
                ) PendingLink(app) { id ->
                    if (nav.practicing) nav.reset()
                    app.selected = id
                }
                // Give search results the space above the keyboard. Pending breakpoints
                // remain actionable even while the user is typing.
                if (!WindowInsets.isImeVisible) WorkspaceNavigation(app, nav::navigate)
            }
        }
    }
    if (nav.archive) {
        Surface(Modifier.fillMaxSize().covered(covered || overlay != null)) { SessionAnalysis(nav, archive = true) }
    }
    if (overlay != null) Surface(Modifier.fillMaxSize().covered(covered)) {
        when (overlay) {
            WorkspacePage.FIND -> FindFeature(app, nav::back, nav::launch)
            WorkspacePage.GUIDE ->
                CaptureMethodGuide(
                    app.methodSetup.capabilities, app.debug, app.rootCoverage,
                    app.rootCheckFor("debug")?.coverage, nav::back,
                )
            WorkspacePage.FILTER -> FilterPage(app, nav::back)
            WorkspacePage.TAGS -> TagPage(app, app.viewedRows, null, nav::back, statistics = true) {
                nav.list(RecordFilter(tags = it))
            }
            WorkspacePage.SELECT -> SelectRecords(app, nav::back)
            WorkspacePage.SITES -> SiteMapPage(app, nav::back) { nav.list(app.filter, app.category) }
            WorkspacePage.CHECKS -> PassivePage(app, nav::back)
            WorkspacePage.RECORDED_REPLAYS -> RecordingRows(app, nav.recording, "replay", nav::back)
            WorkspacePage.PRACTICE_RECORDS -> Page("练习记录", nav::back) { RecordList(nav) }
            WorkspacePage.PACKETS -> PacketBrowser(app, nav.recording, nav::back)
            WorkspacePage.DIAGNOSIS -> DiagnosisPage(nav)
            WorkspacePage.SCOPE -> TargetScopePage(app, nav::back) {
                nav.list(app.filter.copy(inScope = true, paused = false), if (app.category == 2) 0 else app.category)
            }
            WorkspacePage.MESSAGES -> MessageHistoryPage(app, nav::back)
            WorkspacePage.TIMELINE -> TimelinePage(app, nav::back) { nav.list(app.filter, app.category) }
            WorkspacePage.COMPARE -> RecordComparer(app, null, showTiming = !nav.archive && app.tab != WorkspaceTab.ANALYSIS,
                action = { QuestionLink(nav) }, close = nav::back)
            WorkspacePage.REPLAY_HISTORY -> ReplayHistoryPage(nav)
            WorkspacePage.REMOTE -> RemotePage(app, nav::back)
            WorkspacePage.OPEN_SOURCE -> OpenSourcePage(nav::back)
            WorkspacePage.DECODER -> DecoderPage(null, nav::back)
            else -> Unit
        }
    }
    ExtensionFlow(nav.extensions)
    if (preview) Surface(Modifier.fillMaxSize(), color = Color.Transparent) {
        Detail(app, { nav.push(WorkspacePage.CERTIFICATE) }, edit, { x, initial -> nav.openRepeater(x, initial) }) { id, criteria ->
            if (nav.practicing) {
                app.practice?.let { visit ->
                    visit.sessions.firstOrNull { it.id == id }?.practice?.let(visit::select)
                }
                nav.list(criteria)
            } else {
                nav.reset()
                app.showRecords(id, criteria)
            }
        }
    }
}

@Composable
internal fun WorkspaceSheets(nav: WorkspaceNavigator) {
    val app = nav.app
    val close = nav::back
    var leaving by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(leaving, app.debug, app.busy) {
        if (leaving && !app.busy) {
            leaving = false
            if (!app.debug) app.newCapture()
        }
    }
    if (WorkspacePage.METHOD in nav.stack) {
        // The guide covers the picker. Drop transient picker state once the user exits both.
        val picker = rememberSaveableStateHolder()
        if (nav.page == WorkspacePage.METHOD) picker.SaveableStateProvider("method") {
            CaptureMethodSheet(app, compare = { nav.push(WorkspacePage.GUIDE) }, close)
        }
    }
    when (nav.page) {
        WorkspacePage.MORE -> MoreSheet(app, close, nav::launch) {
            close()
            nav.push(WorkspacePage.FIND)
        }
        WorkspacePage.TARGET -> CaptureTargetPicker(app, close)
        WorkspacePage.CERTIFICATE -> CertificateSheet(app, close)
        WorkspacePage.UNPIN -> UnpinSheet(app, close)
        WorkspacePage.OPTIONS -> CaptureOptions(nav, close)
        WorkspacePage.IMPORT -> ImportSheet(app) { nav.reset() }
        WorkspacePage.PROTOBUF -> ProtoLibrarySheet(app.protoLibrary, close)
        WorkspacePage.SEARCH -> TextSearchSheet(app, app.filter.text, close) {
            app.filter = app.filter.copy(text = it, paused = false)
            close()
        }
        WorkspacePage.EXPORT -> {
            val session = app.viewedSession
            val all = nav.archive || !nav.history && app.tab == WorkspaceTab.ANALYSIS
            if (app.sessionSelection) SessionListExport(app, all, close)
            else RecordExportSheet(app, session, if (all) app.viewedRows else app.filteredRows, currentList = true, close = close)
        }
        WorkspacePage.SESSION -> CaptureSessionSheet(app, close)
        WorkspacePage.MARKS -> TimePicker(app, close)
        WorkspacePage.SOURCES -> AnalysisSources(nav)
        WorkspacePage.QUESTIONS -> app.practice?.let { PracticeQuestions(it, close) }
        WorkspacePage.NOTIFICATIONS -> NotificationSheet(app, close)
        WorkspacePage.NO_SESSION -> Sheet("选择会话", close) {
            Notice("从历史记录中选择会话，或导入本地文件。")
            Setting("从历史选择", Glyph.History) { nav.navigate(WorkspaceTab.HISTORY) }
            Setting("导入记录", Glyph.FileInput, "HAR · JSON · HTTP") { nav.launch(Feature.IMPORT) }
            Gap(10)
            Act("前往抓包", Modifier.fillMaxWidth().gutter(), icon = Glyph.Activity) { nav.navigate(WorkspaceTab.CAPTURE) }
        }
        WorkspacePage.NEW_CAPTURE -> Confirm(
            "结束当前抓包？",
            "已写入的记录可从「历史」继续查看。" +
                if (app.pending.isNotEmpty()) "仍在等待的 ${app.pending.size} 个断点将终止。" else "",
            "停止并新建", close,
        ) {
            if (!app.busy && app.debug) {
                nav.navigate(WorkspaceTab.CAPTURE)
                leaving = true
                app.stopCapture(confirmed = true)
            }
        }
        else -> Unit
    }
}

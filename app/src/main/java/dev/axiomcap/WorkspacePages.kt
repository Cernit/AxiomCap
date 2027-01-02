package dev.axiomcap

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.FloatingNavigationBarScrim
import io.github.suqi8.coui.kmp.basic.Scaffold
import io.github.suqi8.coui.kmp.basic.Surface
import io.github.suqi8.coui.kmp.effect.LocalMaterialBackdrop
import io.github.suqi8.coui.kmp.effect.MaterialBackdropProvider

internal val LocalWorkspaceBottom = compositionLocalOf { 0.dp }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkspacePages(nav: WorkspaceNavigator, change: (String) -> Unit, edit: (Json) -> Unit) {
    val app = nav.app
    val pages = rememberSaveableStateHolder()
    val preview = app.selected.isNotEmpty()
    val stack = nav.stack.filterNot { it.modal }
    val covered = preview || nav.extensions.fullScreen
    // Keep the original list composed under record and filter pages.
    // A notification can change the workspace without dismissing a system permission request.
    val obscured = covered || stack.isNotEmpty()
    val remote = app.remote.state.port != 0 || app.remote.reconnecting
    val pending = app.pending.isNotEmpty() &&
        (app.tab != WorkspaceTab.RULES || app.ruleTab != RuleTab.BREAKPOINTS)
    val showNav = !WindowInsets.isImeVisible && app.tab != WorkspaceTab.HISTORY
    // The navigation capsule samples only its sibling, never its own drawing layer.
    val blur = android.os.Build.VERSION.SDK_INT >= 31 && LocalView.current.isHardwareAccelerated
    val page = if (blur) rememberGraphicsLayer() else null
    val glass = if (blur) rememberGraphicsLayer() else null
    var pageOrigin by remember { mutableStateOf(Offset.Zero) }
    val recording = if (page == null) Modifier else Modifier
        .onGloballyPositioned { pageOrigin = it.positionInRoot() }
        .drawWithContent {
            page.record { this@drawWithContent.drawContent() }
            drawLayer(page)
        }
    val material = remember(page, glass) {
        if (page == null || glass == null) null else MaterialBackdropProvider { spec, _ ->
            val radius = spec.blurRadiusPx * 0.57735f + 0.5f
            glass.renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
            var origin by mutableStateOf(Offset.Zero)
            Modifier.onGloballyPositioned { origin = it.positionInRoot() }.drawBehind {
                val offset = pageOrigin - origin
                glass.record { translate(offset.x, offset.y) { drawLayer(page) } }
                drawLayer(glass)
                drawRect(spec.layer1, blendMode = spec.mode1)
                drawRect(spec.layer2, blendMode = spec.mode2)
            }
        }
    }
    Scaffold(
        modifier = Modifier.fillMaxSize().behindPage(obscured).retiring(obscured)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
        containerColor = CanvasColor,
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            Box {
                if (showNav) FloatingNavigationBarScrim(Modifier.align(Alignment.BottomCenter), CanvasColor)
                Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))) {
                    if (remote) RemoteIndicator(nav)
                    if (pending) PendingLink(app) { id ->
                        if (nav.practicing) nav.reset()
                        app.selected = id
                    }
                    AnimatedVisibility(
                        visible = showNav,
                        enter = expandVertically(tween(210)) + fadeIn(),
                        exit = shrinkVertically(tween(150)) + fadeOut(tween(120)),
                    ) {
                        CompositionLocalProvider(LocalMaterialBackdrop provides material) {
                            WorkspaceNavigation(app, nav::navigate)
                        }
                    }
                }
            }
        },
    ) { insets ->
        Column(Modifier.fillMaxSize().then(recording).background(CanvasColor)) {
            if (app.book.backgroundCapture && !nav.practicing && app.tab != WorkspaceTab.HISTORY) {
                BackgroundCapture(nav)
            }
            WorkspaceTabs(app.tab, Modifier.fillMaxWidth().weight(1f)) { tab ->
                // Scroll-only screens draw behind the capsule; fixed actions stay above the entire bar.
                val underBar = showNav && !remote && !pending && when (tab) {
                    WorkspaceTab.CAPTURE -> !nav.history && !nav.hasCapture && !app.debug
                    WorkspaceTab.RULES, WorkspaceTab.TOOLS -> true
                    WorkspaceTab.REPEATER -> app.repeater.active == null
                    WorkspaceTab.ANALYSIS -> !nav.practicing && app.analysisTab != AnalysisTab.COMPARE &&
                        with(app.book.current.analysis) { route == null && visiting == null && trace == null && archived == null }
                    else -> false
                }
                val bottom = insets.calculateBottomPadding()
                Box(Modifier.fillMaxSize().consumeWindowInsets(insets).padding(bottom = if (underBar) 0.dp else bottom)) {
                    CompositionLocalProvider(
                        LocalWorkspaceBottom provides if (underBar) bottom else 0.dp,
                        LocalPageActive provides (LocalPageActive.current && !obscured),
                    ) {
                        val key = if (tab.inSession) "${app.personalSession}/${tab.name}" else tab.name
                        pages.SaveableStateProvider(key) {
                            when (tab) {
                                WorkspaceTab.CAPTURE -> if (nav.history) HistoryRecords(nav)
                                    else Traffic(nav, change)
                                WorkspaceTab.ANALYSIS -> SessionAnalysis(nav)
                                WorkspaceTab.REPEATER -> RepeaterPage(nav)
                                WorkspaceTab.RULES -> Rules(nav, edit)
                                WorkspaceTab.TOOLS -> Tools(nav)
                                WorkspaceTab.HISTORY -> Sessions(nav)
                            }
                        }
                    }
                }
            }
        }
    }
    PageStack(stack, covered) { overlay ->
        Surface(Modifier.fillMaxSize().behindPage(covered).retiring(covered).safeDrawingPadding(), color = CanvasColor) {
            when (overlay) {
                WorkspacePage.RULE_GROUPS -> RuleGroupPage(app, nav::back)
                WorkspacePage.FIND -> FindFeature(app, nav::back, nav::launch)
                WorkspacePage.GUIDE ->
                    CaptureMethodGuide(
                        app.methodSetup.capabilities, app.debug, app.rootCoverage,
                        app.rootCheck?.coverage, nav::back,
                    )
                WorkspacePage.FILTER -> FilterPage(app, nav::back)
                WorkspacePage.TAGS -> TagPage(app, app.viewedRows, null, nav::back, statistics = true) {
                    nav.list(RecordFilter(tags = it))
                }
                WorkspacePage.SELECT -> SelectRecords(app, nav::back)
                WorkspacePage.SITES -> SiteMapPage(app, nav::back) { nav.list(app.filter, app.category) }
                WorkspacePage.CHECKS -> PassivePage(app, nav::back)
                WorkspacePage.RECORDED_REPLAYS -> RecordingRows(app, nav.recording, "replay", nav::back)
                WorkspacePage.PRACTICE_RECORDS -> Page(uiText(R.string.practice_records), nav::back) { RecordList(nav) }
                WorkspacePage.PACKETS -> PacketBrowser(app, nav.recording, nav::back)
                WorkspacePage.DIAGNOSIS -> DiagnosisPage(nav)
                WorkspacePage.MESSAGES -> MessageHistoryPage(app, nav::back)
                WorkspacePage.TIMELINE -> TimelinePage(app, nav::back) { nav.list(app.filter, app.category) }
                WorkspacePage.COMPARE -> RecordComparer(app, null, showTiming = app.tab != WorkspaceTab.ANALYSIS,
                    action = { QuestionLink(nav) }, close = nav::back)
                WorkspacePage.REPLAY_HISTORY -> ReplayHistoryPage(nav)
                WorkspacePage.REMOTE -> RemotePage(app, nav::back)
                WorkspacePage.OPEN_SOURCE -> OpenSourcePage(nav::back)
                WorkspacePage.DECODER -> DecoderPage(null, nav::back)
                else -> Unit
            }
        }
    }
    Box(Modifier.safeDrawingPadding()) { ExtensionFlow(nav.extensions) }
    if (preview) Surface(Modifier.fillMaxSize().pageEntrance(distance = 0.72f).safeDrawingPadding(), color = CanvasColor) {
        Detail(app, { nav.push(WorkspacePage.CERTIFICATE) }, edit, nav::openRepeater) { id, criteria ->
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
            val all = app.tab == WorkspaceTab.ANALYSIS
            if (app.sessionSelection) SessionListExport(app, all, close)
            else RecordExportSheet(app, session, if (all) app.viewedRows else app.filteredRows, currentList = true, close = close)
        }
        WorkspacePage.SESSION -> CaptureSessionSheet(app, close)
        WorkspacePage.MARKS -> TimePicker(app, close)
        WorkspacePage.SOURCES -> AnalysisSources(nav)
        WorkspacePage.QUESTIONS -> app.practice?.let { PracticeQuestions(it, close) }
        WorkspacePage.RULE_SNAPSHOT -> RuleSnapshotSheet(app, close)
        WorkspacePage.NOTIFICATIONS -> NotificationSheet(app, close)
        WorkspacePage.NO_SESSION -> Sheet(uiText(R.string.select_session), close) {
            Notice(uiText(R.string.open_a_session_or_import_a))
            GroupCard {
                Setting(Feature.HISTORY.title, Feature.HISTORY.icon) { nav.navigate(WorkspaceTab.HISTORY) }
                DividerLine()
                Setting(uiText(R.string.import_records), Glyph.FileInput, "HAR · JSON · HTTP") { nav.launch(Feature.IMPORT) }
            }
            Gap(10)
            Act(uiText(R.string.go_to_capture), Modifier.fillMaxWidth().gutter(), icon = Glyph.Activity) { nav.navigate(WorkspaceTab.CAPTURE) }
        }
        WorkspacePage.NEW_CAPTURE -> Confirm(
            uiText(R.string.end_this_capture),
            uiText(R.string.saved_records_will_remain_available_in) +
                if (app.pending.isNotEmpty()) uiText(R.string.pending_breakpoints_will_be_canceled, app.pending.size) else "",
            uiText(R.string.stop_and_create), close,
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

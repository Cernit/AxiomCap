package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp

@Composable
internal fun SessionBar(
    nav: WorkspaceNavigator, detail: String = "", back: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit,
) {
    val app = nav.app
    val id = app.personalSession
    val book = app.book
    val empty = id.isEmpty()
    val capturePage = app.tab == WorkspaceTab.CAPTURE
    val live = book.viewingCapture && app.debug
    val title = when {
        empty && app.tab == WorkspaceTab.REPEATER -> uiText(R.string.temporary_workspace)
        empty -> "AxiomCap"
        book.name(id).isNotEmpty() -> book.name(id)
        live -> app.captureSetup.displayName()
        else -> app.sessions().find { it.id == id }?.displayTitle(app::label)
            ?: if (book.viewingCapture) app.captureSetup.displayName() else uiText(R.string.session_id, id.take(6))
    }
    val subtitle = when {
        empty && capturePage -> ""
        empty -> if (app.tab == WorkspaceTab.REPEATER) uiText(R.string.in_memory) else Feature.HISTORY.title
        book.current.unreadable -> uiText(R.string.cant_read_workspace)
        book.current.writeFailed -> uiText(R.string.workspace_unsaved)
        capturePage && book.viewingCapture && app.started > 0 -> stamp(app.started, "MM-dd HH:mm:ss")
        else -> listOf(app.sessionStatus(id), detail)
            .filter(String::isNotEmpty).joinToString(" · ")
    }
    HLine(Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(start = if (back == null) 16.dp else 4.dp, end = 6.dp), 2) {
        if (back != null) TinyButton(Glyph.ArrowLeft, uiText(R.string.back_to_repeater_list), box = 44, onClick = back)
        HLine(Modifier.weight(1f).clickable(role = Role.Button, onClick = nav::sessions)
            .semantics { contentDescription = uiText(R.string.switch_session) }.heightIn(min = 50.dp), 6) {
            if (empty && back == null) BrandIcon()
            Column(Modifier.weight(1f, fill = capturePage), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Label(title, size = if (empty) 20 else 17, bold = true, lines = 1)
                if (subtitle.isNotEmpty()) Label(subtitle, size = 12, color = if (live) Active else Muted, lines = 1)
            }
            if (capturePage) {
                HLine(Modifier.widthIn(max = 104.dp).background(Wash, Soft).padding(horizontal = 8.dp, vertical = 7.dp), 4) {
                    IconLine(Glyph.History, Active, 16)
                    Label(Feature.HISTORY.title, size = 14, color = Active, bold = true, lines = 1)
                }
            } else IconLine(Glyph.ChevronDown, Muted, 17)
        }
        actions()
    }
}

@Composable
internal fun BackgroundCapture(nav: WorkspaceNavigator) {
    val app = nav.app
    val name = app.book.name(app.session).ifEmpty { app.captureSetup.displayName() }
    HLine(Modifier.fillMaxWidth().background(Wash).clickable {
        nav.switchSession(app.session, WorkspaceTab.CAPTURE)
    }.heightIn(min = 44.dp).gutter(), 8) {
        IconLine(Glyph.Activity, Active, 18)
        Label("$name · ${app.captureStatus}", Modifier.weight(1f), 13, Active, lines = 2)
        Label(uiText(R.string.back_to_capture), Modifier.widthIn(max = 136.dp), size = 13, color = Active, bold = true, lines = 2)
    }
}

@Composable
internal fun StoppedActions(nav: WorkspaceNavigator, canCreate: Boolean = true) {
    val app = nav.app
    HLine(Modifier.fillMaxWidth().gutter().padding(vertical = 8.dp), 12) {
        Act(uiText(R.string.export), Modifier.weight(.8f), Style.Alt, icon = Glyph.Share, size = 14) {
            nav.push(WorkspacePage.EXPORT)
        }
        if (canCreate && !app.debug) {
            Act(uiText(R.string.new_session), Modifier.weight(1.3f), enabled = !app.busy, icon = Glyph.Plus,
                size = 14, click = app::newCapture)
        } else {
            Act(uiText(R.string.analyze_session), Modifier.weight(1.3f), icon = Glyph.ChartNoAxesColumn,
                size = 14) { nav.navigate(WorkspaceTab.ANALYSIS) }
        }
    }
}

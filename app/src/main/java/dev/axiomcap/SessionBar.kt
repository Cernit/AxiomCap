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
    val live = book.viewingCapture && app.debug
    val title = when {
        empty && app.tab == WorkspaceTab.REPEATER -> "临时工作区"
        empty -> "AxiomCap"
        book.name(id).isNotEmpty() -> book.name(id)
        live -> app.captureSetup.displayName()
        else -> app.sessions().find { it.id == id }?.displayTitle(app::label)
            ?: if (book.viewingCapture) app.captureSetup.displayName() else "会话 #${id.take(6)}"
    }
    val subtitle = when {
        empty -> if (app.tab == WorkspaceTab.REPEATER) "仅内存" else "会话管理"
        book.current.unreadable -> "工作现场不可读"
        book.current.writeFailed -> "工作现场未保存"
        book.continuing.isNotEmpty() -> "准备下一轮抓包"
        else -> listOf("第 ${book.round(id)} 轮", app.sessionStatus(id), detail)
            .filter(String::isNotEmpty).joinToString(" · ")
    }
    HLine(Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(start = if (back == null) 14.dp else 4.dp, end = 5.dp), 2) {
        if (back != null) TinyButton(Glyph.ArrowLeft, "返回重发列表", box = 44, onClick = back)
        HLine(Modifier.weight(1f).clickable(role = Role.Button, onClick = nav::sessions)
            .semantics { contentDescription = "切换会话" }.heightIn(min = 50.dp), 6) {
            if (empty && back == null) BrandIcon()
            Column(Modifier.weight(1f, false)) {
                Label(title, size = if (empty) 20 else 17, bold = true, lines = 1)
                Label(subtitle, size = 12, color = if (live) Active else Muted, lines = 1)
            }
            IconLine(Glyph.ChevronDown, Muted, 17)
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
        Label("$name · ${app.captureStatus}", Modifier.weight(1f), 13, Active, lines = 1)
        Label("返回抓包", size = 13, color = Active, bold = true)
    }
}

@Composable
internal fun StoppedActions(nav: WorkspaceNavigator, canContinue: Boolean = true) {
    val app = nav.app
    Dock {
        DockAction("导出", Glyph.Share, Modifier.weight(.8f)) { nav.push(WorkspacePage.EXPORT) }
        if (canContinue && !app.debug) {
            DockAction("新建会话", Glyph.Plus, Modifier.weight(1f), enabled = !app.busy, click = app::newCapture)
            Act("继续抓包", Modifier.weight(1.2f), enabled = !app.busy, height = 42, size = 14) {
                app.book.continueFrom(app.personalSession)
            }
        } else {
            Act("分析此会话", Modifier.weight(1.3f), icon = Glyph.ChartNoAxesColumn,
                height = 42, size = 14) { nav.navigate(WorkspaceTab.ANALYSIS) }
        }
    }
}

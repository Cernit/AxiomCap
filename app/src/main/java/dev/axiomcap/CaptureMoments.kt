package dev.axiomcap

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp

internal data class CaptureMoment(val id: String, val label: String, val at: Long)
internal fun Json.asMoment() = CaptureMoment(str("ID"), str("Label"), optLong("At"))
internal fun Json.moments() = optJSONArray("Moments")?.objects().orEmpty().map { it.asMoment() }.sortedBy { it.at }

// Associate a marker with the next displayed row. Markers never become
// selectable HTTP rows and never affect the record navigation order.
internal fun momentPositions(
    records: List<Json>, moments: List<CaptureMoment>, ascending: Boolean,
): Map<Int, List<CaptureMoment>> {
    if (records.isEmpty() || moments.isEmpty()) return emptyMap()
    val ordered = if (ascending) moments else moments.asReversed()
    return ordered.groupBy { marker ->
        var left = 0
        var right = records.size
        while (left < right) {
            val mid = (left + right) ushr 1
            val before = records[mid].optLong("At") < marker.at
            if (before == ascending) left = mid + 1 else right = mid
        }
        left
    }
}

@Composable
internal fun MomentLine(m: CaptureMoment, select: () -> Unit) {
    HLine(Modifier.fillMaxWidth().background(Wash).clickable(onClick = select).gutter().heightIn(min = 40.dp), 8) {
        IconLine(Glyph.Flag, Active, 15)
        Label(m.label, Modifier.weight(1f), size = 13, bold = true, color = Active, lines = 1)
        Label(stamp(m.at, "HH:mm:ss.SSS"), color = Active, mono = true, size = 13)
    }
}

@Composable
internal fun CaptureActions(app: CapApp, open: () -> Unit, stop: () -> Unit) {
    val frozen = app.frozenIds != null
    val compact = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() / fontScale < 355.dp }
    fun icon(glyph: Glyph) = glyph.takeUnless { compact }
    val pauseAction = when {
        app.capturePaused -> "恢复抓包"
        frozen -> "恢复列表"
        else -> "暂停列表"
    }
    val resume = app.capturePaused || frozen
    Dock {
        DockAction(pauseAction, icon(if (resume) Glyph.Play else Glyph.Pause),
            Modifier.weight(1.3f), if (resume) Active else Ink, enabled = !app.busy) {
            if (app.capturePaused) app.capture.togglePause() else app.freezeList()
        }
        DockAction("打标记", icon(Glyph.Flag), Modifier.weight(1f), enabled = !app.busy, click = open)
        DockAction("清屏", icon(Glyph.Eraser), Modifier.weight(1f), enabled = !app.busy) {
            app.clearView()
            app.message = "仅清空显示，重置筛选可恢复记录"
        }
        HLine(
            Modifier.clip(Soft).background(Ink).clickable(!app.busy, role = Role.Button, onClick = stop)
                .heightIn(min = 42.dp).padding(horizontal = 15.dp), 8,
        ) {
            Box(Modifier.size(11.dp).background(if (LocalPalette.current.dark) androidx.compose.ui.graphics.Color(0xffc33d10)
                else Accent, RoundedCornerShape(3.dp)))
            Label("停止", color = Paper, bold = true)
        }
    }
}

internal fun CapApp.launchTarget(id: String) {
    if (!debug || captureSetup.apps.mode != AppMode.INCLUDE || id !in captureSetup.apps.packages) return
    val intent = packageManager.getLaunchIntentForPackage(id)
    if (intent != null) runCatching { startActivity(intent) }.onFailure { message = "无法打开目标应用" }
    else message = "无法打开目标应用"
}

@Composable
internal fun MomentPicker(
    moments: List<CaptureMoment>,
    close: () -> Unit,
    add: ((String) -> Unit)? = null,
    choose: (Long, Long) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    Sheet("时间标记", close) {
        if (add != null) {
            HLine(Modifier.gutter()) {
                Entry(name, Modifier.weight(1f), "如「点击登录」", description = "时间标记名称") {
                    if (it.length <= 60) name = it
                }
                Link("立即标记", Active) { add(name.trim()); close() }
            }
        }
        Note("按请求开始时间筛选，包含所选标记，不含下一标记。清屏只隐藏之前的记录，重置筛选可恢复仍在内存中的内容。")
        InfoRow("所有时间", "清除时间限制", color = Active) { choose(0, 0); close() }
        for (i in moments.indices.reversed()) {
            val m = moments[i]
            Column(Modifier.fillMaxWidth().gutter().padding(top = 8.dp)) {
                HLine {
                    Label(m.label, Modifier.weight(1f), 15, bold = true)
                    Label(stamp(m.at, "HH:mm:ss.SSS"), color = Muted, mono = true, size = 13)
                }
                HLine {
                    Link("从此处开始", Active) { choose(m.at, 0); close() }
                    val next = moments.getOrNull(i + 1)
                    if (next != null && next.at > m.at) Link("到下一标记", Active) { choose(m.at, next.at); close() }
                }
            }
            DividerLine()
        }
    }
}

@Composable
internal fun TimePicker(app: CapApp, close: () -> Unit) {
    val live = app.debug && app.viewedSession == app.session
    MomentPicker(app.viewedMoments, close, if (live) { label -> app.capture.mark(label) } else null) { start, end ->
        app.filter = app.filter.copy(since = start, until = end, paused = false)
        if (live && app.filterSession.isEmpty()) app.frozenIds = null
    }
}

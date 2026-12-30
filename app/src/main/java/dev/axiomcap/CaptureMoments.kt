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
        app.capturePaused -> uiText(R.string.resume_capture)
        frozen -> uiText(R.string.resume_list)
        else -> uiText(R.string.pause_list)
    }
    val resume = app.capturePaused || frozen
    Dock {
        DockAction(pauseAction, icon(if (resume) Glyph.Play else Glyph.Pause),
            Modifier.weight(1.3f), if (resume) Active else Ink, enabled = !app.busy) {
            if (app.capturePaused) app.capture.togglePause() else app.freezeList()
        }
        DockAction(uiText(R.string.add_marker), icon(Glyph.Flag), Modifier.weight(1f), enabled = !app.busy, click = open)
        DockAction(uiText(R.string.clear_screen), icon(Glyph.Eraser), Modifier.weight(1f), enabled = !app.busy) {
            app.clearView()
            app.message = uiText(R.string.hides_records_only_reset_filters_to)
        }
        HLine(
            Modifier.clip(Soft).background(Ink).clickable(!app.busy, role = Role.Button, onClick = stop)
                .heightIn(min = 42.dp).padding(horizontal = 15.dp), 8,
        ) {
            Box(Modifier.size(11.dp).background(if (LocalPalette.current.dark) androidx.compose.ui.graphics.Color(0xffc33d10)
                else Accent, RoundedCornerShape(3.dp)))
            Label(uiText(R.string.stop), color = Paper, bold = true)
        }
    }
}

internal fun CapApp.launchTarget(id: String) {
    if (!debug || captureSetup.apps.mode != AppMode.INCLUDE || id !in captureSetup.apps.packages) return
    val intent = packageManager.getLaunchIntentForPackage(id)
    if (intent != null) runCatching { startActivity(intent) }.onFailure { message = uiText(R.string.cant_open_target_app) }
    else message = uiText(R.string.cant_open_target_app)
}

@Composable
internal fun MomentPicker(
    moments: List<CaptureMoment>,
    close: () -> Unit,
    add: ((String) -> Unit)? = null,
    choose: (Long, Long) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    Sheet(uiText(R.string.recordings_time_markers), close) {
        if (add != null) {
            HLine(Modifier.gutter()) {
                Entry(name, Modifier.weight(1f), uiText(R.string.e_g_tap_sign_in), description = uiText(R.string.time_marker_name)) {
                    if (it.length <= 60) name = it
                }
                Link(uiText(R.string.mark_now), Active) { add(name.trim()); close() }
            }
        }
        Note(uiText(R.string.filter_by_request_start_time_from))
        InfoRow(uiText(R.string.capturemoments_all_time), uiText(R.string.clear_time_range), color = Active) { choose(0, 0); close() }
        for (i in moments.indices.reversed()) {
            val m = moments[i]
            Column(Modifier.fillMaxWidth().gutter().padding(top = 8.dp)) {
                HLine {
                    Label(m.label, Modifier.weight(1f), 15, bold = true)
                    Label(stamp(m.at, "HH:mm:ss.SSS"), color = Muted, mono = true, size = 13)
                }
                HLine {
                    Link(uiText(R.string.start_here), Active) { choose(m.at, 0); close() }
                    val next = moments.getOrNull(i + 1)
                    if (next != null && next.at > m.at) Link(uiText(R.string.until_next_marker), Active) { choose(m.at, next.at); close() }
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
        if (live) app.frozenIds = null
    }
}

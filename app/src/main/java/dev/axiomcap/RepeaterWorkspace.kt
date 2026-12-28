package dev.axiomcap

import androidx.compose.runtime.Composable

internal data class RepeaterDestination(
    val id: String, val title: String, val status: String, val detail: String,
    val warning: Boolean = false,
) {
    val temporary get() = id.isEmpty()
}

private val temporary = RepeaterDestination("", "临时工作区", "仅内存", "请求和响应仅保留在本次运行中")

private fun CapApp.destination(id: String, sessionInfo: Session?): RepeaterDestination {
    if (id.isEmpty()) return temporary
    val live = debug && session == id
    val stored = storedStatus(id)
    val title = book.name(id).ifEmpty { when {
        live -> if (captureSetup.apps.extended) captureSetup.apps.summary else label(captureSetup.target)
        sessionInfo != null -> sessionInfo.displayTitle(::label)
        else -> "会话 #${id.take(6)}"
    } }
    val status = when {
        live -> captureStatus
        stored == null -> "仅内存"
        else -> sessionStatus(id)
    }
    val time = (if (live) started else sessionInfo?.at)?.takeIf { it > 0 }?.let { stamp(it, "MM-dd HH:mm") }
    val count = sessionInfo?.replays ?: 0
    val detail = listOfNotNull(time, status, if (count > 0) "$count 次重发" else null).joinToString(" · ")
    return RepeaterDestination(id, title, status, detail, !stored?.warning.isNullOrBlank())
}

@Composable
internal fun CapApp.repeaterDestination(): RepeaterDestination {
    val id = repeater.workspace
    if (id.isEmpty()) return temporary
    return destination(id, sessions().find { it.id == id })
}

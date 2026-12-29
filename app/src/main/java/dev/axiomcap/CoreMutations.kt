package dev.axiomcap

import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal fun mutationMessage(code: String) = when (code) {
    "revision_conflict" -> "记录或文件已变化，请重新核对后再提交。"
    "confirmation_expired" -> "确认已过期，请重新申请。"
    "not_found", "stale_session" -> "会话或记录已失效，请重新选择。"
    "history_active", "history_closing" -> "请等待抓包和写入结束。"
    "unauthorized", "forbidden" -> "授权已失效或未允许此操作。"
    "busy" -> "有其他操作正在进行，请稍后再试。"
    "invalid_argument" -> "请检查选区和提交内容。"
    "unsupported_scope" -> "当前数据源不支持此操作。"
    "storage_failed" -> "写入失败，请检查手机存储。"
    "storage_low" -> "手机可用空间不足，请为传输文件和会话存档腾出空间。"
    "history_damaged" -> "存档已损坏，请核对本机文件。"
    "timeout" -> "处理超时，请先核对结果。"
    "outcome_unknown" -> "无法确认操作结果，请先核对，切勿重复提交。"
    else -> code
}

internal suspend fun localMutation(op: String, request: Json, vararg args: Pair<String, Any?>) =
    withContext(Dispatchers.IO) {
        try {
            Bridge.invoke(op, "Read" to request, *args)
        } catch (e: IllegalStateException) {
            error(mutationMessage(e.message.orEmpty()))
        }
    }

internal fun Json.mutationTarget() = json("recordId" to getString("ID"), "revision" to getLong("RowVersion").toString())

internal suspend fun annotateSelection(session: String, rows: List<Json>, highlight: String, comment: String? = null): Int {
    val targets = JSONArray()
    for (row in rows) {
        check(row.str("Session") == session) { "请在同一会话内选择记录。" }
        targets.put(row.mutationTarget())
    }
    val app = Bridge.app
    val archive = app.practice == null && app.storedStatus(session) != null &&
        (rows.any { it.optLong("RowVersion") < 0 } || app.viewedSession == session && app.pagedSession)
    return localMutation("records_annotate", json(
        "operationId" to UUID.randomUUID().toString(), "sessionId" to session,
        "source" to if (archive) "session" else "workingSet",
        "targets" to targets, "highlight" to highlight, "comment" to comment,
    ), "Path" to app.recordings.root.takeIf { archive }, "Practice" to app.practice?.tokenFor(session)).getInt("changed")
}

internal fun Json.trafficArgs() = arrayOf(
    "Session" to getString("Session"), "ID" to getString("ID"), "Rev" to getLong("RowVersion"),
)

private fun Json.waitingStage() = when (str("State")) {
    "等待请求" -> "request"
    "等待响应" -> "response"
    else -> error("断点已失效")
}

internal fun buildEdit(row: Json, replay: Boolean, fields: Json): Json =
    Bridge.invoke("editorBuild", *row.trafficArgs(), "Read" to fields,
        "Action" to if (replay) "replay" else row.waitingStage(),
        "Token" to if (replay) "" else row.getString("Ticket"))

internal data class ReviewedReplay(val edit: Json, val report: Json)

internal fun previewReplay(row: Json, edit: Json) =
    ReviewedReplay(edit, Bridge.invoke("replayPreview", *row.trafficArgs(), "Edit" to edit))

internal fun replayReference(row: Json, review: ReviewedReplay) =
    Bridge.invoke("replay", *row.trafficArgs(), "Token" to review.report.getString("operationId"),
        "Edit" to review.edit)

internal fun resolveReference(row: Json, action: String, edit: Json? = null,
    operation: String = UUID.randomUUID().toString()) =
    Bridge.invoke("resolve", *row.trafficArgs(), "Token" to row.getString("Ticket"),
        "Read" to json("operationId" to operation, "stage" to row.waitingStage()),
        "Action" to action, "Edit" to edit)

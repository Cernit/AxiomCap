package dev.axiomcap

import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray

internal fun mutationMessage(code: String) = when (code) {
    "revision_conflict" -> uiText(R.string.records_or_files_changed_review_them)
    "confirmation_expired" -> uiText(R.string.confirmation_expired_request_another)
    "not_found", "stale_session" -> uiText(R.string.session_or_record_expired_select_again)
    "history_active", "history_closing" -> uiText(R.string.wait_for_capture_and_writing_to)
    "unauthorized", "forbidden" -> uiText(R.string.authorization_expired_or_action_denied)
    "busy" -> uiText(R.string.another_action_is_running_try_again)
    "invalid_argument" -> uiText(R.string.check_selection_and_submitted_content)
    "unsupported_scope" -> uiText(R.string.this_source_does_not_support_the)
    "storage_failed" -> uiText(R.string.write_failed_check_device_storage)
    "storage_low" -> uiText(R.string.low_storage_free_space_for_transfers)
    "history_damaged" -> uiText(R.string.archive_damaged_check_local_files)
    "timeout" -> uiText(R.string.timed_out_check_the_result_first)
    "outcome_unknown" -> uiText(R.string.unknown_result_verify_before_resubmitting)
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
        check(row.str("Session") == session) { uiText(R.string.select_records_from_one_session) }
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
    else -> error(uiText(R.string.breakpoint_expired))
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

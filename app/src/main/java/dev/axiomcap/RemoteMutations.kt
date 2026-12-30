package dev.axiomcap

import androidx.compose.runtime.*

internal val mutationLabels get() = linkedMapOf(
    "records_annotate" to uiText(R.string.read_and_write_marks_and_notes),
    "session_import" to uiText(R.string.import_session_file),
    "session_export" to uiText(R.string.export_and_download_session),
    "session_delete" to uiText(R.string.delete_entire_session),
    "schema_list" to uiText(R.string.view_type_groups),
    "schema_import" to uiText(R.string.remotemutations_import_and_enable_types),
    "schema_select" to uiText(R.string.switch_or_disable_types),
    "schema_remove" to uiText(R.string.remotemutations_remove_type_group),
    "pending_resolve" to uiText(R.string.allow_unchanged_or_end_a_breakpoint),
    "records_replay" to uiText(R.string.replay_an_existing_request),
)

private fun mutationState(state: String) = when (state) {
    "succeeded" -> uiText(R.string.completed)
    "executing" -> uiText(R.string.running)
    "failed" -> uiText(R.string.failed)
    "expired" -> uiText(R.string.remotemutations_expired)
    "outcome_unknown" -> uiText(R.string.unknown_result)
    else -> uiText(R.string.remotemutations_processing)
}

@Composable
internal fun MutationHistory(audit: List<Json>) {
    if (audit.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    Setting(uiText(R.string.change_log), value = uiText(R.string.last, audit.size)) { expanded = !expanded }
    if (!expanded) return
    for (item in audit.asReversed()) {
        val client = item.str("client").let { if (it == "android") uiText(R.string.this_device) else it }
        val ref = listOf(item.str("sessionId"), item.str("sourceRecordId"), item.str("recordId")).filter { it.isNotBlank() }.joinToString(" / ") { it.take(8) }
        val action = item.str("action")
        val label = mutationLabels[action] ?: action
        val peer = item.str("peerId").take(8).let { if (it.isEmpty()) "" else " $it" }
        val count = item.optInt("count")
        val suffix = if (count > 0 && action in listOf("records_annotate", "session_export", "session_import")) uiText(R.string.remotemutations_records, count) else ""
        Section("$client$peer · $label$suffix", mutationState(item.str("state")))
        Note(listOf(stamp(item.getLong("atMs")), ref, item.str("operationId")).filter { it.isNotEmpty() }.joinToString(" · "))
        if (item.str("state") in setOf("failed", "outcome_unknown")) Note(mutationMessage(item.str("error")), true)
    }
}

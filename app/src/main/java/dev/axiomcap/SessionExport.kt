package dev.axiomcap

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import kotlinx.coroutines.*
import org.json.JSONArray

// A native preview may still be running when the user changes a switch.
// Serialize the work so successive previews cannot pile up large copies.
private val exportDispatcher = Dispatchers.IO.limitedParallelism(1)

@Composable
internal fun SessionListExport(app: CapApp, all: Boolean, close: () -> Unit) {
    val snapshot = retain { app.listSnapshot(all) }
    var ids by retain { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(snapshot) {
        if (ids != null) return@LaunchedEffect
        try {
            ids = snapshot.ids(app)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = mutationMessage(e.message ?: uiText(R.string.cant_read_list))
        }
    }
    val selection = ids
    if (selection.isNullOrEmpty()) {
        Sheet(uiText(R.string.export_records), close) {
            when {
                error.isNotEmpty() -> Note(error, true)
                selection == null -> {
                    Note(uiText(R.string.preparing_list))
                    LinearProgressIndicator(Modifier.fillMaxWidth().gutter())
                }
                else -> Note(uiText(R.string.no_records_to_export_adjust_filters))
            }
        }
        return
    }
    ExportSheet(app, snapshot.session, selection, startHar = snapshot.category == 1,
        currentList = true, fromSession = true, close = close)
}

@Composable
internal fun ExportSheet(
    app: CapApp, id: String, selectedIds: List<String>? = null,
    startHar: Boolean = true, currentList: Boolean = false, fromSession: Boolean = false, close: () -> Unit,
) {
    var format by rememberSaveable(id) { mutableStateOf(if (startHar) SessionFormat.HAR else SessionFormat.JSON) }
    val har = format == SessionFormat.HAR
    val scope = when {
        fromSession && currentList -> "sessionList"
        fromSession -> "sessionSelection"
        currentList -> "list"
        else -> "selection"
    }
    val root = if (app.practice?.tokenFor(id) == null) app.recordings.root else app.cacheDir.absolutePath
    var query by rememberSaveable(format) { mutableStateOf(true) }
    var bodies by rememberSaveable(format) { mutableStateOf(true) }
    var comments by rememberSaveable(format) { mutableStateOf(true) }
    var actual by rememberSaveable { mutableStateOf(false) }
    var jsonSuffix by rememberSaveable(id) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    // A selection can exceed Binder's saved-state limit. Keep its native
    // confirmation and immutable request in-process during the document picker.
    var pending by retain { mutableStateOf<Json?>(null) }
    val busy = pending != null
    val recordIds = remember(selectedIds) { selectedIds?.let { JSONArray(it) } }
    val options = remember(id, format, recordIds, query, bodies, comments, actual) {
        json("sessionId" to id, "format" to format.name.lowercase(),
            "recordIds" to recordIds, "wholeSource" to (selectedIds == null),
            "includeQuery" to query, "includeBodies" to bodies, "includeComments" to comments, "actual" to (har && actual))
    }
    var issue by remember(options, retry) { mutableStateOf("") }
    var report by remember(options, retry) { mutableStateOf<Json?>(null) }
    // DocumentsUI would append .json to .har and .axcap with application/json.
    val (mime, suffix) = when {
        har -> "application/har+json" to "har"
        jsonSuffix -> "application/json" to "json"
        else -> "application/vnd.axiomcap.session+json" to "axcap"
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        val snapshot = pending
        if (uri == null || snapshot == null) pending = null
        else app.work {
            try {
                withContext(exportDispatcher) {
                    val args = snapshot
                    val operation = args.getString("operationId")
                    val request = args.getJSONObject("request")
                    Bridge.exportDocument(operation, uri, root, args.str("scope"), request)
                }
                app.message = if (har) uiText(R.string.har_file_exported) else uiText(R.string.axiomcap_json_session_exported)
                close()
            } catch (e: Exception) {
                issue = mutationMessage(e.message ?: uiText(R.string.export_failed_refresh_the_preview))
                report = null
            } finally {
                pending = null
            }
        }
    }
    val r = report
    Sheet(if (selectedIds != null) uiText(R.string.export_records) else uiText(R.string.sessionexport_export_session), close, previewHeight = 565.dp, footer = {
        if (issue.isNotEmpty()) Note(issue, true)
        Footer(if (busy) uiText(R.string.exporting) else uiText(R.string.choose_save_location), uiText(R.string.cancel), close, r != null && !busy) {
            if (busy || r == null) return@Footer
            pending = json("operationId" to r.getString("operationId"), "request" to options, "scope" to scope)
            export.launch("AxiomCap-${id.take(8)}.$suffix")
        }
    }) {
        LaunchedEffect(options, retry) {
            try {
                report = withContext(exportDispatcher) {
                    Bridge.forRecord(id, "sessionExportPreview", "Path" to root, "Action" to scope, "Read" to options)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                issue = mutationMessage(e.message ?: uiText(R.string.cant_preview, format.name))
            }
        }
        FormatPicker(format, busy) { format = it }
        val source = when {
            fromSession && currentList && selectedIds != null -> uiText(R.string.current_list, selectedIds.size)
            selectedIds != null && (har || fromSession) -> uiText(R.string.selected_records, selectedIds.size)
            selectedIds != null -> uiText(R.string.sessionexport_selected_records)
            r?.str("source") == "closedHistory" -> uiText(R.string.closed_archive)
            else -> uiText(R.string.working_set)
        }
        Section(source) { Link(uiText(R.string.refresh_preview), Active) { if (!busy) retry++ } }
        if (r == null) {
            if (issue.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth().gutter())
        } else GroupCard {
            if (har) {
                Note(uiText(R.string.http_records_skipped, r.optInt("Count"), r.optInt("skipped"), bytes(r.optLong("bytes"))))
            } else HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 48.dp)) {
                Label(uiText(R.string.record_count, r.optInt("Count")), Modifier.weight(1f), 14, Body)
                Label(bytes(r.optLong("bytes")), size = 14, color = Muted)
            }
        }
        if (r != null && selectedIds != null)
            Note(when (r.str("source")) {
                "closedHistory" -> uiText(R.string.read_selected_records_from_a_closed)
                "session" -> uiText(R.string.only_the_current_selection_will_be)
                else -> uiText(R.string.selected_records_come_from_the_working)
            })
        Gap(8)
        if (har) {
            Box(Modifier.gutter()) {
                Segments(listOf(uiText(R.string.original_and_upstream), uiText(R.string.sent_and_delivered)), if (actual) 1 else 0, 40) {
                    if (!busy) actual = it == 1
                }
            }
        } else Section(uiText(R.string.file_extension)) {
            Box(Modifier.width(152.dp)) {
                Segments(listOf(".axcap", ".json"), if (jsonSuffix) 1 else 0, 38) {
                    if (!busy) jsonSuffix = it == 1
                }
            }
        }
        Gap(12)
        GroupCard {
            Setting(uiText(R.string.include_request_url_query_strings), trailing = {
                Toggle(query, uiText(R.string.include_request_url_query_strings), !busy) { query = it }
            })
            DividerLine()
            Setting(if (har) uiText(R.string.include_bodies) else uiText(R.string.include_bodies_dns_and_stream_messages), trailing = {
                Toggle(bodies, uiText(R.string.include_bodies), !busy) { bodies = it }
            })
            DividerLine()
            val marks = r?.optInt("Marks") ?: 0
            val annotations = (r?.optInt("Comments") ?: 0) + marks
            Setting(if (marks > 0) uiText(R.string.include_notes_and_time_markers) else uiText(R.string.include_notes), trailing = {
                HLine {
                    if (!har && annotations > 0) Label(uiText(R.string.count_records, annotations), size = 13, color = Muted)
                    Toggle(comments, uiText(R.string.include_notes), !busy) { comments = it }
                }
            })
        }
        if (r != null && r.optInt("partial") > 0)
            Note(if (har) uiText(R.string.incomplete_original_records, r.optInt("partial"))
                else uiText(R.string.records_with_omitted_or_missing_content, r.optInt("partial")), true)
        if (bodies && r != null && r.optInt("OmittedBodies") > 0)
            Note(uiText(R.string.bodies_unavailable_for_export_possible_causes, r.optInt("OmittedBodies")), true)
        if (har) Note(uiText(R.string.har_exports_http_exchanges_only_trailers, format.limit))
        else Note(uiText(R.string.axiomcap_json_can_be_imported_back, format.limit))
    }
}

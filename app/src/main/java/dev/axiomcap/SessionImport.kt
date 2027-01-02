package dev.axiomcap

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import kotlinx.coroutines.*

internal const val HAR_SOURCE = "离线 HAR"
internal const val JSON_SOURCE = "离线 JSON"

private val importDispatcher = Dispatchers.IO.limitedParallelism(1)

internal enum class SessionFormat(val tab: String, val limit: String) {
    HAR("HAR 1.2", "512\u00a0MiB"),
    JSON("JSON", "8\u00a0GiB");

    val suffixes get() = if (this == JSON) uiText(R.string.json_extensions) else ".har"
}

@Composable
internal fun FormatPicker(format: SessionFormat, busy: Boolean, select: (SessionFormat) -> Unit) {
    Gap(10)
    Box(Modifier.gutter()) {
        Segments(SessionFormat.entries.map { it.tab }, format.ordinal) {
            if (!busy && it != format.ordinal) select(SessionFormat.entries[it])
        }
    }
    Note(when (format) {
        SessionFormat.HAR -> uiText(R.string.exchange_http_records_with_other_capture)
        SessionFormat.JSON -> uiText(R.string.axiomcap_session_including_connections_and_edits)
    })
}

internal fun CapApp.readSessionFile(format: SessionFormat, uri: Uri, preview: Json? = null) =
    readImport(format.name.lowercase(), uri, preview)

private fun CapApp.readImport(format: String, uri: Uri, preview: Json? = null): Json {
    val operation = preview?.getString("operationId")
    // A content provider can supply a pipe. The engine owns and closes the
    // descriptor and bounds its reads even when the provider omits the size.
    val file = checkNotNull(contentResolver.openFileDescriptor(uri, "r")) { uiText(R.string.cant_open_session_file) }
    val op = if (preview == null) "sessionImportPreview" else "sessionImport"
    val reply = Bridge.invoke(op, "Path" to recordings.root, "Action" to format, "Token" to operation, "FD" to file.detachFd())
    if (preview == null) return reply
    return preview.copy().put("Session", reply.getString("sessionId")).put("ID", reply.str("recordId"))
        .put("Moments", reply.optJSONArray("Moments"))
}

internal fun CapApp.documentName(uri: Uri, limit: Int = 96): String = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0)?.take(limit) else null
    }
}.getOrNull() ?: uiText(R.string.local_file)

@Composable
internal fun ImportSheet(app: CapApp, close: () -> Unit) {
    var format by rememberSaveable { mutableStateOf(SessionFormat.HAR) }
    var plain by rememberSaveable { mutableStateOf(false) }
    if (plain) {
        PlainHttpImport(app, close) { plain = false }
        return
    }
    var file by rememberSaveable(format) { mutableStateOf<Uri?>(null) }
    var name by rememberSaveable(format) { mutableStateOf("") }
    var previewText by rememberSaveable(format) { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var issue by remember(format) { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    val uri = file
    val report = remember(previewText) { previewText?.let(::Json) }
    val busy = submitting || uri != null && report == null && issue.isBlank()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) {
            previewText = null
            issue = ""
            name = ""
            file = picked
            retry++
        }
    }
    LaunchedEffect(format, uri, retry) {
        if (uri == null || report != null) return@LaunchedEffect
        try {
            name = withContext(Dispatchers.IO) { app.documentName(uri) }
            previewText = withContext(importDispatcher) { app.readSessionFile(format, uri).toString() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = e.message?.takeIf { it.isNotBlank() } ?: uiText(R.string.cant_preview_file)
        }
    }
    Sheet(uiText(R.string.import_records), close, previewHeight = if (uri == null) Dp.Unspecified else 550.dp, footer = {
        if (issue.isNotEmpty()) Note(issue, true)
        EvictionWarning(report)
        if (uri != null && report == null) {
            Footer(if (busy) uiText(R.string.previewing) else uiText(R.string.refresh_preview), uiText(R.string.cancel), close, !busy) {
                issue = ""
                retry++
            }
        } else if (uri != null && report != null) {
            Footer(if (submitting) uiText(R.string.importing) else uiText(R.string.sessionimport_import_records, report.optInt("Count")), enabled = !busy) {
                if (submitting) return@Footer
                submitting = true
                issue = ""
                app.work {
                    try {
                        val result = withContext(importDispatcher) { app.readSessionFile(format, uri, report) }
                        app.refresh()
                        app.imported(result.getString("Session"), result.moments())
                        close()
                    } catch (e: Exception) {
                        previewText = null
                        issue = mutationMessage(e.message ?: uiText(R.string.import_failed_refresh_the_preview))
                    } finally {
                        submitting = false
                    }
                }
            }
        }
    }) {
        FormatPicker(format, busy) { format = it }
        GroupCard {
            Setting(if (uri == null) uiText(R.string.select_file, format.name) else uiText(R.string.choose_another_file), Glyph.FileInput,
                subtitle = if (uri == null) "${format.suffixes} · ≤ ${format.limit}" else name, tone = Tone.BLUE) {
                if (!busy) picker.launch(arrayOf("*/*"))
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().gutter().padding(top = 8.dp))
        if (uri == null) Note(uiText(R.string.up_to_records_per_import_and))
        if (report != null) ImportPreview(format, report)
        Box(Modifier.gutter().padding(top = 4.dp)) {
            Link(uiText(R.string.import_a_single_http_exchange), Active) { if (!busy) plain = true }
        }
    }
}

@Composable
private fun ImportPreview(format: SessionFormat, report: Json) {
    val count = report.optInt("Count")
    Section(uiText(R.string.import_preview), bytes(report.optLong("Bytes")))
    if (format == SessionFormat.HAR) {
        GroupCard {
            InfoRow(uiText(R.string.http_records), uiText(R.string.count_records, count))
            DividerLine()
            InfoRow(uiText(R.string.hosts), uiText(R.string.count, report.optInt("Hosts")))
            DividerLine()
            HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 48.dp)) {
                Label(uiText(R.string.sessionimport_errors), Modifier.weight(1f), 15, Body)
                val failures = report.optInt("Failures")
                Tag(failures.toString(), if (failures > 0) Tone.RED else Tone.NEUTRAL)
            }
        }
        if (report.optInt("Skipped") > 0) Note(uiText(R.string.skipped_records_with_unsupported_addresses_start, report.optInt("Skipped")), true)
    } else {
        val http = report.optInt("HTTP")
        GroupCard {
            InfoRow(uiText(R.string.session_records), uiText(R.string.http_other, http, count - http))
            DividerLine()
            InfoRow(uiText(R.string.stream_messages), uiText(R.string.count_records, report.optInt("Messages")))
            DividerLine()
            InfoRow(uiText(R.string.recordings_time_markers), uiText(R.string.count, report.optInt("MomentCount")))
            if (report.optInt("Modified") > 0) {
                DividerLine()
                InfoRow(uiText(R.string.edited_records), uiText(R.string.count_records, report.optInt("Modified")))
            }
        }
        val sharing = report.optJSONObject("Export")
        if (sharing != null) {
            val missing = buildList {
                if (sharing.optBoolean("MaskedHeaders")) add(uiText(R.string.some_original_header_values))
                if (!sharing.optBoolean("IncludeQuery")) add(uiText(R.string.request_url_query_strings))
                if (!sharing.optBoolean("IncludeBodies")) add(uiText(R.string.bodies_dns_and_stream_messages))
                if (!sharing.optBoolean("IncludeComments")) add(uiText(R.string.notes_and_time_markers))
            }
            if (missing.isNotEmpty()) Note(uiText(R.string.file_excludes, missing.joinToString(uiText(R.string.list_separator))))
        }
    }
    if (report.optInt("Partial") > 0) Note(uiText(R.string.incomplete_records, report.optInt("Partial")), true)
    val cached = report.optInt("Cached", count)
    if (cached < count) Note(uiText(R.string.all_records_will_be_saved_the, count, cached))
    Gap(8)
    Notice(uiText(R.string.confirm_to_save_a_read_only))
}

@Composable
internal fun EvictionWarning(report: Json?) {
    val count = report?.optInt("Evictions") ?: 0
    if (count == 0) return
    val affected = report?.optJSONArray("EvictedSessions").strings().joinToString(uiText(R.string.list_separator)) { it.take(8) }
    Note(uiText(R.string.older_records_from_sessions_will_leave, count, affected), true)
}

// An offline HTTP exchange has a transport choice of its own. Changing it
// invalidates the preview just like selecting a different document.
@Composable
private fun PlainHttpImport(app: CapApp, close: () -> Unit, back: () -> Unit) {
    var scheme by rememberSaveable { mutableIntStateOf(0) }
    val format = if (scheme == 0) "https" else "http"
    var file by rememberSaveable { mutableStateOf<Uri?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var name by remember { mutableStateOf("") }
    var report by remember(file, scheme, retry) { mutableStateOf<Json?>(null) }
    var issue by remember(file, scheme, retry) { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    val uri = file
    val preview = report
    val busy = submitting || uri != null && preview == null && issue.isBlank()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked ->
        if (picked != null) {
            file = picked
            retry++
        }
    }
    LaunchedEffect(uri, scheme, retry) {
        if (uri == null) return@LaunchedEffect
        try {
            name = withContext(Dispatchers.IO) { app.documentName(uri) }
            report = withContext(Dispatchers.IO) { app.readImport(format, uri) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = mutationMessage(e.message ?: uiText(R.string.cant_read_file))
        }
    }
    Sheet(uiText(R.string.import_a_single_http_exchange), close, footer = {
        if (issue.isNotEmpty()) Note(issue, true)
        EvictionWarning(preview)
        if (uri == null || preview == null) {
            Footer(if (busy) uiText(R.string.previewing) else uiText(R.string.select_plain_text_file), uiText(R.string.back), back, !busy) { picker.launch(arrayOf("*/*")) }
        } else Footer(if (submitting) uiText(R.string.importing) else uiText(R.string.confirm_import), uiText(R.string.back), back, !busy) {
            if (submitting) return@Footer
            submitting = true
            app.work {
                try {
                    val result = withContext(Dispatchers.IO) { app.readImport(format, uri, preview) }
                    app.refresh()
                    app.imported(result.getString("Session"))
                    app.selected = result.getString("ID")
                    close()
                } catch (e: Exception) {
                    report = null
                    issue = mutationMessage(e.message ?: uiText(R.string.import_failed_refresh_the_preview))
                } finally {
                    submitting = false
                }
            }
        }
    }) {
        Section(uiText(R.string.original_protocol))
        Box(Modifier.gutter()) { Segments(listOf("HTTPS", "HTTP"), scheme) { if (!busy) scheme = it } }
        Note(uiText(R.string.select_an_authorized_plain_text_http))
        if (uri != null) {
            GroupCard {
                Setting(uiText(R.string.choose_another_file), Glyph.FileInput, name) { if (!busy) picker.launch(arrayOf("*/*")) }
            }
            Section(uiText(R.string.import_preview)) { Link(uiText(R.string.refresh_preview), Active) { if (!busy) retry++ } }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().gutter())
        if (preview != null) {
            GroupCard {
                InfoRow(uiText(R.string.file_size), bytes(preview.optLong("Bytes")))
                if (preview.str("Method").isNotEmpty()) {
                    DividerLine()
                    InfoRow(uiText(R.string.request), preview.str("Method") + " · " + preview.str("Host"))
                }
            }
            Note(preview.str("Note"))
        }
        Notice(uiText(R.string.confirm_to_save_locally_without_sending))
    }
}

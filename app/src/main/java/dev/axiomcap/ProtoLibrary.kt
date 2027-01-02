package dev.axiomcap

import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray

// One immutable catalog snapshot shared by the toolbox, live and saved details.
// Never put source files or descriptors in saved UI state or capture exports.
internal class ProtoLibrary(private val app: CapApp) {
    var catalog by mutableStateOf(Json())
        private set
    var busy by mutableStateOf(false)
        private set
    var issue by mutableStateOf("")
        private set
    val active get() = catalog.str("Active")
    val groups get() = catalog.optJSONArray("Groups")?.objects().orEmpty()
    val activeName get() = groups.find { it.str("ID") == active }?.str("Name").orEmpty()

    private fun sources(uris: List<Uri>): JSONArray {
        require(uris.size in 1..32) { uiText(R.string.select_files_at_a_time) }
        val files = JSONArray()
        var remaining = 512 * 1024
        for (uri in uris) {
            val name = if (uri.scheme == "file") uri.lastPathSegment.orEmpty() else app.documentName(uri, 256)
            if (uris.size == 1 && name.endsWith(".protoset", true)) remaining = 2 * 1024 * 1024
            val data = checkNotNull(app.contentResolver.openInputStream(uri)) { uiText(R.string.cant_open_file) }.use {
                it.boundedBytes(remaining)
            }
            remaining -= data.size
            files.put(json("Name" to name, "Data" to Base64.encodeToString(data, Base64.NO_WRAP)))
        }
        return files
    }

    fun update(
        action: String,
        id: String = "",
        uris: List<Uri> = emptyList(),
        expected: String = catalog.str("Revision"),
        confirmation: Json? = null,
        preview: ((Json) -> Unit)? = null,
    ) {
        if (busy) return
        issue = ""
        busy = true
        app.tasks.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val root = app.noBackupFilesDir.absolutePath
                    fun list() = Bridge.invoke("protoSchema", "Path" to root, "Action" to "list")
                    if (action == "list") return@withContext list()
                    val files = if (action == "import") {
                        check(preview != null || confirmation != null) { uiText(R.string.preview_types_before_importing) }
                        sources(uris)
                    } else null
                    val version = confirmation?.getString("BaseRevision") ?: expected
                    fun change(op: String, operation: String? = null) =
                        Bridge.invoke(op, "Path" to root, "Action" to action, "ID" to id, "Files" to files,
                            "ExpectedRevision" to version, "Token" to operation)
                    val review = confirmation ?: change("schemaChangePreview")
                    if (preview != null) return@withContext review
                    change("schemaChange", review.getString("operationId"))
                    // A delayed callback must reflect the current catalog, including
                    // any newer changes made after this operation finished.
                    list()
                }
                if (preview != null) preview(result) else catalog = result
            } catch (e: Exception) {
                if (e.message == "revision_conflict") {
                    issue = uiText(R.string.files_or_type_library_changed_check)
                    runCatching {
                        catalog = withContext(Dispatchers.IO) {
                            Bridge.invoke("protoSchema", "Path" to app.noBackupFilesDir.absolutePath, "Action" to "list")
                        }
                    }
                } else issue = mutationMessage(e.message ?: uiText(R.string.cant_update_type_library))
            } finally {
                busy = false
            }
        }
    }

}

@Composable
internal fun ProtoLibrarySheet(library: ProtoLibrary, close: () -> Unit) {
    var removing by remember { mutableStateOf<Pair<Json, Json>?>(null) }
    var importing by remember { mutableStateOf<Pair<List<Uri>, Json>?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) library.update("import", uris = uris) { importing = uris to it }
    }
    Sheet(uiText(R.string.protobuf_types), close) {
        Note(uiText(R.string.the_imported_group_becomes_active_rpc))
        Gap(6)
        Act(uiText(R.string.import_proto_or_protoset), Modifier.fillMaxWidth().gutter(), enabled = !library.busy, icon = Glyph.FileInput) {
            picker.launch(arrayOf("*/*"))
        }
        if (library.busy) LinearProgressIndicator(Modifier.fillMaxWidth().gutter().padding(top = 8.dp))
        if (library.issue.isNotBlank()) Note(library.issue, true)
        val groups = library.groups
        if (groups.isNotEmpty()) {
            Section(uiText(R.string.imported), uiText(R.string.protolibrary_groups, groups.size))
            GroupCard {
                groups.asReversed().forEachIndexed { index, group ->
                    if (index > 0) DividerLine()
                    val active = library.active == group.str("ID")
                    HLine(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp).heightIn(min = 68.dp).padding(vertical = 6.dp), 4) {
                        Column(Modifier.weight(1f)) {
                            Label(group.str("Name"), size = 15, lines = 2)
                            Label(uiText(R.string.types_methods, group.optInt("Messages"), group.optInt("Methods")),
                                size = 13, color = Muted)
                        }
                        if (active) Tag(uiText(R.string.active), Tone.GREEN)
                        Link(if (active) uiText(R.string.disable) else uiText(R.string.enable), if (library.busy) Muted else Active) {
                            library.update("select", if (active) "" else group.str("ID"))
                        }
                        TinyButton(Glyph.X, uiText(R.string.protolibrary_remove) + group.str("Name"), Muted, enabled = !library.busy) {
                            library.update("remove", group.str("ID")) { removing = group to it }
                        }
                    }
                }
            }
        }
        Section(uiText(R.string.file_requirements))
        Note(uiText(R.string.select_the_main_file_and_its))
        Note(uiText(R.string.alternatively_select_a_protoset_with_dependencies, "--include_imports", "--descriptor_set_out"))
    }
    importing?.let { (uris, review) ->
        val group = review.getJSONArray("Groups").objects().single { it.str("ID") == review.str("Active") }
        Confirm(uiText(R.string.import_and_enable_types), uiText(R.string.enable_with_types_and_methods_files, group.str("Name"), group.optInt("Messages"), group.optInt("Methods")),
            uiText(R.string.protolibrary_confirm_import), { importing = null }) {
            library.update("import", uris = uris, confirmation = review)
        }
    }
    removing?.let { (group, review) ->
        Confirm(uiText(R.string.remove_type_group), uiText(R.string.remove_captured_records_will_be_kept, group.str("Name")), uiText(R.string.remove), { removing = null }) {
            library.update("remove", group.str("ID"), confirmation = review)
        }
    }
}

@Composable
internal fun ProtoTypeSheet(library: ProtoLibrary, selected: String, close: () -> Unit, choose: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val matches = remember(library.catalog, query) {
        library.catalog.optJSONArray("Types").strings().filter { it.contains(query.trim(), true) }
    }
    Sheet(uiText(R.string.choose_message_type), close, scrollable = false) {
        Gap(8)
        Search(query, uiText(R.string.search_message_types), Modifier.fillMaxWidth().gutter()) { query = it }
        Gap(12)
        GroupCard {
            Setting(uiText(R.string.auto_match), subtitle = uiText(R.string.parse_by_current_method_and_direction), trailing = {
                if (selected.isEmpty()) IconLine(Glyph.Check, Active, 18)
            }) { choose("") }
        }
        Gap(8)
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).background(Paper)) {
            if (matches.isEmpty()) item { Note(uiText(R.string.no_matching_message_types)) }
            items(matches, key = { it }) { type ->
                HLine(Modifier.fillMaxWidth().clickable { choose(type) }.gutter().heightIn(min = 52.dp).padding(vertical = 8.dp)) {
                    Label(type, Modifier.weight(1f), mono = true, color = if (type == selected) Active else Body)
                    if (type == selected) IconLine(Glyph.Check, Active, 18)
                }
                DividerLine()
            }
        }
    }
}

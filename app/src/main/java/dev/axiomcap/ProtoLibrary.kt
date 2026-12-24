package dev.axiomcap

import android.net.Uri
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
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
        require(uris.size in 1..32) { "一次可选择 1 至 32 个文件" }
        val files = JSONArray()
        var remaining = 512 * 1024
        for (uri in uris) {
            val name = if (uri.scheme == "file") uri.lastPathSegment.orEmpty() else app.documentName(uri, 256)
            if (uris.size == 1 && name.endsWith(".protoset", true)) remaining = 2 * 1024 * 1024
            val data = checkNotNull(app.contentResolver.openInputStream(uri)) { "无法打开文件" }.use {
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
                        check(preview != null || confirmation != null) { "请先预览将要导入的类型。" }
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
                    issue = "文件或类型库已变化，请重新核对。"
                    runCatching {
                        catalog = withContext(Dispatchers.IO) {
                            Bridge.invoke("protoSchema", "Path" to app.noBackupFilesDir.absolutePath, "Action" to "list")
                        }
                    }
                } else issue = mutationMessage(e.message ?: "无法更新类型库")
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
    Sheet("Protobuf 类型库", close) {
        Note("导入后自动启用这一组类型。查看记录时，按 RPC 路径分别匹配请求和响应。类型只保存在本机。")
        Gap(6)
        Act("导入 .proto 或 .protoset", Modifier.fillMaxWidth().gutter(), enabled = !library.busy, icon = Glyph.FileInput) {
            picker.launch(arrayOf("*/*"))
        }
        if (library.busy) LinearProgressIndicator(Modifier.fillMaxWidth().gutter().padding(top = 8.dp))
        if (library.issue.isNotBlank()) Note(library.issue, true)
        val groups = library.groups
        if (groups.isNotEmpty()) {
            Section("已导入", "${groups.size} 组")
            groups.asReversed().forEach { group ->
                val active = library.active == group.str("ID")
                HLine(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp).heightIn(min = 64.dp), 4) {
                    Column(Modifier.weight(1f)) {
                        Label(group.str("Name"), size = 15, lines = 2)
                        Label("${group.optInt("Messages")} 个类型 · ${group.optInt("Methods")} 个方法",
                            size = 13, color = Muted)
                    }
                    if (active) Tag("使用中", Tone.GREEN)
                    Link(if (active) "停用" else "启用", if (library.busy) Muted else Active) {
                        library.update("select", if (active) "" else group.str("ID"))
                    }
                    TinyButton(Glyph.X, "移除 " + group.str("Name"), Muted, enabled = !library.busy) {
                        library.update("remove", group.str("ID")) { removing = group to it }
                    }
                }
                DividerLine()
            }
        }
        Section("文件要求")
        Note("同时选择主文件和它导入的 .proto 文件，合计最多 512 KiB。内置 Google 标准类型。")
        Note("也可选择一个包含依赖的 .protoset，最多 2 MiB。可用 protoc 加上 --include_imports 和 --descriptor_set_out 生成。")
    }
    importing?.let { (uris, review) ->
        val group = review.getJSONArray("Groups").objects().single { it.str("ID") == review.str("Active") }
        Confirm("导入并启用类型？", "将启用「${group.str("Name")}」，包含 ${group.optInt("Messages")} 个类型、${group.optInt("Methods")} 个方法。确认时会重新读取并核对文件。",
            "确认导入", { importing = null }) {
            library.update("import", uris = uris, confirmation = review)
        }
    }
    removing?.let { (group, review) ->
        Confirm("移除这组类型？", "将移除「${group.str("Name")}」。已采集的记录保持不变。", "移除", { removing = null }) {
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
    Sheet("选择消息类型", close, scrollable = false) {
        Search(query, "搜索消息类型", Modifier.fillMaxWidth().gutter()) { query = it }
        Setting("自动匹配", subtitle = "按当前方法和方向解析", trailing = {
            if (selected.isEmpty()) IconLine(Glyph.Check, Active, 18)
        }) { choose("") }
        DividerLine(false)
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
            if (matches.isEmpty()) item { Note("没有匹配的消息类型。") }
            items(matches, key = { it }) { type ->
                HLine(Modifier.fillMaxWidth().clickable { choose(type) }.gutter().heightIn(min = 48.dp)) {
                    Label(type, Modifier.weight(1f), mono = true, color = if (type == selected) Active else Body)
                    if (type == selected) IconLine(Glyph.Check, Active, 18)
                }
                DividerLine()
            }
        }
    }
}

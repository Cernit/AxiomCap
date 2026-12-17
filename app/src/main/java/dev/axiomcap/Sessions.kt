package dev.axiomcap

import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
fun ImportSheet(app: CapApp, close: () -> Unit) {
    var har by rememberSaveable { mutableStateOf(false) }
    if (har) {
        HarImportSheet(app, close) { har = false }
        return
    }
    var scheme by rememberSaveable { mutableIntStateOf(0) }
    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                app.work {
                    val out =
                        withContext(Dispatchers.IO) {
                            val data =
                                checkNotNull(app.contentResolver.openInputStream(uri)).use {
                                    it.readBytesLimited(1024 * 1024)
                                }
                            Bridge.invoke(
                                "import",
                                "Action" to if (scheme == 0) "https" else "http",
                                "Data" to Base64.encodeToString(data, Base64.NO_WRAP),
                            )
                        }
                    app.refresh()
                    app.filterSession = out.str("Session")
                    app.filter = RecordFilter()
                    app.category = 0
                    app.selected = out.str("ID")
                    close()
                }
        }
    Sheet(
        "导入明文记录",
        close,
        footer = { Footer("选择明文文件", "取消", close) { picker.launch(arrayOf("*/*")) } },
    ) {
        Gap(10)
        Box(Modifier.gutter()) { Segments(listOf("HTTP 明文", "HAR 1.2"), 0) { har = it == 1 } }
        Note("选择已获授权的单次 HTTP 明文请求，可紧接对应响应。HTTP/2、HTTP/3 需还原为带 Host 的文本格式，有请求正文时请写明 Content-Length。每份不超过 1 MiB。")
        Section("原始协议")
        Box(Modifier.gutter()) { Segments(listOf("HTTPS", "HTTP"), scheme) { scheme = it } }
        Note("只读导入，不触发断点或发送请求。导入后可在「历史 → 离线导入」中回看。")
    }
}

data class Session(val id: String, val rows: List<Json>, val saved: Saved?, val active: Boolean) {
    private val meta = saved?.meta
    val at = saved?.time ?: rows.last().optLong("At")
    val endAt =
        listOfNotNull(
                meta?.endAt?.takeIf { it > 0 },
                rows.maxOfOrNull {
                    it.optLong("At") + it.optLong("Duration") + it.optLong("WaitMs")
                },
            )
            .maxOrNull()
    val count = maxOf(rows.size, saved?.count ?: 0)
    val first = rows.lastOrNull()
    val appId =
        buildSet {
                meta?.primaryApps?.let(::addAll)
                rows.filter { it.str("Parent").isEmpty() }.forEach { add(it.str("App")) }
            }
            .singleOrNull()
            .orEmpty()
    val source = first?.str("Source")?.ifEmpty { null } ?: meta?.source?.ifEmpty { null } ?: "本地存档"
    val offline = source == "离线明文" || source == HAR_SOURCE
    val offlineTitle = first?.title() ?: meta?.offlineTitle?.ifEmpty { null } ?: "离线明文"
    val apps = meta?.apps.orEmpty() + rows.mapNotNull { it.str("App").ifBlank { null } }
    val hosts = meta?.hosts.orEmpty() + rows.mapNotNull { it.str("Host").ifBlank { null } }
    val ips = meta?.ips.orEmpty() + rows.mapNotNull { it.str("IP").ifBlank { null } }
    val replays = maxOf(rows.count { it.str("Parent") != "" }, meta?.replays ?: 0)
    val modified = maxOf(rows.count { it.modified() }, meta?.modified ?: 0)
    val blocked = maxOf(rows.count { it.str("State") == "已阻断" }, meta?.blocked ?: 0)
    val annotated = rows.any { it.annotated() } ||
        (rows.size < (saved?.count ?: 0) && (meta?.annotations ?: 0) > 0)
    val hasActivity =
        replays > 0 || modified > 0 || (meta?.hits ?: 0) > 0 || rows.any { it.hits().isNotEmpty() }

    fun displayTitle(label: (String) -> String) =
        when {
            source == HAR_SOURCE && hosts.size > 1 -> "HAR · ${hosts.size} 个主机"
            offline -> offlineTitle
            rows.isEmpty() && meta == null -> "已保存会话 · " + id.take(6)
            else -> label(appId)
        }

    fun matches(query: String, label: (String) -> String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return true
        return id.contains(q, true) ||
            displayTitle(label).contains(q, true) ||
            hosts.any { it.contains(q, true) } ||
            ips.any { it.contains(q, true) } ||
            apps.any { it.contains(q, true) || label(it).contains(q, true) }
    }
}

@Composable
fun CapApp.sessions(): List<Session> =
    remember(rows, saved, session, debug) {
        val groups = rows.groupBy { it.str("Session") }
        val files = saved.associateBy { it.session }
        (groups.keys + files.keys)
            .map { Session(it, groups[it].orEmpty(), files[it], debug && it == session) }
            .sortedByDescending { it.at }
    }

@Composable
fun SessionRow(app: CapApp, s: Session, action: (String) -> Unit = {}) {
    var menu by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth()
            .clickable { app.open(s.id) }
            .gutter()
            .padding(vertical = 14.dp)
    ) {
        HLine(space = 14) {
            AppIcon(s.appId)
            Column(Modifier.weight(1f)) {
                HLine {
                    Label(
                        s.displayTitle(app::label),
                        Modifier.weight(1f),
                        16,
                        bold = true,
                        lines = 1,
                    )
                    val end = s.endAt
                    Label(
                        stamp(s.at, "HH:mm") + if (end != null) " – " + stamp(end, "HH:mm") else "",
                        color = Body,
                    )
                }
                Gap(5)
                HLine {
                    Label(
                        s.source.sourceLabel() + if (s.active) " · 进行中" else "",
                        Modifier.weight(1f),
                        13,
                        Muted,
                        lines = 1,
                    )
                    if (s.annotated) Pill("有标注", Glyph.Pencil)
                }
            }
        }
        HLine(Modifier.padding(start = 55.dp)) {
            val size =
                s.saved?.file?.length() ?: s.rows.sumOf { it.optLong("Size").coerceAtLeast(0) }
            Label("${s.count} 条记录  ·  ${bytes(size)}", Modifier.weight(1f), 13, Muted)
            if (!s.active) {
                Box {
                    TinyButton(Glyph.EllipsisVertical, "会话操作", Muted, 40, 19) { menu = true }
                    DropdownMenu(menu, { menu = false }) {
                        if (s.rows.isNotEmpty())
                            DropdownMenuItem(
                                text = { Label(if (s.saved == null) "保存" else "更新存档") },
                                onClick = {
                                    menu = false
                                    action("保存")
                                },
                            )
                        DropdownMenuItem(
                            text = { Label("导出") },
                            onClick = {
                                menu = false
                                action("导出")
                            },
                        )
                        DropdownMenuItem(
                            text = { Label("删除", color = Danger) },
                            onClick = {
                                menu = false
                                action("删除")
                            },
                        )
                    }
                }
            }
        }
        if (!s.active) {
            HLine(Modifier.padding(start = 55.dp), 5) {
                val counts = listOf(s.replays to "重放", s.modified to "修改", s.blocked to "阻断")
                Label(
                    counts
                        .filter { it.first > 0 }
                        .joinToString("   ") { "${it.first} 次${it.second}" },
                    Modifier.weight(1f),
                    13,
                    Body,
                )
                if (s.saved == null) Link("保存") { action("保存") }
                else if (s.id in app.dirtySessions) Link("更新存档", Active) { action("保存") }
                Link("导出", icon = Glyph.Upload) { action("导出") }
            }
        }
    }
    DividerLine()
}

@Composable
fun Sessions(app: CapApp, importSample: () -> Unit) {
    val groups = app.sessions()
    var index by rememberSaveable {
        mutableIntStateOf(
            if (groups.any { it.saved != null }) 0
            else if (groups.firstOrNull()?.offline == true) 2 else 1
        )
    }
    var recordings by rememberSaveable { mutableStateOf(false) }
    if (recordings) {
        RecordingsPage(app) { recordings = false }
        return
    }
    var query by rememberSaveable { mutableStateOf("") }
    var want by rememberSaveable { mutableStateOf("") }
    var id by rememberSaveable { mutableStateOf("") }
    var filtered by rememberSaveable { mutableStateOf(false) }
    var annotated by rememberSaveable { mutableStateOf(false) }
    var sort by rememberSaveable { mutableStateOf(false) }
    val shown =
        groups
            .filter { s ->
                (when (index) {
                    0 -> s.saved != null
                    1 -> s.saved == null && !s.offline
                    else -> s.offline
                }) && (!filtered || s.hasActivity) && (!annotated || s.annotated) && s.matches(query, app::label)
            }
            .let { if (sort) it.reversed() else it }
    Column {
        AppBar("会话历史") {
            Link("持续抓包", Active) { recordings = true }
            TinyButton(Glyph.Import, "导入明文记录", onClick = importSample)
            TinyButton(Glyph.EllipsisVertical, "历史选项") { want = "选项" }
        }
        HLine(Modifier.padding(start = 20.dp, end = 8.dp, top = 10.dp, bottom = 14.dp)) {
            Search(query, "搜索应用、域名或会话", Modifier.weight(1f)) { query = it }
            TinyButton(Glyph.ListFilter, "筛选会话", if (filtered || annotated) Active else Ink) { want = "选项" }
        }
        Tabs(listOf("已保存", "临时记录", "离线导入"), index) { index = it }
        LazyColumn(Modifier.fillMaxSize()) {
            if (filtered) item { Link("仅看重放、修改或命中规则 · 清除") { filtered = false } }
            if (annotated) item { Link("仅看有标记或备注的会话 · 清除") { annotated = false } }
            if (shown.isEmpty())
                item {
                    Empty(
                        Glyph.History,
                        "暂无会话",
                        if (index == 2) "导入 HTTP 明文或 HAR 文件后，可在这里回看。" else "会话默认仅在内存中保留，停止后可以手动保存。",
                    ) {
                        if (index == 2)
                            Act(
                                "导入明文记录",
                                Modifier.widthIn(min = 168.dp),
                                Style.Alt,
                                click = importSample,
                            )
                    }
                }
            shown
                .groupBy { stamp(it.at, "yyyyMMdd") }
                .forEach { (day, group) ->
                    item {
                        Gap(10)
                        Section(
                            if (day == stamp(System.currentTimeMillis(), "yyyyMMdd")) "今天"
                            else stamp(group.first().at, "yyyy 年"),
                            stamp(group.first().at, "MM 月 dd 日"),
                        )
                    }
                    items(group, key = { it.id }) { s ->
                        SessionRow(app, s) {
                            id = s.id
                            want = it
                        }
                    }
                }
        }
    }
    val op = want
    when (op) {
        "选项" ->
            Sheet("历史选项", { want = "" }) {
                Section("仅看重放、修改或命中规则") { Toggle(filtered, "筛选会话") { filtered = it } }
                Section("仅看有标记或备注的会话") { Toggle(annotated, "仅看有标注的会话") { annotated = it } }
                Section("按最早时间排序") { Toggle(sort, "按最早时间排序") { sort = it } }
                Note("临时记录仅保留在内存中。已保存的会话可在重启后打开。")
            }
        "导出" -> ExportSheet(app, id) { want = "" }
        "保存",
        "删除" ->
            Confirm(
                op + "会话",
                if (op == "保存") "原始头部、Cookie 和正文将保存在应用私有目录。再次保存会更新存档。" else "将删除内存记录与本地存档，无法撤销。",
                op,
                { want = "" },
            ) {
                if (op == "保存")
                    app.work {
                        app.save(id)
                        index = 0
                    }
                else app.remove(id)
            }
    }
}

@Composable
fun HistorySaveAction(app: CapApp) {
    val session = app.viewedSession
    val exists = app.saved.any { it.session == session }
    if (exists && session !in app.dirtySessions || app.debug && session == app.session || app.viewedRows.isEmpty()) return
    var confirm by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val label = if (exists) "更新存档" else "保存会话"
    if (saving) Label("保存中", color = Muted)
    else Link(if (exists) "更新" else "保存", Active) { confirm = true }
    if (confirm)
        Confirm(
            label,
            "原始请求、响应和备注可能包含敏感信息，将保存在应用私有目录。",
            "保存到本机",
            { confirm = false },
        ) {
            saving = true
            app.work {
                try {
                    app.save(session)
                } finally {
                    saving = false
                }
            }
        }
}

val sensitiveHeaders =
    setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "set-cookie",
        "x-api-key",
        "x-auth-token",
    )

data class ExportCopy(
    val data: ByteArray,
    val count: Int,
    val partial: Int,
    val preview: List<String>,
    val comments: Int,
)

fun exportCopy(source: ByteArray, mask: Boolean, includeComments: Boolean = false): ExportCopy {
    val archive = Json(String(source))
    val rows = archive.getJSONArray("Rows").objects()
    val preview = linkedSetOf<String>()
    val comments = rows.count { it.str("Comment").isNotEmpty() } + (archive.optJSONArray("Moments")?.length() ?: 0)
    if (!includeComments) archive.remove("Moments")
    if (!includeComments) rows.forEach { it.remove("Comment") }
    for (row in rows) for (key in listOf("Request", "Response", "Sent", "Delivered")) {
        val message = row.optJSONObject(key) ?: continue
        for (group in listOf("Headers", "Trailers")) {
            val headers = message.optJSONObject(group) ?: continue
            for (name in headers.keys().asSequence().toList()) {
                if (name.lowercase() !in sensitiveHeaders) continue
                val values = headers.optJSONArray(name) ?: continue
                for (i in 0 until values.length()) {
                    if (mask) values.put(i, "••••••")
                    if (preview.size < 30) preview.add(name + ": " + values.getString(i).take(120))
                }
            }
        }
    }
    return ExportCopy(
        if (mask || !includeComments && comments > 0) archive.toString().toByteArray() else source,
        rows.size,
        rows.count { it.optBoolean("Partial") },
        preview.toList(),
        comments,
    )
}

@Composable
private fun ExportSheet(app: CapApp, id: String, close: () -> Unit) {
    var har by rememberSaveable { mutableStateOf(false) }
    if (har) {
        HarExportSheet(app, id, close = close, switchToJSON = { har = false })
        return
    }
    var mask by rememberSaveable { mutableStateOf(true) }
    var includeComments by rememberSaveable { mutableStateOf(false) }
    var all by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val copy by
        key(mask, includeComments, id) {
            produceState<ExportCopy?>(null) {
                value = null
                try {
                    value =
                        withContext(Dispatchers.IO) {
                            val file = app.saved.find { it.session == id }
                            exportCopy(file?.file?.readBytes() ?: app.archive(id), mask, includeComments)
                        }
                } catch (e: java.util.concurrent.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    app.message = e.message ?: "读取失败"
                    close()
                }
            }
        }
    val export =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            busy = false
            if (uri != null)
                app.work {
                    val data = checkNotNull(copy) { "请重新选择保存位置" }.data
                    withContext(Dispatchers.IO) {
                        checkNotNull(app.contentResolver.openOutputStream(uri, "wt")).use {
                            it.write(data)
                        }
                    }
                    app.message = "已导出 JSON 文件"
                    close()
                }
        }
    Sheet("导出会话", close) {
        Gap(10)
        Box(Modifier.gutter()) { Segments(listOf("JSON", "HAR 1.2"), 0) { har = it == 1 } }
        Note(
            if (copy == null) "准备预览…"
            else
                "${copy?.count} 条记录" +
                    if (app.saved.any { it.session == id }) "  ·  上次保存的版本" else ""
        )
        InfoRow("记录版本", "原始与修改版本")
        if ((copy?.comments ?: 0) > 0) {
            Section("包含备注", "${copy?.comments} 条") {
                Toggle(includeComments, "包含备注", !busy) { includeComments = it }
            }
            if (includeComments) Note("备注和时间标记将按原文导出，请先核对敏感信息。", true)
            else Note("默认移除备注和时间标记。")
        }
        Gap(12)
        Section("遮盖敏感头部和尾部字段") { Toggle(mask, "遮盖敏感头", !busy) { mask = it } }
        Note(if (mask) "只遮盖导出副本，本机保留原始记录。" else "导出文件将包含原始认证信息。", !mask)
        Gap(10)
        val preview = copy?.preview.orEmpty()
        Section(if (mask) "脱敏预览" else "原值预览") {
            if (preview.size > 2) Link(if (all) "收起" else "展开样本") { all = !all }
        }
        Label(
            preview.take(if (all) 30 else 2).joinToString("\n").ifEmpty { "未发现已知敏感头" },
            Modifier.fillMaxWidth().background(Base).gutter().padding(vertical = 15.dp),
            14,
            Body,
            mono = true,
        )
        Gap(16)
        Note(
            (if ((copy?.partial ?: 0) > 0) "${copy?.partial} 条内容不完整，只导出已抓取的部分。\n" else "") +
                "地址、正文、DNS 查询和长连接消息仍可能包含敏感数据。",
            true,
        )
        Gap(14)
        Footer("选择保存位置", "取消", close, copy != null && !busy) {
            busy = true
            export.launch("AxiomCap-${id.take(8)}.json")
        }
    }
}

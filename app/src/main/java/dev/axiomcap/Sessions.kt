package dev.axiomcap

import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
fun Sessions(app: CapApp) {
    var want by remember { mutableStateOf("") }
    var id by rememberSaveable { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }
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
                    app.tab = 0
                    app.selected = out.str("ID")
                }
        }
    val export =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            if (uri != null)
                app.work {
                    val saved = app.saved.find { it.session == id }
                    val bytes =
                        if (saved != null) withContext(Dispatchers.IO) { saved.file.readBytes() }
                        else app.archive(id)
                    withContext(Dispatchers.IO) {
                        checkNotNull(app.contentResolver.openOutputStream(uri)).use {
                            it.write(bytes)
                        }
                    }
                    app.message = "已导出 JSON 文件"
                }
        }
    val actionForSession = want
    if (want != "")
        Confirm(
            want + "会话",
            when (want) {
                "删除" -> "将删除该会话的内存记录与本地存档，无法撤销。"
                "保存" -> "会话含原始头部、Cookie 和正文，保存在应用私有目录。再次保存会更新该存档。"
                else -> "导出完整 JSON，可能含认证信息、Cookie 与正文。已存档的会话导出上次保存版本。"
            },
            want,
            { want = "" },
        ) {
            when (actionForSession) {
                "保存" -> app.save(id)
                "删除" -> app.remove(id)
                else -> export.launch("AxiomCap-${id.take(8)}.json")
            }
        }
    val groups = app.rows.groupBy { it.str("Session") }
    val files = app.saved.associateBy { it.session }
    val ids =
        (groups.keys + files.keys).sortedByDescending {
            files[it]?.time ?: groups[it]?.last()?.optLong("At") ?: 0
        }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Gap,
    ) {
        item {
            Panel {
                HLine {
                    Label(
                        "离线明文",
                        size = 16,
                        color = Ink,
                        bold = true,
                        modifier = Modifier.weight(1f),
                    )
                    Link(if (importing) "收起" else "导入样本") { importing = !importing }
                }
                if (importing) {
                    Label(
                        "选择已获授权的 HTTP/1.x 原始请求文件，可紧接一条对应响应。每份不超过 1 MiB，不含日志前缀。下方选择原始协议。",
                        size = 13,
                        color = Muted,
                    )
                    Tabs(listOf("HTTPS", "HTTP"), scheme) { scheme = it }
                    Act("选择明文文件", Modifier.fillMaxWidth()) { picker.launch(arrayOf("*/*")) }
                    Label("只读导入，不触发断点或发送请求。", size = 13, color = Muted)
                }
            }
        }
        item { Label("记录默认仅在内存保留。停止后可手动保存会话，已保存内容可在应用重启后查看。", size = 14, color = Muted) }
        if (ids.isEmpty()) item { Empty(Glyph.History, "暂无会话", "完成一次抓包后，在这里查看与保存记录") }
        items(ids, key = { it }) { sid ->
            val rows = groups[sid]
            val saved = files[sid]
            val active = sid == app.session && app.running
            fun ask(op: String) {
                id = sid
                want = op
            }
            Panel(onClick = { app.open(sid) }) {
                HLine {
                    Label(
                        stamp(saved?.time ?: rows!!.last().optLong("At"), "MM-dd  HH:mm:ss"),
                        size = 16,
                        color = Ink,
                        bold = true,
                        modifier = Modifier.weight(1f),
                    )
                    Badge(
                        when {
                            active -> "进行中"
                            saved != null -> "已保存"
                            else -> "内存"
                        },
                        if (active || saved != null) Pine else Muted,
                    )
                    IconLine(Glyph.Arrow, Muted, 18)
                }
                Label(
                    "${rows?.size ?: saved?.count} 条记录  ·  " +
                        (rows?.last()?.str("Source") ?: "本地存档"),
                    size = 13,
                    color = Muted,
                )
                if (!active)
                    HLine {
                        if (rows != null) Link(if (saved == null) "保存" else "更新存档") { ask("保存") }
                        Link("导出") { ask("导出") }
                        Spacer(Modifier.weight(1f))
                        Link("删除", Danger) { ask("删除") }
                    }
            }
        }
    }
}

package dev.netlab

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun Library(
    model: LabModel, library: List<Sample>,
    scene: Scene?, select: (Scene?) -> Unit, query: String, search: (String) -> Unit,
    typing: Boolean, onTarget: () -> Unit, onEdit: (Sample) -> Unit,
) {
    val groups = remember(library) { library.groupBy { it.scene } }
    val singleGroup = groups.size == 1
    val matches = remember(library, scene, query) {
        if (scene != null) groups[scene].orEmpty() else library.filter { it.matches(query) }
    }
    val overview = scene == null && query.isBlank() && !singleGroup
    val enabled = model.running == null
    val focus = LocalFocusManager.current
    val indexState = key(model.target) { rememberLazyListState() }
    val resultsState = key(model.target, scene, query) { rememberLazyListState() }
    fun send(samples: List<Sample>) {
        focus.clearFocus()
        model.send(samples)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (scene != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { select(null) }, modifier = Modifier.semantics {
                    contentDescription = "返回请求库"
                }) {
                    Canvas(Modifier.size(20.dp)) {
                        val w = size.width
                        drawPath(Path().apply {
                            moveTo(w * .85f, w / 2)
                            lineTo(w * .15f, w / 2)
                            moveTo(w * .5f, w * .15f)
                            lineTo(w * .15f, w / 2)
                            lineTo(w * .5f, w * .85f)
                        }, Mint, style = Stroke(2.dp.toPx()))
                    }
                }
                Text(scene.title, Modifier.weight(1f).padding(end = 6.dp), fontWeight = Bold, fontSize = 17.sp)
                if (matches.any { it.editable }) Text("长按编辑", color = Muted, fontSize = 12.sp)
            }
        } else if (!singleGroup) {
            Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    query, search, Modifier.weight(1f), singleLine = true, shape = Round,
                    placeholder = { Text("搜索场景、方法或路径", fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = {
                        Canvas(Modifier.size(18.dp)) {
                            drawCircle(Muted, size.width * .35f, Offset(size.width * .4f, size.height * .4f),
                                style = Stroke(1.6.dp.toPx()))
                            drawLine(Muted, Offset(size.width * .66f, size.height * .66f),
                                Offset(size.width, size.height), strokeWidth = 1.6.dp.toPx())
                        }
                    },
                    trailingIcon = if (query.isEmpty()) null else {
                        { IconButton(onClick = { search("") }) {
                            Text("×", Modifier.semantics { contentDescription = "清空搜索" }, fontSize = 24.sp)
                        } }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                )
            }
        }
        LazyColumn(state = if (overview) indexState else resultsState,
            contentPadding = PaddingValues(bottom = 14.dp)) {
            if (matches.isEmpty()) {
                item {
                    Text("没有匹配的请求", Modifier.padding(vertical = 12.dp), fontWeight = Bold)
                    if (!model.target.echo) TextButton(onClick = onTarget, enabled = enabled) {
                        Text("切换到 NetLab 回显服务，查看完整场景")
                    }
                }
                return@LazyColumn
            }
            if (!typing) item {
                if (singleGroup) Spacer(Modifier.height(12.dp))
                val title = when {
                    scene != null -> "发送本组"
                    query.isNotBlank() -> "发送匹配项"
                    else -> "发送全部"
                }
                val count = if (overview) "${groups.size} 组  ·  共 ${matches.size} 项" else "依次发送 ${matches.size} 项"
                SendBar(title, count, enabled) { send(matches) }
                if (singleGroup) {
                    Text("每项最多等待 135 秒，可处理请求和响应断点。", Modifier.padding(vertical = 10.dp),
                        color = Muted, fontSize = 13.sp)
                } else {
                    BreakpointToggle(model)
                }
            }
            if (overview) {
                if (model.target == Target.Public) {
                    library.firstOrNull { it.method == "GET" && it.url.startsWith("http://") }?.let { plain ->
                        item { SampleRow(plain, enabled, onEdit) { send(listOf(plain)) } }
                    }
                }
                if (!model.target.echo) item {
                    TextButton(onClick = onTarget, enabled = enabled) {
                        Text("用本地服务测试商城、插件和 RPC  ›")
                    }
                }
                // Keep the top index when the send bar reappears after the keyboard closes.
                groups.forEach { (group, entries) ->
                    item {
                        GroupRow(group, entries, model.target, enabled, open = {
                            focus.clearFocus()
                            select(group)
                        }, send = { send(entries) })
                    }
                }
            } else {
                items(matches) { sample ->
                    SampleRow(sample, enabled, onEdit) { send(listOf(sample)) }
                }
            }
        }
    }
}

@Composable
fun BreakpointToggle(model: LabModel) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .clickable(enabled = model.running == null) { model.waitForBreakpoints = !model.waitForBreakpoints },
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = model.waitForBreakpoints, onCheckedChange = null,
            enabled = model.running == null, modifier = Modifier.padding(start = 3.dp, end = 10.dp))
        Text("等待断点", fontSize = 14.sp)
        Spacer(Modifier.weight(1f))
        Text(if (model.waitForBreakpoints) "HTTP 最长 135 秒" else "HTTP 最长 12 秒",
            color = Muted, fontSize = 12.sp)
    }
}

@Composable
private fun SendBar(title: String, count: String, enabled: Boolean, send: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(Round).background(Color(0xff19352e))
        .clickable(enabled = enabled, onClick = send).padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(36.dp)) {
            drawCircle(Mint)
            val w = size.width
            drawPath(Path().apply {
                moveTo(w * .4f, w * .31f)
                lineTo(w * .7f, w * .5f)
                lineTo(w * .4f, w * .69f)
                close()
            }, Background)
        }
        Column(Modifier.padding(vertical = 12.dp, horizontal = 12.dp).weight(1f)) {
            Text(title, fontSize = 18.sp, fontWeight = Bold, color = Mint)
            Text(count, fontSize = 13.sp, color = Color(0xffaed2c4))
        }
        PacketArt()
    }
}

private fun Scene.description(target: Target) = when (this) {
    Scene.HTTP -> "7 种方法、表单、文件与 Cookie"
    Scene.Parameters -> "空值、重复键、Base64 与 XML"
    Scene.Shop -> "对比库存 12 → 9，追踪 503 后的恢复"
    Scene.Plugins -> "GraphQL、业务状态码和被动检查"
    Scene.Protobuf -> if (target.echo) "原始消息、Gzip 压缩与残缺数据" else "发送二进制 Item，查看字段编号"
    Scene.RPC -> if (target.localServices) "gRPC、gRPC-Web 与 Connect" else "gRPC-Web 与 Connect"
    Scene.Streams -> listOfNotNull("NDJSON", "SSE".takeIf { target.echo },
        "WebSocket".takeIf { target.socket.isNotBlank() }, "MQTT".takeIf { target.localServices }).joinToString("、")
    Scene.Transfer -> if (target.echo) "4 种压缩、大文件上传与限速" else "Gzip、二进制下载与 2 秒延迟"
    Scene.Cache -> if (target.echo) "304 缓存命中、206 分段和重定向" else "302 重定向、204、404 和 500"
    Scene.DNS -> "DoH 的 GET 和 POST 编码对照"
    Scene.Pinning -> "NSC <pin-set>、自定义 TrustManager 与 OkHttp 固定"
    Scene.Acceptance, Scene.Custom -> ""
}

@Composable
private fun GroupRow(
    group: Scene, entries: List<Sample>, target: Target, enabled: Boolean, open: () -> Unit, send: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().clickable(onClick = open).padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(start = 3.dp, end = 6.dp)) {
            Text(group.title + "  ›", fontSize = 17.sp, fontWeight = Bold)
            Text(group.description(target), Modifier.padding(top = 3.dp), color = Muted,
                maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 13.sp, lineHeight = 19.sp)
        }
        TextButton(onClick = send, enabled = enabled,
            colors = ButtonDefaults.textButtonColors(containerColor = Panel), modifier = Modifier.semantics {
            contentDescription = "发送${group.title}组的 ${entries.size} 项请求"
        }) { Text("发送 ${entries.size} 项", fontSize = 13.sp) }
    }
    HorizontalDivider(color = Line)
}

@Composable
private fun SampleRow(sample: Sample, enabled: Boolean, onEdit: (Sample) -> Unit, send: () -> Unit) {
    Column(Modifier.fillMaxWidth().combinedClickable(
        enabled = enabled, onClickLabel = "发送${sample.title}", onClick = send,
        onLongClickLabel = if (sample.editable) "复制到自定义编辑" else "查看编辑限制",
        onLongClick = { onEdit(sample) },
    ).padding(vertical = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Method(sample.method)
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(sample.title, fontWeight = FontWeight.Medium, fontSize = 16.sp)
                Text(sample.path, Modifier.padding(top = 2.dp), color = Muted, fontFamily = Mono,
                    fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Canvas(Modifier.padding(end = 6.dp).size(18.dp)) {
                val w = size.width
                drawPath(Path().apply {
                    moveTo(0f, 0f); lineTo(w, w / 2); lineTo(0f, w); lineTo(w * .2f, w / 2)
                    close(); moveTo(w * .2f, w / 2); lineTo(w * .55f, w / 2)
                }, if (enabled) Mint else Line, style = Stroke(1.5.dp.toPx()))
            }
        }
        Text(sample.hint, Modifier.padding(top = 7.dp), fontSize = 13.sp, color = Muted, lineHeight = 19.sp)
    }
    HorizontalDivider(color = Line)
}

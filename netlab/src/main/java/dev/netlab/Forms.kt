package dev.netlab

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
private fun Field(label: String, value: String, lines: Int = 1, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = lines == 1, minLines = lines, maxLines = if (lines == 1) 1 else 8,
        keyboardOptions = KeyboardOptions(keyboardType = if (lines == 1) KeyboardType.Uri else KeyboardType.Text),
        textStyle = LocalTextStyle.current.copy(fontFamily = Mono, fontSize = 14.sp)
    )
}

@Composable
fun Composer(model: LabModel) {
    val draft = model.draft
    val focus = LocalFocusManager.current
    var error by remember(draft) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            methods.forEach { method ->
                FilterChip(selected = method == draft.method, onClick = { model.draft = draft.copy(method = method) },
                    label = { Text(method, fontFamily = Mono) })
            }
        }
        Field("请求地址", draft.url) { model.draft = draft.copy(url = it) }
        Field("请求头 · 每行一个 Name: Value", draft.headers, 3) { model.draft = draft.copy(headers = it) }
        if (draft.allowsBody) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BodyFormat.entries.forEach { format ->
                    FilterChip(selected = format == draft.format, onClick = {
                        model.draft = draft.copy(format = format)
                    }, label = { Text(format.label) })
                }
            }
            Field("请求体 · ${draft.format.label}", draft.body, 4) { model.draft = draft.copy(body = it) }
            if (draft.format != BodyFormat.Text) {
                Text("按所选格式解码后发送原始字节。可在请求头指定 Content-Type。", color = Muted, fontSize = 13.sp)
            }
        }
        BreakpointToggle(model)
        Text("仅向授权的测试地址发送数据，请勿填写真实凭据。", color = Muted, fontSize = 13.sp)
        error?.let { Text(it, color = Coral) }
        Button(
            onClick = {
                focus.clearFocus()
                runCatching { draft.sample() }.onSuccess { model.send(listOf(it)) }
                    .onFailure { error = it.message ?: "请检查请求内容" }
            },
            enabled = model.running == null, shape = Round, modifier = Modifier.fillMaxWidth().height(52.dp)
        ) { Text("发送 ${draft.method}", fontWeight = Bold, fontSize = 16.sp) }
    }
}

@Composable
private fun Sheet(title: String, onClose: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(16.dp).widthIn(max = 580.dp).fillMaxWidth(), shape = Round, color = Panel) {
            Column(Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), fontWeight = Bold, fontSize = 19.sp)
                    TextButton(onClick = onClose) { Text("关闭") }
                }
                Column(Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
            }
        }
    }
}

@Composable
fun TargetDialog(model: LabModel, onClose: () -> Unit) {
    var base by rememberSaveable { mutableStateOf(model.target.base) }
    var ws by rememberSaveable { mutableStateOf(model.target.socket) }
    var echo by rememberSaveable { mutableStateOf(model.target.echo) }
    var lan by rememberSaveable { mutableStateOf(model.target.lanHost != null) }
    var host by rememberSaveable { mutableStateOf(model.target.lanHost.orEmpty()) }
    var error by remember(base, ws, echo, lan, host) { mutableStateOf<String?>(null) }
    Sheet("测试目标", onClose) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                "公共" to Target.Public, "模拟器" to Target.Emulator,
                "USB" to Target.Usb, "验收" to Target.Acceptance
            ).forEach { (label, target) ->
                FilterChip(selected = !lan && base == target.base && ws == target.socket && echo == target.echo, onClick = {
                    lan = false
                    base = target.base
                    ws = target.socket
                    echo = target.echo
                }, label = { Text(label) })
            }
            FilterChip(selected = lan, onClick = { lan = true }, label = { Text("局域网") })
        }
        if (lan) {
            Field("电脑的局域网 IPv4 地址", host) { host = it }
        } else {
            Field("HTTP(S) 根地址", base) {
                if (it != base) {
                    if (ws in listOf(Target.Public.socket, Target.Emulator.socket, Target.Usb.socket)) ws = ""
                    echo = Target(it.trim().trimEnd('/'), "").echo
                }
                base = it
            }
            Field("WebSocket 回显地址 · 留空停用", ws) { ws = it }
        }
        if (!lan && base !in listOf(Target.Acceptance.base, Target.Public.base, Target.Emulator.base, Target.Usb.base)) {
            Row(Modifier.fillMaxWidth().clickable { echo = !echo }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = echo, onCheckedChange = { echo = it })
                Text("自建服务支持 NetLab 专用路径")
            }
        }
        Text(when {
            lan -> "在同一可信网络的电脑上运行 uv run netlab/echo.py --lan 电脑IP。仅使用 HTTP 和 WS 的 8765 端口，服务无需认证。"
            base == Target.Acceptance.base && ws.isBlank() ->
                "模拟器专用。在电脑上运行 python3 tools/origin.py，可测试断点、重放、拦截和弱网。"
            base == Target.Emulator.base -> "在电脑上运行 uv run netlab/echo.py。HTTP 和 WS 使用 8765，原生 gRPC 使用 8766，MQTT 使用 8767。"
            base == Target.Usb.base -> "运行 uv run netlab/echo.py。用 adb reverse tcp:8765 tcp:8765 转发，8766 和 8767 也按相同方式处理。回环流量可能绕过 VPN。"
            echo -> "只对自建的 NetLab 回显服务启用。包含模拟个人信息、口令等虚构数据。"
            base == Target.Public.base -> "公共服务可能记录请求。选择模拟器或 USB，配合 netlab/echo.py 测试完整的 Protobuf、RPC、商城和插件场景。"
            else -> "使用兼容 httpbin 的路径。请核对 HTTP 与 WebSocket 两个目标。"
        }, color = Muted, fontSize = 13.sp)
        if (Build.VERSION.SDK_INT >= 37) {
            val context = LocalContext.current
            val permission = Manifest.permission.ACCESS_LOCAL_NETWORK
            var granted by remember {
                mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
            }
            val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
            if (!granted) OutlinedButton(onClick = { launcher.launch(permission) }) { Text("允许访问局域网") }
        }
        error?.let { Text(it, color = Coral) }
        Button(onClick = {
            runCatching {
                val target = if (lan) Target.lan(host.trim()) else Target(base.trim().trimEnd('/'), ws.trim(), echo)
                model.changeTarget(target)
            }.onSuccess { onClose() }
                .onFailure { error = it.message ?: "请检查地址" }
        }, modifier = Modifier.fillMaxWidth()) { Text("保存目标") }
    }
}

@Composable
fun History(model: LabModel, show: (Record) -> Unit) {
    if (model.history.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("还没有记录，去请求库发送一条试试", color = Muted)
        }
        return
    }
    val batch = model.history.firstOrNull { it.batchId != null }?.batchId
    val changed = model.history.filter { it.error != null || it.difference != null }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    val records = when (filter) {
        1 -> if (batch == null) model.history else model.history.filter { it.batchId == batch }
        2 -> changed
        else -> model.history
    }
    LazyColumn(contentPadding = PaddingValues(horizontal = 18.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("仅保留本次运行的最近 60 条", Modifier.weight(1f), fontSize = 13.sp, color = Muted)
                TextButton(onClick = model::clear, enabled = model.running == null) { Text("清空") }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = filter == 0, onClick = { filter = 0 }, label = { Text("全部") })
                if (batch != null) FilterChip(selected = filter == 1, onClick = { filter = 1 },
                    label = { Text("最近一组") })
                FilterChip(selected = filter == 2, onClick = { filter = 2 },
                    label = { Text("变化与失败  ${changed.size}") })
            }
            if (filter == 2) Text("显示发送失败、状态码或类型与预设不同，以及正文与回显服务摘要不符的请求。",
                Modifier.padding(vertical = 8.dp), fontSize = 13.sp, color = Muted)
        }
        items(records) { record ->
            Column(Modifier.fillMaxWidth().clickable { show(record) }.padding(vertical = 13.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Method(record.sample.method)
                    Text(record.sample.title, Modifier.weight(1f).padding(horizontal = 12.dp))
                    Status(record)
                }
                Text(record.sample.url, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                record.difference?.let { Text(it, fontSize = 13.sp, color = Coral) }
                Text("${record.time}   ${record.elapsedMs} ms   #${record.id}" +
                    (record.batchId?.let { "  ·  组 $it" } ?: ""), color = Muted,
                    fontFamily = Mono, fontSize = 12.sp)
            }
            HorizontalDivider(color = Line)
        }
    }
}

@Composable
fun DetailDialog(record: Record, onClose: () -> Unit, onEdit: (Sample) -> Unit) {
    Sheet(record.sample.title, onClose) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Method(record.sample.method)
            Status(record)
            Text("${record.elapsedMs} ms", color = Muted, fontSize = 13.sp)
        }
        if (record.sample.hint.isNotEmpty()) Text(record.sample.hint, fontSize = 14.sp, color = Muted)
        record.difference?.let { Text(it, color = Coral, fontSize = 14.sp) }
        if (record.sample.editable) OutlinedButton(onClick = { onEdit(record.sample) }, modifier = Modifier.fillMaxWidth()) {
            Text("复制到自定义编辑")
        }
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Section("请求  ·  ${record.time}", record.sample.url + "\n" + record.sent)
                record.error?.let { Section("发送失败", it) }
                record.response?.let { response ->
                    Section("响应  ·  ${response.protocol}", response.headers)
                    val bytes = if (response.truncated) "超过 ${response.bytes} B，已截断" else "${response.bytes} B"
                    Section("内容预览  ·  $bytes", response.preview.ifEmpty { "无响应体" })
                }
            }
        }
    }
}

@Composable
private fun Section(title: String, text: String) {
    Text(title, color = Mint, fontSize = 14.sp, fontWeight = Bold)
    Text(text.trimEnd(), fontFamily = Mono, fontSize = 12.sp, lineHeight = 18.sp)
}

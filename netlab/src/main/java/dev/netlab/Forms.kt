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
            Field("请求体 · UTF-8", draft.body, 4) { model.draft = draft.copy(body = it) }
        }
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
    var error by remember(base, ws) { mutableStateOf<String?>(null) }
    Sheet("测试目标", onClose) {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                "公共" to Target.Public, "模拟器" to Target.Emulator,
                "USB" to Target.Usb, "验收" to Target.Acceptance
            ).forEach { (label, target) ->
                FilterChip(selected = base == target.base && ws == target.socket, onClick = {
                    base = target.base
                    ws = target.socket
                }, label = { Text(label) })
            }
        }
        Field("HTTP(S) 根地址", base) {
            if (it != base && ws == Target.Public.socket) ws = ""
            base = it
        }
        Field("WebSocket 回显地址 · 留空停用", ws) { ws = it }
        Text(when {
            base == Target.Acceptance.base && ws.isBlank() ->
                "模拟器专用。在电脑上运行 python3 tools/origin.py，可测试断点、重放、拦截和弱网。"
            base == Target.Emulator.base -> "请先在电脑上运行 netlab/echo.py。"
            base == Target.Usb.base -> "请先运行 netlab/echo.py 和 adb reverse tcp:8765 tcp:8765。"
            else -> "请求库会向以上地址发送示例数据。公共服务需联网，可能记录请求。"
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
            val target = Target(base.trim().trimEnd('/'), ws.trim())
            runCatching { model.changeTarget(target) }.onSuccess { onClose() }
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
    LazyColumn(contentPadding = PaddingValues(horizontal = 18.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("仅保留本次运行的最近 60 条", Modifier.weight(1f), fontSize = 13.sp, color = Muted)
                TextButton(onClick = model::clear, enabled = model.running == null) { Text("清空") }
            }
        }
        items(model.history) { record ->
            Column(Modifier.fillMaxWidth().clickable { show(record) }.padding(vertical = 13.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Method(record.sample.method)
                    Text(record.sample.title, Modifier.weight(1f).padding(horizontal = 12.dp))
                    Status(record)
                }
                Text(record.sample.url, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${record.time}   ${record.elapsedMs} ms   #${record.id}", color = Muted,
                    fontFamily = Mono, fontSize = 12.sp)
            }
            HorizontalDivider(color = Line)
        }
    }
}

@Composable
fun DetailDialog(record: Record, onClose: () -> Unit) {
    Sheet(record.sample.title, onClose) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Method(record.sample.method)
            Status(record)
            Text("${record.elapsedMs} ms", color = Muted, fontSize = 13.sp)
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

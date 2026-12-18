package dev.netlab

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import okhttp3.HttpUrl.Companion.toHttpUrl

class MainActivity : ComponentActivity() {
    private val model by viewModels<LabModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = Mint, onPrimary = Background, surface = Panel,
                secondaryContainer = Color(0xff244538), onSecondaryContainer = Mint,
                background = Background, onSurface = Ink, onSurfaceVariant = Muted,
                outline = Color(0xff445264), error = Coral
            )) { Surface(color = Background, contentColor = Ink) { NetLab(model) } }
        }
    }
}

val Background = Color(0xff0e1219)
val Panel = Color(0xff191f29)
val Line = Color(0xff262e39)
val Ink = Color(0xfff0f5fa)
val Muted = Color(0xff9aa9bd)
val Mint = Color(0xff99f9ba)
val Coral = Color(0xffff9391)
val Mono = FontFamily.Monospace
val Bold = FontWeight.Bold
val Round = RoundedCornerShape(16.dp)

@Composable
private fun NetLab(model: LabModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var settings by rememberSaveable { mutableStateOf(false) }
    var detail by remember { mutableStateOf<Record?>(null) }
    var pendingEdit by remember { mutableStateOf<Pair<String, Draft>?>(null) }
    var scene by rememberSaveable(model.target) { mutableStateOf<Scene?>(null) }
    var query by rememberSaveable(model.target) { mutableStateOf("") }
    val running = model.running
    val latest = model.latest
    val library = remember(model.target) { samples(model.target) }
    val typing = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    val focus = LocalFocusManager.current
    val context = LocalContext.current
    fun edit(draft: Draft) {
        pendingEdit = null
        model.draft = draft
        detail = null
        tab = 1
    }
    fun copySample(sample: Sample) {
        focus.clearFocus()
        val draft = sample.toDraft()
        when {
            draft == null -> Toast.makeText(context, "此请求不支持自定义编辑", Toast.LENGTH_SHORT).show()
            model.hasCustomDraft && model.draft != draft -> pendingEdit = sample.title to draft
            else -> edit(draft)
        }
    }

    BackHandler(tab != 0 || scene != null || query.isNotEmpty()) {
        when {
            tab != 0 -> tab = 0
            scene != null -> scene = null
            else -> query = ""
        }
    }

    Column(Modifier.fillMaxSize().background(Background).safeDrawingPadding().imePadding()) {
        if (!typing) Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.ic_netlab), null, Modifier.size(36.dp))
            Text("NetLab", Modifier.padding(start = 10.dp, end = 16.dp), fontSize = 24.sp, fontWeight = Bold)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { settings = true }, enabled = running == null) {
                val label = when (model.target) {
                    Target.Acceptance -> "验收"
                    Target.Emulator -> "模拟器"
                    Target.Usb -> "USB"
                    else -> model.target.base.toHttpUrl().host
                }
                Text("目标  ·  $label", Modifier.weight(1f, fill = false),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = Muted, fontSize = 13.sp)
                Text("  ▾", color = Mint)
            }
        }
        Row(Modifier.fillMaxWidth()) {
            listOf("请求库", "自定义", "记录  ${model.history.size}").forEachIndexed { i, label ->
                val selected = i == tab
                Column(Modifier.weight(1f).clickable { tab = i }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(label, Modifier.padding(vertical = 12.dp), color = if (selected) Mint else Muted,
                        fontWeight = if (selected) Bold else FontWeight.Normal, fontSize = 15.sp)
                    Spacer(Modifier.width(36.dp).height(3.dp).background(if (selected) Mint else Color.Transparent, Round))
                }
            }
        }
        HorizontalDivider(color = Line)
        Box(Modifier.weight(1f)) {
            when (tab) {
                0 -> Library(model, library, scene, { scene = it }, query, { query = it }, typing,
                    onTarget = { settings = true }, onEdit = ::copySample)
                1 -> Composer(model)
                else -> History(model) { detail = it }
            }
        }
        if (running != null || !typing && tab != 2 && (latest != null || model.summary != null)) {
            Row(Modifier.fillMaxWidth().background(Panel).clickable(enabled = running == null) {
                if (model.summary != null) tab = 2 else detail = latest
            }.padding(start = 20.dp, end = 10.dp).heightIn(min = 66.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (running != null) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(running, Modifier.weight(1f).padding(start = 12.dp), fontSize = 14.sp)
                    TextButton(onClick = model::stop) { Text("停止", color = Coral) }
                } else if (model.summary != null) {
                    Text(model.summary.orEmpty(), Modifier.weight(1f))
                    Text("查看记录  ›", Modifier.padding(end = 10.dp), color = Mint, fontSize = 14.sp)
                } else if (latest != null) {
                    Status(latest)
                    Text(latest.sample.title, Modifier.padding(start = 12.dp).weight(1f), fontSize = 14.sp)
                    Text("${latest.elapsedMs} ms  ›", Modifier.padding(end = 10.dp), color = Muted, fontSize = 13.sp)
                }
            }
        }
    }
    if (settings) TargetDialog(model, onClose = { settings = false })
    if (pendingEdit == null) detail?.let { record ->
        DetailDialog(record, onClose = { detail = null }, onEdit = ::copySample)
    }
    pendingEdit?.let { (title, replacement) ->
        AlertDialog(
            onDismissRequest = { pendingEdit = null },
            title = { Text("替换自定义草稿？") },
            text = { Text("当前草稿已有内容。替换后可继续编辑「$title」，不会自动发送。") },
            confirmButton = { TextButton(onClick = { edit(replacement) }) { Text("替换草稿") } },
            dismissButton = { TextButton(onClick = { pendingEdit = null }) { Text("保留草稿") } }
        )
    }
}

@Composable
fun PacketArt() {
    Canvas(Modifier.size(78.dp, 69.dp)) {
        scale(size.width / 100, Offset.Zero) {
            for (i in 2 downTo 0) {
                val y = 16f + i * 13
                val layer = Path().apply {
                    moveTo(13f, y + 15); lineTo(45f, y); lineTo(77f, y + 15); lineTo(45f, y + 30); close()
                }
                drawPath(layer, Color(0xff234e40))
                drawPath(layer, Mint.copy(alpha = 1f - i * .32f), style = Stroke(1.5f))
            }
            drawLine(Mint, Offset(33f, 31f), Offset(57f, 31f), strokeWidth = 2f)
            drawLine(Mint, Offset(49f, 26f), Offset(57f, 31f), strokeWidth = 2f)
            drawLine(Mint, Offset(49f, 36f), Offset(57f, 31f), strokeWidth = 2f)
        }
    }
}

@Composable
fun Method(method: String) {
    val tint = when (method) {
        "GET" -> Mint
        "POST" -> Color(0xffffc078)
        "DELETE" -> Coral
        "PUT", "PATCH" -> Color(0xff91bcff)
        else -> Color(0xffc8afff)
    }
    Text(method, Modifier.width(67.dp).background(tint.copy(alpha = .1f), RoundedCornerShape(7.dp))
        .padding(vertical = 6.dp), fontFamily = Mono, fontSize = 13.sp, fontWeight = Bold,
        textAlign = TextAlign.Center, color = tint)
}

@Composable
fun Status(record: Record) {
    val code = record.response?.code
    Text(if (code == 0) "回显" else code?.toString() ?: "失败", fontWeight = Bold, fontFamily = Mono,
        color = when {
            code == null || record.difference != null -> Coral
            code >= 400 -> Color(0xffffc078)
            else -> Mint
        })
}

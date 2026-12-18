package dev.netlab

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
    val running = model.running
    val latest = model.history.firstOrNull()
    val library = remember(model.target) { samples(model.target) }
    BackHandler(tab != 0) { tab = 0 }

    Column(Modifier.fillMaxSize().background(Background).safeDrawingPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.ic_netlab), null, Modifier.size(36.dp))
            Text("NetLab", Modifier.padding(start = 10.dp, end = 16.dp), fontSize = 24.sp, fontWeight = Bold)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { settings = true }, enabled = running == null) {
                val label = if (model.target == Target.Acceptance) "验收" else library.first().request.url.host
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
                0 -> Library(library, running == null, model::send)
                1 -> Composer(model)
                else -> History(model) { detail = it }
            }
        }
        if (running != null || tab != 2 && (latest != null || model.summary != null)) {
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
    detail?.let { DetailDialog(it, onClose = { detail = null }) }
}

@Composable
private fun Library(library: List<Sample>, enabled: Boolean, send: (List<Sample>) -> Unit) {
    LazyColumn(contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp)) {
        item {
            Row(Modifier.fillMaxWidth().clip(Round).background(Color(0xff19352e))
                .clickable(enabled = enabled) { send(library) }.padding(start = 18.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(42.dp)) {
                    drawCircle(Mint)
                    val w = size.width
                    drawPath(Path().apply {
                        moveTo(w * .40f, w * .32f)
                        lineTo(w * .69f, w * .5f)
                        lineTo(w * .40f, w * .68f)
                        close()
                    }, Background)
                }
                Column(Modifier.padding(start = 14.dp, top = 18.dp, bottom = 18.dp).weight(1f)) {
                    Text("发送全部", fontSize = 19.sp, fontWeight = Bold, color = Mint)
                    Text("依次发送 ${library.size} 个请求", Modifier.padding(top = 4.dp),
                        fontSize = 13.sp, color = Color(0xffaed2c4))
                }
                PacketArt()
            }
            Spacer(Modifier.height(8.dp))
        }
        items(library) { sample ->
            val url = sample.request.url
            val path = if (sample.socket || sample.url.startsWith("http://httpbin.org/")) sample.url
                else url.encodedPath + (url.query?.let { "?$it" } ?: "")
            Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { send(listOf(sample)) }
                .padding(vertical = 15.dp), verticalAlignment = Alignment.CenterVertically) {
                Method(sample.method)
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                    Text(sample.title, fontWeight = FontWeight.Medium, fontSize = 16.sp)
                    Text(path, Modifier.padding(top = 3.dp), color = Muted, fontFamily = Mono,
                        fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Canvas(Modifier.padding(end = 5.dp).size(20.dp)) {
                    scale(size.width / 20, Offset.Zero) {
                        drawPath(Path().apply {
                            moveTo(2f, 2f); lineTo(18f, 10f); lineTo(2f, 18f); lineTo(5f, 10f)
                            close(); moveTo(5f, 10f); lineTo(11f, 10f)
                        }, if (enabled) Muted else Line, style = Stroke(1.5f))
                    }
                }
            }
            HorizontalDivider(color = Line)
        }
    }
}

@Composable
private fun PacketArt() {
    Canvas(Modifier.size(100.dp, 92.dp)) {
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
    Text(code?.toString() ?: "失败", fontWeight = Bold, fontFamily = Mono,
        color = if (code == null || code >= 400) Coral else Mint)
}

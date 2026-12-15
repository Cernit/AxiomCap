package dev.axiomcap

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import kotlin.math.*
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    private val app
        get() = application as CapApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(0, 0),
            navigationBarStyle = SystemBarStyle.light(0, 0),
        )
        jump(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    app.refresh()
                    delay(if (app.running) 450 else 900)
                }
            }
        }
        setContent { MaterialTheme(colorScheme = dev.axiomcap.theme) { Workspace(app) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        jump(intent)
    }

    private fun jump(intent: Intent) {
        if (intent.getBooleanExtra("pending", false)) {
            app.selected = ""
            app.tab = 1
        }
    }
}

@Composable
fun Workspace(app: CapApp) {
    var config by rememberSaveable { mutableStateOf(false) }
    var next by rememberSaveable { mutableStateOf("") }
    var ask by remember { mutableStateOf("") }
    var rule by remember { mutableStateOf<Json?>(null) }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(app.message) {
        if (app.message.isNotEmpty()) {
            snack.currentSnackbarData?.dismiss()
            snack.showSnackbar(app.message)
            app.message = ""
        }
    }
    val vpn =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (it.resultCode == ComponentActivity.RESULT_OK) app.start(next)
            else app.message = "未获得 VPN 授权，未启动"
        }
    fun prepare() {
        val intent = VpnService.prepare(app)
        if (intent == null) app.start(next) else vpn.launch(intent)
    }
    val notify =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { prepare() }
    fun authorize() {
        if (
            Build.VERSION.SDK_INT >= 33 &&
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        )
            notify.launch(Manifest.permission.POST_NOTIFICATIONS)
        else prepare()
    }
    fun change(mode: String) {
        next = mode
        when {
            app.running -> ask = "switch"
            app.setup.lab -> app.start(mode)
            app.hasVpn -> ask = "vpn"
            else -> authorize()
        }
    }
    Box(Modifier.fillMaxSize().background(Base).windowInsetsPadding(WindowInsets.safeDrawing)) {
        when {
            rule != null -> RuleEditor(app, rule!!) { rule = null }
            config -> Configuration(app) { config = false }
            app.selected != "" -> key(app.selected) { Detail(app) { rule = it } }
            else ->
                Column(Modifier.fillMaxSize()) {
                    HLine(
                        Modifier.fillMaxWidth()
                            .padding(start = 18.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                        10,
                    ) {
                        Image(painterResource(R.drawable.logo), null, Modifier.size(33.dp))
                        Label(
                            listOf("AxiomCap", "断点", "防护规则", "会话历史")[app.tab],
                            size = 21,
                            color = Ink,
                            bold = true,
                            modifier = Modifier.weight(1f),
                        )
                        if (app.tab in 1..2)
                            TinyButton(Glyph.Plus, "添加规则") {
                                rule = json("Action" to if (app.tab == 1) "request" else "block")
                            }
                        TinyButton(Glyph.Tune, "采集设置") { config = true }
                    }
                    Box(Modifier.weight(1f)) {
                        when (app.tab) {
                            0 -> Traffic(app, { config = true }, ::change)
                            1,
                            2 -> Rules(app, ::change) { rule = it }
                            3 -> Sessions(app)
                        }
                    }
                    Navigation(app)
                }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).padding(bottom = 68.dp))
    }
    if (ask == "vpn")
        Confirm("检测到其他 VPN", "继续授权可能替换现有 VPN，改变网络出口。取消后可在采集设置里改用本机实验。", "继续授权", { ask = "" }) {
            authorize()
        }
    if (ask == "switch")
        Confirm(
            if (next == "off") "全部停止" else "切换工作模式",
            "当前连接将断开，${app.pending.size} 个等待项将终止。已有记录保留。" +
                if (next == "guard") "防护只执行基础规则，不记录正文。" else "",
            "确认",
            { ask = "" },
        ) {
            if (next == "off") app.stop() else app.start(next)
        }
}

@Composable
private fun Navigation(app: CapApp) {
    Column(Modifier.background(White)) {
        HorizontalDivider(color = Line)
        HLine(Modifier.fillMaxWidth().padding(vertical = 5.dp), 0) {
            listOf("抓包", "断点", "规则", "历史").forEachIndexed { i, title ->
                val selected = app.tab == i
                val color = if (selected) Pine else Muted
                Column(
                    Modifier.weight(1f)
                        .clip(Soft)
                        .clickable { app.tab = i }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier.width(58.dp)
                            .height(32.dp)
                            .clip(CircleShape)
                            .background(if (selected) Mist else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        IconLine(
                            listOf(Glyph.Traffic, Glyph.Break, Glyph.Guard, Glyph.History)[i],
                            color,
                            23,
                        )
                        if (i == 1 && app.pending.isNotEmpty())
                            Box(
                                Modifier.align(Alignment.TopEnd)
                                    .offset(x = (-7).dp, y = 3.dp)
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(Danger)
                            )
                    }
                    Label(title, size = 12, color = color, bold = selected)
                }
            }
        }
    }
}

@Composable
private fun Wave(active: Boolean, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        for (i in 0..16) for (j in 0..9) drawCircle(
            Mint.copy(alpha = .17f),
            .75.dp.toPx(),
            Offset(i * w / 16, j * h / 9),
        )
        repeat(12) { n ->
            val path = Path()
            for (i in 0..180) {
                val x = i / 180f
                val amp = exp(-((x - .57f) * 3.9f).pow(2))
                val y = .5f + (.31f * amp + .035f) * sin(x * 13f + n * .19f) + (.009f * (n - 6))
                if (i == 0) path.moveTo(x * w, y * h) else path.lineTo(x * w, y * h)
            }
            drawPath(
                path,
                Brush.horizontalGradient(
                    listOf(
                        Color.Transparent,
                        if (active) Mint else Mint.copy(alpha = .7f),
                        Mint.copy(alpha = .18f),
                    )
                ),
                style = Stroke(1.dp.toPx()),
            )
        }
    }
}

@Composable
private fun Control(app: CapApp, configure: () -> Unit, change: (String) -> Unit) {
    val guard = app.mode == "guard"
    Box(
        Modifier.fillMaxWidth()
            .clip(Round)
            .background(Brush.linearGradient(listOf(Color(0xff102931), Color(0xff12433f))))
    ) {
        Wave(
            app.running,
            Modifier.width(174.dp).height(95.dp).align(Alignment.TopEnd).padding(top = 10.dp),
        )
        Column(
            Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            HLine {
                Box(
                    Modifier.size(9.dp)
                        .clip(CircleShape)
                        .background(if (app.running) Mint else Color(0xff92aaa9))
                )
                Label(
                    when {
                        app.busy -> "正在启动"
                        guard -> "防护中"
                        app.debug -> "抓包中"
                        else -> "未启动"
                    },
                    size = 13,
                    color = Color(0xffcae1db),
                    bold = true,
                )
            }
            Label(if (guard) "日常防护" else "专业调试", size = 23, color = White, bold = true)
            HLine(
                Modifier.fillMaxWidth()
                    .clip(Soft)
                    .background(White.copy(alpha = .08f))
                    .clickable(onClick = configure)
                    .padding(12.dp)
            ) {
                IconLine(if (app.setup.lab) Glyph.Flask else Glyph.Network, Mint, 21)
                Label(
                    if (guard && !app.setup.lab) "本地 VPN" else app.setup.title,
                    size = 14,
                    color = White,
                    bold = true,
                )
                Label("·", size = 15, color = Mint)
                Label(
                    app.setup.scope,
                    size = 13,
                    color = Color(0xffc5dbd8),
                    modifier = Modifier.weight(1f),
                    lines = 1,
                )
                IconLine(Glyph.Arrow, Mint, 18)
            }
            HLine(Modifier.fillMaxWidth()) {
                val main =
                    when {
                        app.returnGuard -> "结束并恢复防护"
                        app.debug -> "停止抓包"
                        guard -> "临时调试"
                        else -> "开始抓包"
                    }
                Act(
                    main,
                    Modifier.weight(1f),
                    if (app.debug) Glyph.Stop else Glyph.Play,
                    Mint,
                    Ink,
                    !app.busy,
                ) {
                    change(
                        when {
                            app.returnGuard -> "guard"
                            app.debug -> "off"
                            else -> "debug"
                        }
                    )
                }
                if (app.returnGuard || guard)
                    Act("全部停止", bg = White.copy(.13f), fg = White) { change("off") }
                else
                    Act(
                        "日常防护",
                        icon = Glyph.Guard,
                        bg = White.copy(.12f),
                        fg = White,
                        enabled = !app.busy,
                    ) {
                        change("guard")
                    }
            }
        }
    }
}

@Composable
fun Traffic(app: CapApp, configure: () -> Unit, change: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableIntStateOf(0) }
    val current = app.filterSession.ifBlank { if (app.running) app.session else "" }
    val filtered =
        remember(app.rows, current, query, category) {
            app.rows.filter { x ->
                (current == "" || current == x.str("Session")) &&
                    (query.isBlank() ||
                        (listOf(
                                    "App",
                                    "IP",
                                    "Host",
                                    "Protocol",
                                    "Method",
                                    "Path",
                                    "Code",
                                    "RuleName",
                                    "State",
                                    "Source",
                                    "Connection",
                                )
                                .joinToString(" ") { x.str(it) } +
                                " " +
                                stamp(x.optLong("At"), "MM-dd HH:mm:ss"))
                            .contains(query.trim(), true)) &&
                    when (category) {
                        1 -> x.str("Method").isNotEmpty()
                        2 -> x.str("State") == "已阻断"
                        3 -> x.str("Parent").isNotEmpty()
                        else -> true
                    }
            }
        }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 5.dp, bottom = 18.dp),
        verticalArrangement = Gap,
    ) {
        if (app.filterSession == "") item { Control(app, configure, change) }
        else
            item {
                Panel {
                    HLine {
                        Label(
                            "正在回看历史会话",
                            size = 15,
                            color = Ink,
                            bold = true,
                            modifier = Modifier.weight(1f),
                        )
                        Link("返回实时") { app.filterSession = "" }
                    }
                }
            }
        if (app.setup.lab && app.running && app.filterSession.isBlank())
            item {
                Panel {
                    HLine {
                        IconLine(Glyph.Flask, Pine)
                        Label("测试客户端", size = 16, color = Ink, bold = true)
                    }
                    Label(app.receipt.ifBlank { "仅访问本机测试服务，选择一条请求开始实验。" }, size = 13, color = Muted)
                    HLine {
                        Act("GET /items", Modifier.weight(1f), bg = Mist, fg = Pine) {
                            app.sample("/items?page=1")
                        }
                        Act("GET /ads", Modifier.weight(1f), bg = Mist, fg = Pine) {
                            app.sample("/ads")
                        }
                    }
                }
            }
        if (app.pending.isNotEmpty())
            item {
                Panel(onClick = { app.tab = 1 }) {
                    HLine {
                        IconLine(Glyph.Break, Gold)
                        Label(
                            "${app.pending.size} 个断点等待处理",
                            size = 15,
                            color = Gold,
                            bold = true,
                            modifier = Modifier.weight(1f),
                        )
                        IconLine(Glyph.Arrow, Gold)
                    }
                }
            }
        item {
            Section(
                if (app.mode == "guard" && app.filterSession == "") "规则命中" else "流量记录",
                filtered.size.toString(),
            ) {
                if (!app.running && !app.setup.lab)
                    Link("本机实验") {
                        app.configure(Setup("lab"))
                        app.start("debug")
                    }
                else if (app.mode == "guard") Link("管理规则") { app.tab = 2 }
            }
        }
        item { Search(query, "搜索应用、域名、IP、时间或路径") { query = it } }
        if (app.rows.isNotEmpty())
            item { Tabs(listOf("全部", "HTTP", "阻断", "重放"), category) { category = it } }
        if (app.dropped > 0)
            item { Label("内存容量有限，已移出 ${app.dropped} 条记录", size = 13, color = Gold) }
        if (filtered.isEmpty())
            item {
                Empty(
                    Glyph.Box,
                    when {
                        query != "" || category != 0 -> "没有匹配的记录"
                        app.running -> "等待网络活动"
                        else -> "暂无流量记录"
                    },
                    when {
                        query != "" || category != 0 -> "更改筛选条件后重试"
                        app.mode == "guard" -> "仅记录命中的规则，不保存请求正文"
                        app.running -> "在目标应用中发起请求后，记录将显示在这里"
                        else -> "开始抓包，或通过本机实验体验调试流程"
                    },
                )
            }
        items(filtered, key = { it.str("ID") }) { TrafficRow(app, it) }
    }
}

@Composable
fun TrafficRow(app: CapApp, x: Json) {
    val code = x.optInt("Code")
    val state = x.str("State")
    val color =
        when {
            x.ticket() -> Gold
            state == "已阻断" || code >= 400 || state.contains("失败") -> Danger
            x.str("Parent") != "" -> Blue
            else -> Pine
        }
    Panel(onClick = { app.selected = x.str("ID") }) {
        HLine {
            Badge(x.str("Method").ifEmpty { x.str("Protocol") }, color)
            Label(
                x.title(),
                size = 15,
                color = Ink,
                bold = true,
                modifier = Modifier.weight(1f),
                lines = 1,
            )
            Label(
                if (code > 0 && state == "已完成") code.toString() else state,
                size = 13,
                color = color,
                bold = true,
            )
        }
        if (x.str("Path").isNotEmpty())
            Label(x.str("Path"), size = 13, color = Ink, lines = 2, mono = true)
        HLine {
            Label(
                x.str("App").ifBlank { "归属未知" },
                size = 12,
                color = Muted,
                modifier = Modifier.weight(1f),
                lines = 1,
            )
            if (x.optLong("Duration") > 0)
                Label("${x.optLong("Duration")} ms", size = 12, color = Muted)
            Label(stamp(x.optLong("At")), size = 12, color = Muted, mono = true)
        }
        if (x.str("RuleName") != "" || x.optBoolean("Partial") || x.str("Parent") != "")
            HLine {
                if (x.str("Parent") != "") Badge("独立重放", Blue)
                if (x.optBoolean("Partial")) Badge("内容不完整", Gold)
                if (x.str("RuleName") != "")
                    Label(x.str("RuleName"), size = 12, color = color, lines = 1)
            }
    }
}

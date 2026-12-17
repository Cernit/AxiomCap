package dev.axiomcap

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.InetAddresses
import android.os.Build
import android.util.Patterns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.*

@Composable
fun CaptureMethodSheet(app: CapApp, close: () -> Unit) {
    var showInfo by rememberSaveable { mutableStateOf(false) }
    val selected = if (app.debug) app.captureSetup.backend else app.setup.backend
    val editable = !app.debug && !app.busy
    val hasSu = remember { RootProxy.hasSuBinary() }
    fun select(backend: String) {
        if (editable && backend != app.setup.backend) {
            app.configure(app.setup.copy(backend = backend))
        }
    }
    Sheet("抓包方式", close) {
        if (app.debug) Note("正在抓包。当前会话使用${app.captureSetup.backendLabel}，停止抓包后可切换。")
        Section(
            "底层方式",
            when (Backend.from(selected)) {
                Backend.ROOT_PROXY -> "需要 Root"
                Backend.VPN -> "无需 Root"
                Backend.ECAPTURE -> "只读观察"
            },
        )
        Mode(
            "本地 VPN",
            "无需 Root。支持 HTTP/1.x、HTTP/2 和基于 QUIC 的 HTTP/3。",
            on = selected == "vpn",
            enabled = editable,
        ) {
            select("vpn")
        }
        Mode(
            "Root 透明代理",
            "不占用系统 VPN。支持 HTTP/1.x、HTTP/2，设备支持 UDP 转发时也可抓取 HTTP/3 和 DNS。",
            on = selected == "tproxy",
            enabled = editable,
        ) {
            select("tproxy")
        }
        Mode(
            "eBPF 旁路",
            "需要 Root 和兼容内核。通过 eCapture 免证书抓取受支持的 HTTPS 内容，不占用系统 VPN。只读模式，不支持断点、拦截和修改。",
            on = selected == Backend.ECAPTURE.id,
            enabled = editable,
        ) { select(Backend.ECAPTURE.id) }
        if (selected == Backend.ECAPTURE.id) {
            val setup = if (app.debug) app.captureSetup else app.setup
            val pkg = app.collector
            Section("采集方式", if (setup.managed) "需要 Root" else "本机 WebSocket")
            if (editable) {
                Box(Modifier.gutter()) {
                    Segments(listOf("自动启停", "手动订阅"), if (setup.managed) 0 else 1) {
                        app.configure(setup.copy(autoObserver = it == 0))
                    }
                }
                Gap(8)
            }
            if (setup.managed) {
                Note("支持指定应用或全部应用，抓包时自动启停 eCapture。免证书抓取受支持的 HTTPS 内容，不支持断点和修改。")
                Section("eCapture", "${pkg.version} · ${pkg.arch}")
                if (pkg.installed) {
                    InfoRow(
                        "已安装 eCapture",
                        if (editable) "移除" else pkg.version,
                        click = if (editable) pkg::remove else null,
                    )
                } else {
                    val archive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
                        if (it != null) pkg.install(it)
                    }
                    Note("从 GitHub 下载官方包（约 10 MB）或导入 ${pkg.file.name}.tar.gz。校验 SHA-256 后保存在应用私有目录。")
                    Act(
                        if (pkg.installing) "正在安装并校验…" else "下载并安装 eCapture",
                        Modifier.gutter().fillMaxWidth(),
                        enabled = editable && !pkg.installing,
                    ) { pkg.install() }
                    if (pkg.installing) LinearProgressIndicator(Modifier.gutter().fillMaxWidth())
                    else if (editable) Act("导入官方压缩包", Modifier.gutter().fillMaxWidth(), Style.Text) {
                        archive.launch(arrayOf("*/*"))
                    }
                }
                if (pkg.issue.isNotEmpty()) Note(pkg.issue, true)
                Note("仅在可信测试设备上使用。本机订阅采用随机端口和路径，协议本身没有身份认证。")
            } else {
                HLine(Modifier.gutter().padding(vertical = 6.dp), 6) {
                    Label("ws://127.0.0.1:", mono = true)
                    if (editable) {
                        Entry(
                            setup.observerPort.takeIf { it != 0 }?.toString().orEmpty(),
                            Modifier.width(96.dp),
                            hint = "端口",
                            description = "eCapture 订阅端口",
                        ) { value ->
                            if (value.length <= 5 && value.all { it in '0'..'9' })
                                app.configure(setup.copy(observerPort = value.toIntOrNull() ?: 0))
                        }
                    } else Label(setup.observerPort.toString(), mono = true)
                    Label("/", mono = true)
                }
                if (setup.observerPort !in 1..65535) Note("端口应在 1 到 65535 之间", true)
                Note("请先启动本机 eCapture 2.12，启用 ecapture.v2 订阅，使用 text 模式和 pcapng 来源。仅接收已还原的 HTTP 消息。")
                Note("本机订阅没有身份认证。请在可信测试设备上使用，并在采集端限定授权范围。停止抓包只断开订阅，采集器需单独停止。", true)
            }
        }
        if (selected == "vpn" && !app.running && remember(app.running) { app.hasVpn })
            Note("当前有其他 VPN 在运行，授权后可能会断开。取消可保留原连接。", true)
        if (selected == "tproxy") {
            if (remember(app.running) { app.hasVpn })
                Note("当前有其他 VPN 在运行。Root 透明代理不会要求切换 VPN。")
            Note("通过系统规则转发 TCP，用临时 TUN 网卡接收 UDP。启动时分别检测 IPv4 和 IPv6，不支持的流量保持直连。停止后自动清理。")
            if (app.debug) app.rootCoverage?.let {
                InfoRow("本次 UDP 转发", when {
                    it.udp4 && it.udp6 -> "IPv4 和 IPv6"
                    it.udp4 -> "仅 IPv4"
                    it.udp6 -> "仅 IPv6"
                    else -> "不可用"
                })
            }
        }
        if (Build.VERSION.SDK_INT >= 37) {
            var allowed by remember {
                mutableStateOf(
                    app.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }
            val permit =
                rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                    allowed = it
                }
            if (!allowed)
                InfoRow("局域网访问", "按需授权") {
                    permit.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                }
        }
        HLine(
            Modifier.fillMaxWidth().clickable { showInfo = !showInfo }.gutter().heightIn(min = 54.dp)
        ) {
            Label("设备信息", Modifier.weight(1f), 15, Body)
            IconLine(if (showInfo) Glyph.ChevronUp else Glyph.ChevronDown, Muted, 16)
        }
        if (showInfo) {
            InfoRow("设备", Build.MODEL)
            InfoRow("系统", "Android " + Build.VERSION.RELEASE)
            InfoRow(
                "可用抓包方式",
                "本地 VPN、Root 透明代理${if (hasSu) "" else "（需 Root）"}、eBPF 旁路",
            )
            Note("本地 VPN 和 Root 透明代理可暂停完整的 HTTP/1.x、HTTP/2 和 HTTP/3 交换。HTTP/3 需要 UDP 转发和 HTTPS 抓包。旁路仅查看 eCapture 还原的 HTTP/1.x 和 HTTP/2。")
            Note("请仅对已获授权的应用抓包。内存保留最近 500 条记录，内容预算 16 MiB，单侧正文预览 64 KiB。")
        }
    }
}

@Composable
private fun Mode(
    title: String,
    description: String,
    on: Boolean = false,
    enabled: Boolean = false,
    click: () -> Unit,
) {
    HLine(
        Modifier.fillMaxWidth()
            .then(
                if (enabled)
                    Modifier.selectable(on, role = Role.RadioButton, onClick = click)
                else Modifier
            )
            .gutter()
            .heightIn(min = 76.dp)
            .padding(vertical = 10.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Label(
                title,
                size = 16,
                color = Ink,
                bold = on,
            )
            Gap(3)
            Label(description, size = 13, color = Muted)
        }
        when {
            on -> IconLine(Glyph.CircleCheck, Active, 20)
            else ->
                Box(
                    Modifier.size(20.dp)
                        .border(1.5.dp, if (enabled) Dim else Line, CircleShape)
                )
        }
    }
    DividerLine()
}

fun validDomain(s: String) =
    Patterns.DOMAIN_NAME.matcher(s).matches() && !InetAddresses.isNumericAddress(s)

@Composable
fun AppIcon(id: String) {
    val pm = LocalContext.current.packageManager
    val bitmap by
        produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, id) {
            if (id != "")
                value =
                    withContext(Dispatchers.IO) {
                        runCatching { pm.getApplicationIcon(id).toBitmap(108, 108).asImageBitmap() }
                            .getOrNull()
                    }
        }
    Box(
        Modifier.size(41.dp).clip(RoundedCornerShape(11.dp)).background(Shade),
        contentAlignment = Alignment.Center,
    ) {
        val icon = bitmap
        if (icon != null) Image(icon, null, Modifier.fillMaxSize())
        else IconLine(if (id == "") Glyph.LayoutGrid else Glyph.Package, Body, 23)
    }
}

@Composable
fun RowScope.AppIdentity(id: String, name: String = appName(id), scope: String = "不含 AxiomCap 自身") {
    AppIcon(id)
    Column(Modifier.weight(1f)) {
        Label(name, size = 16, bold = true, lines = 1)
        Gap(4)
        Label(id.ifEmpty { scope }, size = 13, color = Muted, lines = 2)
    }
}

private data class Choice(val name: String, val id: String, val uid: Int)

@Composable
fun CaptureTargetPicker(app: CapApp, close: () -> Unit) {
    AppPicker(
        app,
        app.setup.target,
        close,
        manualObserver = !app.setup.capabilities.controlsTraffic && !app.setup.managed,
    ) { target ->
        if (!app.debug && !app.busy && target != app.setup.target) {
            app.configure(app.setup.copy(target = target))
        }
        close()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AppPicker(
    app: CapApp,
    initial: String,
    close: () -> Unit,
    title: String = "选择目标应用",
    manualObserver: Boolean = false,
    pick: (String) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(initial) }
    var all by rememberSaveable { mutableStateOf(initial.isEmpty()) }
    val loaded by
        produceState<List<Choice>?>(null) {
            value =
                withContext(Dispatchers.IO) {
                    val pm = app.packageManager
                    pm.queryIntentActivities(
                            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                            0,
                        )
                        .filter { it.activityInfo.packageName != app.packageName }
                        .distinctBy { it.activityInfo.packageName }
                        .map {
                            val id = it.activityInfo.packageName
                            val info = it.activityInfo.applicationInfo
                            Choice(it.loadLabel(pm).toString(), id, info.uid)
                        }
                        .sortedWith(compareBy({ it.id != initial }, { it.name.lowercase() }))
                }
        }
    val choices = loaded.orEmpty()
    val selection = choices.firstOrNull { it.id == selected }
    val matches = choices.filter {
        it.name.contains(search, true) ||
            it.id.contains(search, true) ||
            it.uid.toString().contains(search)
    }
    Sheet(
        title,
        close,
        scrollable = false,
        modifier = Modifier.fillMaxHeight(0.86f),
        footer = {
            Footer("确认选择", "取消", close, all || selected.isNotBlank()) {
                pick(if (all) "" else selected)
            }
        },
    ) {
        // On compact screens the keyboard and the expanded range description
        // can otherwise leave the results list with zero height.
        val focus = LocalFocusManager.current
        val keyboard = WindowInsets.isImeVisible
        Gap(10)
        Search(search, "搜索应用名称、包名或 UID", Modifier.fillMaxWidth().gutter()) { search = it }
        Gap(14)
        Box(Modifier.gutter()) {
            Segments(listOf("指定应用", "全部应用"), if (all) 1 else 0) {
                focus.clearFocus()
                all = it == 1
                if (all) search = ""
            }
        }
        Gap(10)
        if (all && (keyboard || search.isNotEmpty())) {
            Section("已选全部应用", "点结果改为单选")
        } else if (all) {
            Section("已选范围", if (manualObserver) "按采集器上报范围" else "不含 AxiomCap 自身")
            HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 76.dp), 14) {
                AppIcon("")
                Column(Modifier.weight(1f)) {
                    Label(if (manualObserver) "全部应用" else "全部应用（不含自身）", size = 16, bold = true, lines = 1)
                    Gap(4)
                    Label(
                        if (manualObserver) "显示采集器上报的全部应用，包含来源未知的记录"
                        else "包含已安装与后台应用，点下方任意应用可改回单选",
                        size = 13, color = Muted, lines = 2,
                    )
                }
                IconLine(Glyph.CircleCheck, Ink, 20)
            }
            DividerLine()
        } else {
            Section("选择应用", if (selection == null) "请选择 1 个" else "已选 1 个")
        }
        LazyColumn(Modifier.weight(1f)) {
            if (matches.isEmpty()) item {
                Note(when {
                    loaded == null -> "正在读取应用列表…"
                    choices.isEmpty() -> "系统未返回可选择的应用。"
                    else -> "没有匹配的应用，请检查名称、包名或 UID。"
                })
            }
            items(matches, key = { it.id }) { item ->
                val on = all || selected == item.id
                HLine(
                    Modifier.fillMaxWidth()
                        .selectable(on, role = Role.RadioButton) {
                            all = false
                            selected = item.id
                            focus.clearFocus()
                        }
                        .gutter()
                        .heightIn(min = 78.dp),
                    14,
                ) {
                    AppIdentity(item.id, item.name)
                    val shape = RoundedCornerShape(4.dp)
                    Box(
                        Modifier.size(19.dp)
                            .clip(shape)
                            .background(if (on) if (all) Dim else Ink else White)
                            .border(1.5.dp, if (on && !all) Ink else Dim, shape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (on) IconLine(Glyph.Check, White, 14, 3f)
                    }
                }
                HorizontalDivider(Modifier.padding(start = 75.dp, end = 20.dp), color = Hair)
            }
        }
        if (!keyboard) Note(
            when {
                manualObserver -> "手动订阅只筛选收到的消息，不改变采集器范围。指定应用仅保留进程名与包名匹配的消息，来源未知时跳过。"
                all -> "已选择全部应用，点「确认选择」生效。无法确认来源的流量会标为「未知」。"
                else -> "当前支持单个指定应用或全部应用。无法确认来源的流量会标为「未知」。"
            }
        )
    }
}

package dev.axiomcap

import android.Manifest
import android.content.pm.PackageManager
import android.net.InetAddresses
import android.os.Build
import android.util.Patterns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.*

// After capture stops, the picker and guide both describe the next capture.
internal val CapApp.methodSetup get() = if (debug) captureSetup else setup

@Composable
fun CaptureMethodSheet(app: CapApp, compare: () -> Unit, close: () -> Unit) {
    var showInfo by rememberSaveable { mutableStateOf(false) }
    val setup = app.methodSetup
    val selected = setup.backend
    val editable = !app.debug && !app.busy
    fun select(backend: String) {
        if (editable && backend != app.setup.backend) {
            app.configure(app.setup.copy(backend = backend))
        }
    }
    Sheet("抓包方式", close) {
        if (app.debug) Note("正在抓包。当前会话使用${app.captureSetup.backendLabel}，停止抓包后可切换。")
        Section("底层方式") { Link("对比与建议", Muted, Glyph.Columns2, compare) }
        Mode(
            Backend.VPN.label,
            "无需 Root，占用系统 VPN。支持 HTTP/1.x、HTTP/2 和 HTTP/3。",
            on = selected == "vpn",
            enabled = editable,
        ) {
            select("vpn")
        }
        Mode(
            Backend.ROOT_PROXY.label,
            "不占用系统 VPN。TCP 优先用系统重定向，不可用时尝试 TUN。HTTP/3 需要对应 IP 版本的 UDP 转发。",
            on = selected == "tproxy",
            enabled = editable,
        ) {
            select("tproxy")
        }
        Mode(
            Backend.ECAPTURE.label,
            "通过 eCapture 免证书查看部分 HTTPS 内容，不占用系统 VPN。自动启停需要 Root 和兼容内核。只读，不支持断点、拦截和修改。",
            on = selected == Backend.ECAPTURE.id,
            enabled = editable,
        ) { select(Backend.ECAPTURE.id) }
        if (selected == Backend.ECAPTURE.id) {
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
                Note("抓包时自动启停 eCapture。指定单个应用时按 UID 采集，多选或排除时从全局事件中筛选应用。")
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
            if (app.debug) {
                Section("本次转发范围")
                app.rootCoverage?.let { RootPaths(app, it) }
            } else {
                val check = app.rootCheckFor("debug")
                Section("Root 转发检测") {
                    if (editable && setup.apps.ready && check?.checking != true && check?.fromGuard != true)
                        Link(if (check == null) "立即检测" else "重新检测", Active) { app.checkRoot("debug") }
                }
                if (setup.apps.ready) RootCheckDetails(app, check)
                else Note("选择有效的应用范围后即可检测。")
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
                "本地 VPN、Root 透明代理（需授权）、eBPF 旁路",
            )
            Note("请仅对已获授权的应用抓包。记录以明文自动保存到本机。实时列表最多缓存 500 条、16 MiB，单侧正文预览 64 KiB。")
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
            on -> IconLine(Glyph.CircleCheck, Ink, 20)
            else ->
                Box(
                    Modifier.size(20.dp)
                        .border(1.5.dp, if (enabled) Faint else Line, CircleShape)
                )
        }
    }
    DividerLine()
}

fun validDomain(s: String) =
    Patterns.DOMAIN_NAME.matcher(s).matches() && !InetAddresses.isNumericAddress(s)

@Composable
fun AppIcon(id: String, size: Int = 41) {
    val pm = LocalContext.current.packageManager
    val bitmap by
        produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, id) {
            value = null
            if (id != "")
                value =
                    withContext(Dispatchers.IO) {
                        runCatching { pm.getApplicationIcon(id).toBitmap(144, 144).asImageBitmap() }
                            .getOrNull()
                    }
        }
    Box(
        Modifier.size(size.dp).clip(RoundedCornerShape(28)).background(if (id.isEmpty()) Sky else Base),
        contentAlignment = Alignment.Center,
    ) {
        val icon = bitmap
        if (icon != null) Image(icon, null, Modifier.fillMaxSize())
        else IconLine(if (id == "") Glyph.LayoutGrid else Glyph.Package, if (id.isEmpty()) Blue else Muted, size * 55 / 100)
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

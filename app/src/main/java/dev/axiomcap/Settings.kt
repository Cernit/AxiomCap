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
        Section("底层方式", if (selected == "tproxy") "需要 Root" else "无需 Root")
        Mode(
            "本地 VPN",
            "无需 Root。记录网络连接，抓取 HTTP 和受支持的 HTTPS 内容。",
            on = selected == "vpn",
            enabled = editable,
        ) {
            select("vpn")
        }
        Mode(
            "Root 透明代理",
            "需要 Root 权限。不占用系统 VPN，可与其他代理共存，抓取 TCP / HTTP 和受支持的 HTTPS 内容。",
            on = selected == "tproxy",
            enabled = editable,
        ) {
            select("tproxy")
        }
        Mode("eBPF 旁路", "需要 Root 和兼容的系统，当前版本未接入。", locked = true)
        if (selected == "vpn" && !app.running && remember(app.running) { app.hasVpn })
            Note("当前有其他 VPN 在运行，授权后可能会断开。取消可保留原连接。", true)
        if (selected == "tproxy")
            Note(
                if (remember(app.running) { app.hasVpn })
                    "当前检测到其他 VPN。Root 透明代理通过系统 iptables / ip6tables 转发本机 TCP，不会断开现有 VPN；UDP / DNS 与 QUIC 保持直连。"
                else
                    "通过系统 iptables / ip6tables 转发本机 TCP，不占用系统 VPN；UDP / DNS 与 QUIC 保持直连。停止或退出时自动清理规则。"
            )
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
                if (hasSu) "本地 VPN、Root 透明代理" else "本地 VPN、Root 透明代理（需 Root）",
            )
            Note("HTTP/1.x 支持断点和重放。本地 VPN 记录 TCP / UDP 连接信息；Root 透明代理转发本机 TCP，不拦截 UDP / DNS 与 QUIC。HTTP/2 与 QUIC 不解析正文。")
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
    locked: Boolean = false,
    click: (() -> Unit)? = null,
) {
    val interactive = !locked && enabled && click != null
    HLine(
        Modifier.fillMaxWidth()
            .then(
                if (interactive)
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
                color = if (locked) Muted else Ink,
                bold = on,
            )
            Gap(3)
            Label(description, size = 13, color = Muted)
        }
        when {
            locked -> IconLine(Glyph.LockKeyhole, Faint, 18)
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
fun RowScope.AppIdentity(id: String, name: String = appName(id)) {
    AppIcon(id)
    Column(Modifier.weight(1f)) {
        Label(name, size = 16, bold = true, lines = 1)
        Gap(4)
        Label(id.ifEmpty { "不含 AxiomCap 自身" }, size = 13, color = Muted, lines = 2)
    }
}

private data class Choice(val name: String, val id: String, val uid: Int)

@Composable
fun CaptureTargetPicker(app: CapApp, close: () -> Unit) {
    AppPicker(app, app.setup.target, close) { target ->
        if (!app.debug && !app.busy && target != app.setup.target)
            app.configure(app.setup.copy(target = target))
        close()
    }
}

@Composable
fun AppPicker(
    app: CapApp,
    initial: String,
    close: () -> Unit,
    title: String = "选择目标应用",
    pick: (String) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(initial) }
    var all by rememberSaveable { mutableStateOf(initial.isEmpty()) }
    val choices by
        produceState<List<Choice>>(emptyList()) {
            value =
                withContext(Dispatchers.IO) {
                    val pm = app.packageManager
                    pm.queryIntentActivities(
                            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                            0,
                        )
                        .map {
                            Choice(
                                it.loadLabel(pm).toString(),
                                it.activityInfo.packageName,
                                it.activityInfo.applicationInfo.uid,
                            )
                        }
                        .filter { it.id != app.packageName }
                        .distinctBy { it.id }
                        .sortedWith(compareBy({ it.id != initial }, { it.name.lowercase() }))
                }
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
        Gap(10)
        Search(search, "搜索应用名称、包名或 UID", Modifier.fillMaxWidth().gutter()) { search = it }
        Gap(14)
        Box(Modifier.gutter()) {
            Segments(listOf("指定应用", "全部应用"), if (all) 1 else 0) {
                all = it == 1
                if (all) search = ""
            }
        }
        Gap(10)
        if (all) {
            Section("已选范围", "不含 AxiomCap 自身")
            HLine(Modifier.fillMaxWidth().gutter().heightIn(min = 76.dp), 14) {
                AppIcon("")
                Column(Modifier.weight(1f)) {
                    Label("全部应用（不含自身）", size = 16, bold = true, lines = 1)
                    Gap(4)
                    Label("包含已安装与后台应用，点下方任意应用可改回单选", size = 13, color = Muted, lines = 2)
                }
                IconLine(Glyph.CircleCheck, Ink, 20)
            }
            DividerLine()
        } else {
            Section("选择应用", if (selected.isBlank()) "请选择 1 个" else "已选 1 个")
        }
        LazyColumn(Modifier.weight(1f)) {
            items(
                choices.filter {
                    it.name.contains(search, true) ||
                        it.id.contains(search, true) ||
                        it.uid.toString().contains(search)
                },
                key = { it.id },
            ) { item ->
                val on = all || selected == item.id
                HLine(
                    Modifier.fillMaxWidth()
                        .selectable(on, role = Role.RadioButton) {
                            all = false
                            selected = item.id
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
        Note(
            if (all) "已选择全部应用，点「确认选择」生效。无法确认来源的流量会标为「未知」。"
            else "当前支持单个指定应用或全部应用。无法确认来源的流量会标为「未知」。"
        )
    }
}

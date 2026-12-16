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
fun Configuration(app: CapApp, close: () -> Unit) {
    var section by rememberSaveable { mutableStateOf("") }
    val setup = app.setup
    if (section == "应用") {
        CaptureTargetPicker(app) { section = "" }
        return
    }
    if (section == "设备信息")
        Sheet(section, { section = "" }) {
            InfoRow("设备", Build.MODEL)
            InfoRow("系统", "Android " + Build.VERSION.RELEASE)
            InfoRow("可用采集方式", "本地 VPN")
            Note("HTTP/1.x 支持断点和重放。TCP / UDP 记录可见的连接信息，HTTP/2 与 QUIC 不解析正文。")
            Note("请仅对已获授权的应用抓包。内存保留最近 500 条记录，内容预算 16 MiB，单侧正文预览 64 KiB。")
        }
    if (section == "HTTPS") CertificateSheet(app) { section = "" }
    Page("采集设置", close, action = { Link("设备信息") { section = "设备信息" } }) {
        Scroll {
            if (app.debug) Note("正在抓包。停止后可更改采集设置。")
            Gap(4)
            Section("目标应用")
            HLine(
                Modifier.fillMaxWidth()
                    .clickable(enabled = !app.debug && !app.busy) { section = "应用" }
                    .gutter()
                    .heightIn(min = 76.dp),
                14,
            ) {
                AppIdentity(setup.target)
                if (!app.debug && !app.busy) IconLine(Glyph.ChevronRight, Faint, 18)
            }
            Gap(8)
            DividerLine(false)
            Gap(10)
            Section("采集方式", "无需 Root")
            Mode("本地 VPN", "记录网络连接，抓取 HTTP 和受支持的 HTTPS 内容。", on = true)
            Mode("eBPF 旁路", "需要 Root 和兼容的系统，当前版本未接入。")
            Mode("原始包旁路", "需要 Root 权限，当前版本未接入。")
            Gap(10)
            Section("HTTPS 抓包")
            InfoRow(
                "抓包证书",
                app.certificate?.summary ?: "检测中…",
                color = if (setup.https) Green else Ink,
            ) { section = "HTTPS" }
            Note(app.httpsHint())
            if (!app.running && remember(app.running) { app.hasVpn })
                Note("当前有其他 VPN 在运行，授权后可能会断开。取消可保留原连接。", true)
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
        }
    }
}

@Composable
private fun Mode(title: String, description: String, on: Boolean = false) {
    HLine(
        Modifier.fillMaxWidth()
            .gutter()
            .heightIn(min = 76.dp)
            .padding(vertical = 10.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Label(title, size = 16, color = if (on) Ink else Muted, bold = on)
            Gap(3)
            Label(description, size = 13, color = Muted)
        }
        if (on) IconLine(Glyph.CircleCheck, Active, 20)
        else IconLine(Glyph.LockKeyhole, Faint, 18)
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
    AppPicker(app, app.setup.target, close, immediate = true) { target ->
        if (!app.debug && !app.busy && target != app.setup.target)
            app.configure(Setup(target = target))
        close()
    }
}

@Composable
fun AppPicker(
    app: CapApp,
    initial: String,
    close: () -> Unit,
    title: String = "选择目标应用",
    immediate: Boolean = false,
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
    Page(
        title,
        close,
        footer = {
            if (!immediate)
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
                if (immediate && it == 1) pick("") else all = it == 1
            }
        }
        Gap(10)
        Section(
            if (all) "全部应用" else "选择应用",
            if (all) "不含自身" else if (selected.isBlank()) "单选" else "已选 1 个",
        )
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
                            if (immediate) pick(item.id)
                            else {
                                all = false
                                selected = item.id
                            }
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
        Note("当前支持单个指定应用或全部应用。无法确认来源的流量会标为「未知」。")
    }
}

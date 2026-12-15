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
fun Configuration(app: CapApp, close: () -> Unit, start: () -> Unit) {
    var lab by rememberSaveable { mutableStateOf(app.setup.lab) }
    var target by rememberSaveable { mutableStateOf(app.setup.target) }
    var host by rememberSaveable { mutableStateOf(app.setup.host) }
    var protect by rememberSaveable { mutableStateOf(app.setup.protect) }
    var section by rememberSaveable { mutableStateOf("") }
    val valid = lab || host.isEmpty() || target.isNotEmpty() && validDomain(host)
    fun save() {
        app.configure(Setup(if (lab) "lab" else "vpn", target, host, protect))
    }
    val cert =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/x-x509-ca-cert")
        ) { uri ->
            if (uri != null)
                app.work {
                    withContext(Dispatchers.IO) {
                        val pem =
                            Bridge.invoke("cert", "Config" to json("TLSHost" to host)).str("PEM")
                        checkNotNull(app.contentResolver.openOutputStream(uri)).use {
                            it.write(pem.toByteArray())
                        }
                    }
                    app.message = "已导出公开证书，有效期 30 天"
                }
        }
    if (section == "应用") {
        AppPicker(app, target, { section = "" }) {
            if (it != target) host = ""
            target = it
            lab = false
            section = ""
        }
        return
    }
    if (section == "设备信息")
        Sheet(section, { section = "" }) {
            InfoRow("设备", Build.MODEL)
            InfoRow("系统", "Android " + Build.VERSION.RELEASE)
            InfoRow("可用采集方式", "本地 VPN、本机实验")
            Note("HTTP/1.x 支持断点和重放。TCP / UDP 记录可见的连接信息，HTTP/2 与 QUIC 不解析正文。")
            Note("仅调试已获授权的应用。内存保留最近 500 条记录，内容预算 16 MiB，单侧正文预览 64 KiB。")
        }
    if (section == "停止")
        Confirm("全部停止并配置", "当前连接将断开，${app.pending.size} 个等待项将终止。", "全部停止", { section = "" }) {
            app.stop()
            lab = app.setup.lab
            target = app.setup.target
            host = app.setup.host
            protect = app.setup.protect
        }
    if (section == "HTTPS 调试")
        Sheet(section, { section = "" }) {
            Note("默认透传 TLS。仅对指定测试应用与完整域名启用调试，请让自己的测试构建信任导出的证书。证书不受信任可能导致连接失败。")
            if (target.isEmpty()) Note("请先指定一个测试应用。", true)
            Entry(host, Modifier.gutter().fillMaxWidth(), "测试域名，留空关闭") {
                host = it.trim().lowercase()
            }
            Gap(12)
            Act(
                "导出调试证书",
                Modifier.gutter().fillMaxWidth(),
                Style.Alt,
                enabled = target.isNotBlank() && validDomain(host),
            ) {
                cert.launch("axiom-$host.crt")
            }
            Gap(12)
            Act("完成", Modifier.gutter().fillMaxWidth(), enabled = valid) { section = "" }
        }
    Page(
        "采集设置",
        close,
        action = { Link("设备信息") { section = "设备信息" } },
        footer = {
            if (app.running) Footer("全部停止并配置", "返回", close) { section = "停止" }
            else
                Footer(
                    "开始抓包",
                    "仅保存",
                    {
                        if (valid) {
                            save()
                            close()
                        } else section = "HTTPS 调试"
                    },
                    valid,
                ) {
                    save()
                    start()
                }
        },
    ) {
        Scroll {
            if (app.running) Note("会话正在运行，更改采集方式需要先停止。")
            Gap(4)
            Section("目标应用")
            HLine(
                Modifier.fillMaxWidth()
                    .clickable(enabled = !app.running) { section = "应用" }
                    .gutter()
                    .heightIn(min = 76.dp),
                14,
            ) {
                AppIdentity(if (lab) LAB else target)
                if (!app.running) IconLine(Glyph.ChevronRight, Faint, 18)
            }
            Gap(8)
            DividerLine(false)
            Gap(10)
            Section("采集方式", "无需 Root")
            Mode("eBPF 旁路", "需要 Root 和兼容的系统，当前版本未接入。")
            Mode("本地 VPN", "记录连接和明文 HTTP，默认透传 HTTPS。", !lab, !app.running) { lab = false }
            Mode("原始包旁路", "需要 Root 权限，当前版本未接入。")
            Mode("本机实验", "仅访问本机测试服务，无需 VPN。", lab, !app.running) { lab = true }
            Gap(10)
            if (!lab) {
                Section("HTTPS 调试")
                InfoRow(
                    "调试代理 (MITM)",
                    host.ifEmpty { "未启用" },
                    click =
                        if (app.running) null
                        else {
                            { section = "HTTPS 调试" }
                        },
                )
                if (!app.running && remember(app.running) { app.hasVpn })
                    Note("当前有其他 VPN 在运行，授权后可能会断开。", true)
                else Note("完整请求可以重放。HTTPS 断点需开启调试代理。")
                if (Build.VERSION.SDK_INT >= 37) {
                    var allowed by remember {
                        mutableStateOf(
                            app.checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) ==
                                PackageManager.PERMISSION_GRANTED
                        )
                    }
                    val permit =
                        rememberLauncherForActivityResult(
                            ActivityResultContracts.RequestPermission()
                        ) {
                            allowed = it
                        }
                    if (!allowed)
                        InfoRow("局域网访问", "按需授权") {
                            permit.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                        }
                }
            } else Note("内置客户端支持断点、重放和防护切换，防护仅作用于内置测试客户端，不接管其他应用流量。")
            Gap(8)
            DividerLine()
            HLine(Modifier.gutter().padding(vertical = 10.dp)) {
                IconLine(Glyph.ShieldCheck, Body, 18)
                Column(Modifier.weight(1f)) {
                    Label("抓包期间继续执行防护规则", size = 15, bold = true)
                    Label(if (protect) "仅在匹配条件可见时生效" else "断点规则仍然生效", size = 13, color = Muted)
                }
                Toggle(protect, "抓包期间继续执行防护规则", !app.running) { protect = it }
            }
        }
    }
}

@Composable
private fun Mode(
    title: String,
    description: String,
    on: Boolean = false,
    enabled: Boolean = false,
    click: (() -> Unit)? = null,
) {
    HLine(
        Modifier.fillMaxWidth()
            .then(
                if (click != null) Modifier.selectable(on, enabled, Role.RadioButton, click)
                else Modifier
            )
            .gutter()
            .heightIn(min = 76.dp)
            .padding(vertical = 10.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Label(title, size = 16, color = if (click == null) Muted else Ink, bold = on)
            Gap(3)
            Label(description, size = 13, color = Muted)
        }
        if (click == null) IconLine(Glyph.LockKeyhole, Faint, 18)
        else
            Box(
                Modifier.size(20.dp).border(2.dp, if (on) Ink else Dim, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (on) Box(Modifier.size(10.dp).background(Ink, CircleShape))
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
            if (id != "" && id != LAB)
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
        else
            IconLine(
                when (id) {
                    LAB -> Glyph.FlaskConical
                    "" -> Glyph.LayoutGrid
                    else -> Glyph.Package
                },
                Body,
                23,
            )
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
fun AppPicker(app: CapApp, initial: String, close: () -> Unit, pick: (String) -> Unit) {
    var search by rememberSaveable { mutableStateOf("") }
    var selected by rememberSaveable { mutableStateOf(initial) }
    var all by rememberSaveable { mutableStateOf(false) }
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
        "选择目标应用",
        close,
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
            Segments(listOf("指定应用", "全部应用"), if (all) 1 else 0) { all = it == 1 }
        }
        Gap(10)
        Section(
            if (all) "采集全部应用" else "选择要采集的应用",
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
                        .selectable(on, !all, Role.RadioButton) { selected = item.id }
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

package dev.axiomcap

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
internal fun PluginsPage(app: CapApp, startTools: Boolean, close: () -> Unit) {
    val manager = app.plugins
    var tab by rememberSaveable { mutableIntStateOf(if (startTools) 2 else 0) }
    var selected by rememberSaveable { mutableStateOf("") }
    var sources by rememberSaveable { mutableStateOf(false) }
    var tool by rememberSaveable { mutableStateOf("") }
    val currentTool = manager.tools.find { it.key == tool }
    var candidate by remember { mutableStateOf<PluginCandidate?>(null) }
    var enabling by remember { mutableStateOf<AppPlugin?>(null) }
    var importing by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importing = true
            app.work {
                try {
                    candidate = withContext(Dispatchers.IO) {
                        val bytes = app.contentResolver.openInputStream(uri)?.use { it.boundedBytes() }
                        inspectPlugin(bytes ?: error("无法读取插件包"))
                    }
                } finally {
                    importing = false
                }
            }
        }
    }
    fun toggle(plugin: AppPlugin) {
        if (plugin.enabled) manager.change(plugin.pkg, "disable") else enabling = plugin
    }
    val detail = manager.items.find { it.pkg.id == selected }
    val preview = candidate
    when {
        currentTool != null -> PluginActionPage(app, currentTool) { tool = "" }
        preview != null -> InstallPreview(manager, preview, { candidate = null }) {
            candidate = null
            sources = false
            tab = 0
            selected = preview.pkg.id
        }
        sources -> PluginSources(app, { sources = false }) { candidate = it }
        detail != null -> key(detail.pkg.digest) {
            PluginDetail(app, detail, { toggle(detail) }) { selected = "" }
        }
        else -> Page(
            "插件", close,
            action = {
                Link("导入", icon = Glyph.Import) {
                    if (!manager.busy && !importing) picker.launch(arrayOf("*/*"))
                }
            },
        ) {
            Tabs(listOf("已安装", "插件库", "工具"), tab) { tab = it }
            if (manager.busy || importing) LinearProgressIndicator(Modifier.fillMaxWidth())
            when (tab) {
                0 -> Scroll {
                    if (manager.items.isEmpty() && !manager.busy)
                        Empty(Glyph.Package, "还没有安装插件", "从插件库选择功能，或导入本地 .axplugin 文件。安装后由你决定授权范围。") {
                            Act("浏览插件库", Modifier.fillMaxWidth()) { tab = 1 }
                        }
                    else if (manager.items.isNotEmpty()) {
                        Section("我的插件", "已启用 ${manager.enabled.size} / ${manager.items.size}")
                        manager.items.forEachIndexed { index, plugin ->
                            val pkg = plugin.pkg
                            HLine(Modifier.fillMaxWidth().clickable { selected = pkg.id }.gutter().padding(vertical = 12.dp)) {
                                PluginIdentity(pkg, Modifier.weight(1f), plugin.enabled)
                                if (index > 0) TinyButton(Glyph.ArrowUp, "上移 ${pkg.name}", Muted, 36, 17, !manager.busy) {
                                    manager.change(pkg, "up")
                                }
                                Toggle(plugin.enabled, "启用 ${pkg.name}", !manager.busy) { toggle(plugin) }
                            }
                            DividerLine()
                        }
                        if (manager.items.any { it.pkg.rewrites })
                            Note("请求和响应各执行第一条匹配的改写。手动断点和已有脚本优先，之后按插件列表顺序匹配。")
                    }
                    Note("插件与应用在同一进程内运行，仅安装可信来源的插件。原有脚本和快速改包仍在「JavaScript 脚本」中管理。")
                }
                1 -> PluginLibrary(app, { sources = true }) { candidate = it }
                else -> PluginTools(app) { tool = it.key }
            }
        }
    }
    enabling?.let { p ->
        Confirm(
            "启用插件？", "请核对权限和范围。正文和地址可能包含敏感信息，请仅启用你信任的代码。",
            "确认启用", { enabling = null },
            preview = {
                PluginIdentity(p.pkg, Modifier.fillMaxWidth())
                Column { PluginGrants(p.pkg, p.scope) }
            },
        ) { manager.change(p.pkg, "enable") }
    }
}

@Composable
private fun PluginLibrary(app: CapApp, sources: () -> Unit, choose: (PluginCandidate) -> Unit) {
    var packages by remember { mutableStateOf<List<PluginCandidate>?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try {
            packages = withContext(Dispatchers.IO) {
                app.assets.list("plugins").orEmpty().sorted().map {
                    app.assets.open("plugins/$it").use { stream -> inspectPlugin(stream.boundedBytes()) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "无法读取内置插件"
        }
    }
    Scroll {
        InfoRow("订阅源", "添加与刷新", icon = Glyph.Package, click = sources)
        Section("随应用提供", "本地可用")
        if (error.isNotEmpty()) Note(error, true) else if (packages == null)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        packages?.forEach { candidate ->
            val pkg = candidate.pkg
            val old = app.plugins.items.find { it.pkg.id == pkg.id }
            val same = old?.pkg?.digest == pkg.digest
            Column(Modifier.fillMaxWidth().clickable(!same) { choose(candidate) }.gutter().padding(vertical = 14.dp)) {
                HLine {
                    PluginIdentity(pkg, Modifier.weight(1f))
                    if (same) Pill("已安装", Glyph.Check, Green)
                    else Pill(if (old == null) "安装" else "替换", color = Active)
                }
                Gap(9)
                Label(pkg.description, size = 14, color = Body)
            }
            DividerLine()
        }
        Note("也可用右上角「导入」安装或更新 .axplugin 文件。相同 ID 会在确认后替换。")
    }
}

@Composable
private fun InstallPreview(manager: PluginManager, candidate: PluginCandidate, close: () -> Unit, done: () -> Unit) {
    val pkg = candidate.pkg
    val old = manager.items.find { it.pkg.id == pkg.id }
    val same = old?.pkg?.digest == pkg.digest
    Page(
        if (old == null) "安装插件" else "替换插件",
        close,
        footer = {
            Footer(if (old == null) "确认安装" else "确认替换", "取消", close, !same && !manager.busy) {
                manager.change(pkg, "install", candidate.data, done = done)
            }
        },
    ) {
        Scroll {
            Column(Modifier.gutter().padding(vertical = 16.dp)) {
                PluginIdentity(pkg, Modifier.fillMaxWidth())
                if (pkg.description.isNotEmpty()) {
                    Gap(14)
                    Label(pkg.description, color = Body)
                }
            }
            if (candidate.verifiedHost.isNotEmpty()) Note("已验证订阅目录签名和安装包摘要 · " + candidate.verifiedHost)
            PluginMetadata(pkg)
            if (same) Note("已安装完全相同的插件包。")
            else if (old != null) {
                Note("将替换 ${old.pkg.name} v${old.pkg.version}。保留作用范围，清除原设置和私有数据，停用并重新授权。可回退一次。", true)
                val added = pkg.permissions - old.pkg.permissions.toSet()
                if (added.isNotEmpty()) Note("新增权限 · " + added.joinToString("、") { pluginPermissions[it] ?: it }, true)
            }
            Section("启用后可用的权限")
            Column(Modifier.gutter()) { PluginGrants(pkg, old?.scope ?: pkg.initialScope) }
            Note("安装后默认停用。作者和名称由插件声明，请核对来源和 SHA-256。")
        }
    }
}

@Composable
private fun PluginGrants(pkg: PluginPackage, scope: Json) {
    if (pkg.usesRecords) {
        Label(scope.scopeTitle(), color = Active)
        Gap(6)
        Label("读取匹配记录的应用、主机、路径、方法、状态和耗时等摘要", color = Body)
    }
    if ("decoders" in pkg.kinds || "encoders" in pkg.kinds) Label("读取主动交给编解码器的数据", color = Body)
    if ("tools" in pkg.kinds) Label("读取在插件工具中输入的内容", color = Body)
    pkg.permissions.forEach {
        Gap(4)
        Label("· " + (pluginPermissions[it] ?: it), color = if (it.endsWith(".write")) Danger else Body)
    }
    if (pkg.rewrites) {
        Gap(7)
        Label("对当前及以后的本地 VPN、Root 透明代理抓包生效。改动会随报文发出或交付。", color = Gold)
    }
}

@Composable
private fun PluginIdentity(pkg: PluginPackage, modifier: Modifier, active: Boolean = false) {
    val icon = remember(pkg.icon) {
        if (pkg.icon.isBlank()) null else {
            val data = Base64.decode(pkg.icon, Base64.DEFAULT)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, opts)
            if (opts.outWidth in 1..256 && opts.outHeight in 1..256)
                BitmapFactory.decodeByteArray(data, 0, data.size)?.asImageBitmap() else null
        }
    }
    HLine(modifier, 12) {
        Box(
            Modifier.size(42.dp).clip(RoundedCornerShape(10.dp)).background(if (active) Wash else Base),
            contentAlignment = Alignment.Center,
        ) {
            if (icon != null) Image(icon, null, Modifier.fillMaxSize())
            else IconLine(
                when (pkg.kinds.first()) {
                    "inspectors" -> Glyph.Search
                    "annotations" -> Glyph.Pencil
                    "decoders", "encoders" -> Glyph.Code
                    "analyzers", "exporters" -> Glyph.Activity
                    "request", "response" -> Glyph.ArrowRight
                    else -> Glyph.Package
                },
                if (active) Active else Body,
            )
        }
        Column(Modifier.weight(1f)) {
            Label(pkg.name, size = 16, bold = true, lines = 2)
            Gap(4)
            Label("v${pkg.version} · ${pkg.features}", size = 13, color = if (active) Active else Muted, lines = 3)
        }
    }
}

@Composable
private fun PluginMetadata(pkg: PluginPackage) {
    InfoRow("插件 ID", pkg.id, true)
    if (pkg.author.isNotEmpty()) InfoRow("作者", pkg.author)
    Section("SHA-256") { CopyTextButton("复制插件摘要", pkg.digest) }
    SelectionContainer { Label(pkg.digest, Modifier.gutter(), size = 13, color = Muted, mono = true) }
    Gap(10)
}

@Composable
private fun PluginDetail(app: CapApp, plugin: AppPlugin, toggle: () -> Unit, close: () -> Unit) {
    val pkg = plugin.pkg
    val manager = app.plugins
    var page by rememberSaveable { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    fun back() { page = "" }
    val action = plugin.actions.find { it.key == page }
    when {
        page == "settings" -> PluginSettings(manager, plugin, ::back)
        page == "source" || page == "events" -> PluginInfoPage(pkg, page, ::back)
        action != null && plugin.enabled -> PluginActionPage(app, action, close = ::back)
        else -> {
            val export = rememberPluginWriter(app, "application/octet-stream") {
                pkg.call("export").pluginData()
            }
            Page("插件详情", close) {
                Scroll {
                    HLine(Modifier.gutter().padding(vertical = 14.dp)) {
                        PluginIdentity(pkg, Modifier.weight(1f), plugin.enabled)
                        Toggle(plugin.enabled, "启用 ${pkg.name}", !manager.busy) { toggle() }
                    }
                    if (pkg.description.isNotEmpty()) Note(pkg.description)
                    if (pkg.settings.isNotEmpty() || pkg.usesRecords)
                        InfoRow("设置与范围", if (pkg.usesRecords) plugin.scope.scopeTitle() else "配置", icon = Glyph.Settings) {
                            page = "settings"
                        }
                    Section("扩展功能")
                    plugin.actions.forEach { a ->
                        val canRun = plugin.enabled && (a.kind == "tools" || a.needsSession && app.viewedSession.isNotEmpty())
                        InfoRow(a.title, pluginKinds.getValue(a.kind), click = if (canRun) ({ page = a.key }) else null)
                    }
                    if (pkg.rewrites && !app.targetBackend("debug").controlsTraffic)
                        Note("eBPF 旁路只读。报文改写仅在本地 VPN 或 Root 透明代理抓包时生效。", true)
                    if ("inspectors" in pkg.kinds) Note("在匹配的记录详情中点「插件分析」。")
                    if ("encoders" in pkg.kinds || "decoders" in pkg.kinds) Note("启用后可在「编解码」选择插件操作。")
                    if (plugin.actions.any { it.needsSession }) Note("打开会话后从「分析 → 插件工具」运行。")
                    Section("权限")
                    Column(Modifier.gutter()) { PluginGrants(pkg, plugin.scope) }
                    Gap(12)
                    InfoRow("运行记录", "本次启动", icon = Glyph.History) { page = "events" }
                    InfoRow("查看源码", "只读", icon = Glyph.Code) { page = "source" }
                    InfoRow("导出插件", ".axplugin", icon = Glyph.Upload) { export("${pkg.id}-${pkg.version}.axplugin") }
                    Note("导出原始安装包，不包含使用时的设置、私有数据或会话。")
                    PluginMetadata(pkg)
                    if ("storage" in pkg.permissions)
                        InfoRow("清除私有数据", "同时停用") { confirm = "clear" }
                    if (plugin.previous.isNotEmpty())
                        InfoRow("回退版本", "v${plugin.previous}", icon = Glyph.RotateCcw) { confirm = "rollback" }
                    Gap(18)
                    Act("卸载插件", Modifier.fillMaxWidth().gutter(), Style.DangerAlt, !manager.busy) { confirm = "remove" }
                }
            }
        }
    }
    if (confirm.isNotEmpty()) {
        val op = confirm
        val title = when (op) {
            "rollback" -> "回退版本"
            "clear" -> "清除私有数据"
            else -> "卸载插件"
        }
        Confirm(
            "$title？",
            when (op) {
                "rollback" -> "将回退至 v${plugin.previous}，清除当前设置和私有数据，保留范围并停用插件。"
                "clear" -> "将停用插件并清除私有数据，保留插件设置。"
                else -> "将删除 ${pkg.name} 的安装包、历史版本、设置和私有数据。"
            },
            title, { confirm = "" },
        ) {
            manager.change(pkg, op) { if (op == "remove") close() }
        }
    }
}

@Composable
private fun PluginSettings(manager: PluginManager, plugin: AppPlugin, close: () -> Unit) {
    var values by remember { mutableStateOf(plugin.values) }
    var scope by remember { mutableStateOf(plugin.scope) }
    Page("设置与范围", close, footer = {
        Footer(if (plugin.enabled) "保存并停用" else "保存设置", "取消", close, !manager.busy) {
            val next = json()
            listOf("app", "host", "method", "path").forEach {
                val s = scope.str(it).trim()
                next.put(it, if (it == "method") s.uppercase() else s)
            }
            manager.change(plugin.pkg, "settings", scope = next, values = values, done = close)
        }
    }) {
        Scroll {
            if (plugin.pkg.settings.isNotEmpty()) {
                Section("插件设置")
                PluginFields(plugin.pkg.settings, values) { values = it }
            }
            if (plugin.pkg.usesRecords) {
                Section("作用范围")
                listOf("app" to "应用包名", "host" to "精确主机名或 IP", "method" to "HTTP 方法", "path" to "编码路径，如 /items")
                    .forEach { (key, title) ->
                        Entry(scope.str(key), Modifier.gutter().fillMaxWidth(), title) {
                            if (it.length <= 2048) scope = scope.copy().put(key, it)
                        }
                        Gap(10)
                    }
                Note("留空表示不限。所有条件需同时满足，路径忽略查询参数。此范围不限制手动输入的工具或编解码数据。")
            }
            if (plugin.enabled) Note("保存后插件会停用，请重新确认权限和范围。", true)
        }
    }
}

@Composable
private fun PluginInfoPage(pkg: PluginPackage, page: String, close: () -> Unit) {
    var result by remember { mutableStateOf<Json?>(null) }
    var error by remember { mutableStateOf("") }
    var file by rememberSaveable { mutableStateOf("manifest.json") }
    val source = page == "source"
    LaunchedEffect(page) {
        try {
            result = withContext(Dispatchers.IO) { pkg.call(page) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "加载失败" }
    }
    Page(if (source) "查看源码" else "运行记录", close) {
        Scroll {
            if (error.isNotEmpty()) Note(error, true)
            else if (result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            result?.let { reply ->
                if (source) {
                    val files = reply.getJSONObject("Files")
                    HLine(Modifier.horizontalScroll(rememberScrollState()).gutter().padding(vertical = 12.dp)) {
                        files.keys().asSequence().sorted().forEach { name ->
                            Pill(name, color = if (name == file) Active else Muted) { file = name }
                        }
                    }
                    Section(file) { CopyTextButton("复制源码", files.str(file)) }
                    val code = files.str(file)
                    if (code.length > 32768) BodyText(code) else CodeBox(code, javascript = file.endsWith(".js"))
                } else {
                    val events = reply.optJSONArray("Events")?.objects().orEmpty()
                    Note("保留本次启动中最近 40 次运行的时间和结果，不记录报文、输出或异常内容。")
                    if (events.isEmpty()) Note("还没有运行记录。")
                    events.forEach {
                        InfoRow(it.str("Title"), stamp(it.optLong("At"), "HH:mm:ss") + " · " +
                            it.str("Result") + " · " + it.optLong("Duration") + " ms")
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberPluginWriter(app: CapApp, mime: String, data: () -> ByteArray): (String) -> Unit {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        if (uri != null) app.work {
            withContext(Dispatchers.IO) {
                val bytes = data()
                val out = app.contentResolver.openOutputStream(uri, "wt") ?: error("无法写入文件")
                out.use { it.write(bytes) }
            }
            app.message = "已导出"
        }
    }
    return { name -> launcher.launch(name) }
}

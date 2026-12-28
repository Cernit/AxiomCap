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

private enum class PluginGroup(val title: String) {
    SIMULATION("场景模拟"), ANALYSIS("流量分析"), DATA("数据处理"),
}

private fun PluginPackage.group() = when {
    shapesNetwork || "responders" in kinds -> PluginGroup.SIMULATION
    usesRecords -> PluginGroup.ANALYSIS
    else -> PluginGroup.DATA
}

@Composable
internal fun PluginLibrary(app: CapApp, sources: () -> Unit, choose: (PluginCandidate) -> Unit) {
    var packages by remember { mutableStateOf<Map<PluginGroup, List<PluginCandidate>>?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try {
            packages = withContext(Dispatchers.IO) {
                app.assets.list("plugins").orEmpty().sorted().map {
                    app.assets.open("plugins/$it").use { stream -> inspectPlugin(stream.boundedBytes()) }
                }.groupBy { it.pkg.group() }.toSortedMap()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: "无法读取内置插件"
        }
    }
    Scroll {
        InfoRow("订阅源", "添加与刷新", icon = Glyph.Package, click = sources)
        if (error.isNotEmpty()) Note(error, true) else if (packages == null)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        packages?.forEach { (group, candidates) ->
            Section(group.title)
            candidates.forEach { candidate ->
                val pkg = candidate.pkg
                val old = app.plugins.items.find { it.pkg.id == pkg.id }
                val same = old?.pkg?.digest == pkg.digest
                Column(Modifier.fillMaxWidth().clickable { choose(candidate) }.gutter().padding(vertical = 14.dp)) {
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
        }
        Note("内置插件可离线安装。也可导入本地 .axplugin 文件，相同 ID 会在确认后替换。")
    }
}

@Composable
internal fun InstallPreview(
    manager: PluginManager, candidate: PluginCandidate, export: ((String) -> Unit)?, close: () -> Unit, done: () -> Unit,
) {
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
            if (export != null) {
                Note("原脚本会保留。插件包含脚本源码和匹配范围。")
                InfoRow("导出插件", ".axplugin", icon = Glyph.Upload) { export("${pkg.id}-${pkg.version}.axplugin") }
            }
            PluginMetadata(pkg)
            if (same) Note("已安装完全相同的插件包。")
            else if (old != null) {
                Note("将替换 ${old.pkg.name} v${old.pkg.version}。保留作用范围，清除原设置和私有数据，停用并重新授权。可回退一次。", true)
                val added = pkg.permissions - old.pkg.permissions.toSet()
                if (added.isNotEmpty()) Note("新增权限 · " + added.joinToString("、") { pluginPermissions[it] ?: it }, true)
            }
            Section("启用后可用的权限")
            Column(Modifier.gutter()) { PluginGrants(pkg, manager.scopeLabel(pkg, old?.scope ?: pkg.initialScope)) }
            Note("安装后默认停用。作者和名称由插件声明，请核对来源和 SHA-256。")
        }
    }
}

@Composable
internal fun PluginGrants(pkg: PluginPackage, scopeLabel: String) {
    if (pkg.hasScope) {
        Label(scopeLabel, color = Active)
        Gap(6)
        if (pkg.usesRecords) Label("读取匹配记录的应用、主机、路径、方法、状态和耗时等摘要", color = Body)
        else Label("插件仅接收设置，匹配和传输由引擎处理。", color = Body)
    }
    if ("decoders" in pkg.kinds || "encoders" in pkg.kinds) Label("读取主动交给编解码器的数据", color = Body)
    if ("tools" in pkg.kinds) Label("读取在插件工具中输入的内容", color = Body)
    pkg.permissions.forEach {
        Gap(4)
        Label("· " + (pluginPermissions[it] ?: it),
            color = if (it.endsWith(".write") || it == "response.provide" || it == "network.shape") Danger else Body)
    }
    if (pkg.shapesNetwork) {
        Gap(7)
        Label("仅影响一次可控抓包。停止抓包、切换目标或抓包方式后自动关闭，保留设置。", color = Gold)
    } else if ("responders" in pkg.kinds) {
        Gap(7)
        Label("仅处理本地 VPN、Root 代理解析到的 HTTP。拦截优先，其次由首个匹配的本地应答插件处理，跳过断点和改写。应答失败也不会转发。", color = Gold)
    } else if (pkg.rewrites) {
        Gap(7)
        Label("对当前及以后的本地 VPN、Root 透明代理抓包生效。改动会随报文发出或交付。", color = Gold)
    }
}

@Composable
internal fun PluginIdentity(pkg: PluginPackage, modifier: Modifier, active: Boolean = false) {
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
                    "passive" -> Glyph.ShieldCheck
                    "responders" -> Glyph.FlaskConical
                    "inspectors" -> Glyph.Search
                    "annotations" -> Glyph.Pencil
                    "decoders", "encoders" -> Glyph.Code
                    "analyzers", "exporters" -> Glyph.Activity
                    "networkProfiles" -> Glyph.Gauge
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
internal fun PluginDetail(
    app: CapApp, plugin: AppPlugin, toggle: () -> Unit, order: (RewriteStage, String) -> Unit, close: () -> Unit,
) {
    val pkg = plugin.pkg
    val manager = app.plugins
    var page by rememberSaveable { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    fun back() { page = "" }
    val action = plugin.actions.find { it.key == page }
    when {
        page == "settings" -> PluginSettings(app, plugin, ::back)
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
                    RewriteWarnings(app.rewritePlan, plugin.extensionKey, order)
                    if (pkg.description.isNotEmpty()) Note(pkg.description)
                    val scopeLabel = manager.scopeLabel(pkg, plugin.effectiveScope)
                    if (pkg.settings.isNotEmpty() || pkg.hasScope)
                        InfoRow("设置与范围", if (pkg.hasScope) scopeLabel else "配置", icon = Glyph.Settings) {
                            page = "settings"
                        }
                    if (pkg.shapesNetwork) {
                        plugin.network?.let { Note(it.networkSummary(), true) }
                        if (!app.methodSetup.capabilities.controlsTraffic)
                            Note("eBPF 旁路只读。请先选择本地 VPN 或 Root 透明代理。", true)
                        else if (!plugin.enabled) Note("在「设置与范围」选择场景或自定义参数。打开开关后可预览，确认后生效。")
                    }
                    Section("扩展功能")
                    plugin.actions.forEach { a ->
                        val canRun = plugin.enabled && (a.kind == "tools" || a.needsSession && app.viewedSession.isNotEmpty())
                        InfoRow(a.title, pluginKinds.getValue(a.kind), click = if (canRun) ({ page = a.key }) else null)
                    }
                    if (pkg.rewrites && !app.methodSetup.capabilities.controlsTraffic)
                        Note("eBPF 旁路只读。报文改写仅在本地 VPN 或 Root 透明代理抓包时生效。", true)
                    if ("passive" in pkg.kinds) {
                        val issues = pkg.entries("passive").flatMap { it.optJSONArray("issues")?.objects().orEmpty() }
                        var expanded by remember { mutableStateOf(false) }
                        InfoRow("检查规则", "${issues.size} 项 · " + if (expanded) "收起" else "展开") { expanded = !expanded }
                        if (expanded) issues.forEach { FindingDescription(it) }
                        Note("启用后自动检查新抓到的 HTTP 请求，结果出现在抓包列表和「被动检查」。停用会保留已生成的结果。")
                    }
                    if ("inspectors" in pkg.kinds) Note("在匹配的记录详情中点「插件分析」。")
                    if ("encoders" in pkg.kinds || "decoders" in pkg.kinds) Note("启用后可在「编解码」选择插件操作。")
                    if (plugin.actions.any { it.needsSession }) Note("打开会话后从「分析 → 分析工具 → 插件工具」运行。")
                    Section("权限")
                    Column(Modifier.gutter()) { PluginGrants(pkg, scopeLabel) }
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
internal fun PluginSettings(app: CapApp, plugin: AppPlugin, close: () -> Unit) {
    val manager = app.plugins
    var picking by remember { mutableStateOf(false) }
    var sample by remember { mutableStateOf<Pair<Json, Json>?>(null) }
    val sampleFields = plugin.pkg.settings.filter { it.has("sample") }
    val coroutine = rememberCoroutineScope()
    var values by remember { mutableStateOf(plugin.values) }
    var scope by remember { mutableStateOf(plugin.scope) }
    if (picking) ScriptSamples(app, { picking = false }, "从记录填入设置") { id ->
        picking = false
        coroutine.launch {
            try {
                val msg = withContext(Dispatchers.Default) { Bridge.forRecord(id, "scriptSample", "ID" to id) }
                val response = msg.optJSONObject("response") ?: error("该记录没有可用的原始响应")
                val row = if (id.isEmpty()) null else app.inspectionRows.firstOrNull { it.str("ID") == id } ?: error("记录已移出内存")
                val draft = UserScript.draft(row, true)
                val filled = values.copy()
                for (field in sampleFields) {
                    val content = when (field.str("sample")) {
                        "response.body" -> {
                            require(!response.isNull("body")) { "请选择有完整文本响应的记录" }
                            response.str("body")
                        }
                        "response.status" -> response.str("status")
                        else -> {
                            val type = response.optJSONObject("headers")?.optJSONArray("content-type")?.optString(0)
                            json("Content-Type" to type.orEmpty().ifBlank { "text/plain" }, "Cache-Control" to "no-store").toString()
                        }
                    }
                    require(content.toByteArray().size <= 4096) { "所选响应超过插件设置的 4 KiB 限制" }
                    filled.put(field.str("id"), content)
                }
                sample = json("app" to draft.appId, "host" to draft.host, "method" to (row?.str("Method") ?: "GET"),
                    "path" to (row?.str("Path")?.substringBefore('?') ?: "/v2/items")) to filled
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { app.message = e.message ?: "无法读取记录" }
        }
    }
    sample?.let { (target, filled) ->
        Confirm("从响应填入设置？", "将更新匹配范围和以下字段，其他设置保持不变。", "填入", { sample = null }, preview = {
            Label(target.scopeTitle(), bold = true)
            Label(sampleFields.joinToString("、") { it.str("title") }, color = Body)
        }) { scope = target; values = filled }
    }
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
                if (sampleFields.isNotEmpty()) InfoRow("从记录填入设置", "原始响应与范围", icon = Glyph.Import) { picking = true }
                Section("插件设置")
                PluginFields(plugin.pkg.settings, values) { values = it }
            }
            if (plugin.pkg.hasScope) {
                Section("作用范围")
                if (plugin.pkg.shapesNetwork) {
                    val target = manager.captureSetup.target
                    Note(if (target.isEmpty()) "请填写应用包名或精确主机。所有条件需同时满足，路径忽略查询参数。"
                        else "应用包名留空时使用当前目标 $target。路径忽略查询参数。")
                }
                listOf("app" to "应用包名", "host" to "精确主机名或 IP", "method" to "HTTP 方法", "path" to "编码路径，如 /items")
                    .forEach { (key, title) ->
                        if ("responders" in plugin.pkg.kinds || plugin.pkg.shapesNetwork)
                            Label(title, Modifier.gutter().padding(bottom = 4.dp), size = 13, color = Muted)
                        Entry(scope.str(key), Modifier.gutter().fillMaxWidth(), title, description = title) {
                            if (it.length <= 2048) scope = scope.copy().put(key, it)
                        }
                        Gap(10)
                    }
                if ("responders" in plugin.pkg.kinds)
                    Note("本地应答必须指定主机。空路径会覆盖该主机全部接口。路径匹配忽略查询串。", true)
                else if (!plugin.pkg.shapesNetwork)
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

package dev.axiomcap

import android.util.Base64
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import org.json.JSONArray

// Only host UI actions can reach this client. Packages supply no headers,
// absolute URLs, redirects or authentication. All paths stay under the index.
internal fun sourceUri(text: String): URI {
    val uri = runCatching { URI(text) }.getOrNull()
    require(uri != null && text.length <= 1024 && uri.scheme == "https" && !uri.host.isNullOrEmpty() &&
        uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
        uri.rawPath.startsWith("/") && !uri.rawPath.endsWith("/") && uri.normalize() == uri &&
        uri.port in -1..65535) { "请填写 HTTPS 目录文件地址，不含查询参数或身份信息" }
    return uri
}

private fun fetchPluginFile(uri: URI, limit: Int): ByteArray {
    val conn = uri.toURL().openConnection() as HttpsURLConnection
    return try {
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        check(conn.responseCode == 200) { "下载失败 · HTTP ${conn.responseCode}" }
        conn.inputStream.use { it.boundedBytes(limit) }
    } finally {
        conn.disconnect()
    }
}

internal fun signedCatalog(source: Json, fetch: (URI, Int) -> ByteArray = ::fetchPluginFile): Json {
    val url = sourceUri(source.str("url"))
    val key = source.str("key")
    val valid = runCatching { Base64.decode(key, Base64.DEFAULT).size == 32 }.getOrDefault(false)
    require(valid) { "请核对 Ed25519 公钥" }
    val raw = fetch(url, 128 * 1024)
    val reply = Bridge.invoke(
        "plugin", "Action" to "verifyCatalog", "Data" to raw.pluginData(),
        "Plugin" to json("Key" to key, "Digest" to source.str("digest")),
        "Rev" to source.optJSONObject("catalog")?.optLong("revision"),
    )
    return source.copy().put("catalog", reply.getJSONObject("Catalog")).put("digest", reply.str("Digest"))
}

// Only the already confirmed plan can request a fetch. Keep the verified
// digest and previous revision for the same address and signing key.
internal fun verifiedCatalogs(
    requests: JSONArray, existing: List<Json>, fetch: (URI, Int) -> ByteArray = ::fetchPluginFile,
): List<Json> = requests.objects().map { item ->
    val old = existing.find { it.str("url") == item.str("url") && it.str("key") == item.str("key") }
    if (item.optBoolean("refresh")) signedCatalog(old ?: json("url" to item.str("url"), "key" to item.str("key")), fetch)
    else checkNotNull(old) { "订阅源已变化，请重新读取。" }
}

internal fun downloadPlugin(source: Json, entry: Json, fetch: (URI, Int) -> ByteArray = ::fetchPluginFile): PluginCandidate {
    val root = sourceUri(source.str("url"))
    val target = root.resolve(entry.str("file"))
    require(target.scheme == root.scheme && target.rawAuthority == root.rawAuthority &&
        target.rawPath.startsWith(root.resolve(".").rawPath)) { "插件地址超出订阅源范围" }
    val bytes = fetch(target, 256 * 1024)
    val reply = Bridge.invoke(
        "plugin", "Action" to "inspect", "Data" to bytes.pluginData(),
        "Plugin" to json("Digest" to entry.getString("sha256")),
    )
    val pkg = PluginPackage(reply)
    check(pkg.id == entry.str("id") && pkg.name == entry.str("name") && pkg.version == entry.str("version")) {
        "插件信息与目录不符"
    }
    return PluginCandidate(pkg, bytes, root.host)
}

@Composable
internal fun PluginSources(app: CapApp, close: () -> Unit, choose: (PluginCandidate) -> Unit) {
    val sources = app.workspace.catalogs
    val revision = app.workspace.revision("sources")
    var selected by rememberSaveable { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var publicKey by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var issue by remember { mutableStateOf("") }
    var remove by remember { mutableStateOf(false) }
    val source = sources.find { it.str("url") == selected }
    val scope = rememberCoroutineScope()
    fun save(list: List<Json>, refresh: String = "", done: () -> Unit) {
        if (busy || app.workspace.saving) return
        val patch = JSONArray(list.map {
            json("url" to it.str("url"), "key" to it.str("key"), "refresh" to (it.str("url") == refresh))
        })
        app.workspace.saveDomain("sources", json("sources" to patch), revision, done)
    }
    fun load(job: suspend () -> Unit) {
        if (busy) return
        busy = true
        issue = ""
        scope.launch {
            try { job() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { issue = e.message ?: "读取订阅源失败" }
            finally { busy = false }
        }
    }
    fun back() {
        if (selected.isEmpty() || busy) close()
        else {
            selected = ""
            issue = ""
        }
    }
    Page(
        if (source == null) "插件订阅源" else source.getJSONObject("catalog").str("name"),
        ::back,
        action = {
            if (source != null) Link("刷新", icon = Glyph.RotateCcw) {
                save(sources, source.str("url")) {
                    app.message = "目录已校验"
                }
            }
        },
    ) {
        if (busy || app.workspace.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (issue.isNotEmpty()) Note(issue, true)
        Scroll {
            if (source == null) {
                sources.forEach { item ->
                    InfoRow(item.getJSONObject("catalog").str("name"), URI(item.str("url")).host, icon = Glyph.Package) {
                        if (!busy) {
                            selected = item.str("url")
                            issue = ""
                        }
                    }
                }
                Section("添加订阅源", "${sources.size} / 8")
                Note("请从可信渠道获取目录地址和签名公钥。只有添加、刷新或下载时才联网。不会自动安装或启用插件。")
                Entry(address, Modifier.gutter().fillMaxWidth(), "HTTPS 目录文件地址") {
                    if (it.length <= 1024) address = it
                }
                Gap(10)
                Entry(publicKey, Modifier.gutter().fillMaxWidth(), "Ed25519 公钥（Base64）", multi = true, minRows = 2) {
                    if (it.length <= 128) publicKey = it
                }
                Gap(16)
                Act("校验并添加", Modifier.fillMaxWidth().gutter(),
                    enabled = !busy && sources.size < 8 && address.isNotBlank() && publicKey.isNotBlank()) {
                    val entry = json("url" to address.trim(), "key" to publicKey.trim())
                    if (sources.any { it.str("url") == entry.str("url") }) issue = "已添加此地址"
                    else save(sources + entry) {
                        issue = ""
                        selected = entry.str("url")
                        address = ""
                        publicKey = ""
                    }
                }
            } else {
                val catalog = source.getJSONObject("catalog")
                Section("已验证目录", "版本 ${catalog.optLong("revision")}")
                Note(source.str("url"))
                val packages = catalog.getJSONArray("packages").objects()
                if (packages.isEmpty()) Note("此订阅源暂无插件。")
                val updates = remember(source, app.plugins.items) {
                    Bridge.invoke("plugin", "Action" to "catalogUpdates", "Read" to catalog).getJSONObject("Updates")
                }
                packages.forEach { pkg ->
                    val decision = updates.getJSONObject(pkg.str("id"))
                    val same = decision.str("action") == "installed"
                    val title = when {
                        same -> "已安装"
                        decision.str("action") == "download" -> "下载"
                        else -> "替换 v" + decision.str("version")
                    }
                    Column(Modifier.fillMaxWidth().clickable(!same && !busy) {
                        load { choose(withContext(Dispatchers.IO) { downloadPlugin(source, pkg) }) }
                    }.gutter().padding(vertical = 14.dp)) {
                        HLine {
                            Label(pkg.str("name") + " · v" + pkg.str("version"), Modifier.weight(1f), bold = true)
                            Pill(title, color = if (same) Green else Active)
                        }
                        Gap(6)
                        Label(pkg.str("description"), color = Muted)
                    }
                    DividerLine()
                }
                Section("签名公钥") { CopyTextButton("复制公钥", source.str("key")) }
                Label(source.str("key"), Modifier.gutter(), mono = true)
                Gap(24)
                Act("移除订阅源", Modifier.fillMaxWidth().gutter(), Style.DangerAlt, !busy) { remove = true }
                if (remove) Confirm("移除订阅源？", "已安装的插件将保留。", "移除", { remove = false }) {
                    save(sources - source) { back() }
                }
            }
        }
    }
}

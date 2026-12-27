package dev.axiomcap

import android.net.InetAddresses
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import java.net.IDN
import java.net.URI

// Analysis uses the original HTTP origin. No DNS lookup, socket address inference,
// path normalization or query decoding is involved in matching a display rule.
internal data class TargetAddress(
    val scheme: String,
    val host: String,
    val port: Int,
    val path: String,
) {
    val numeric = InetAddresses.isNumericAddress(host)

    companion object {
        fun parse(value: String): TargetAddress {
            require(value.isNotBlank() && value.length <= 2048) { "请填写主机或网址，最多 2048 个字符" }
            val qualified = value.indexOf("://").let { it >= 0 && it + 1 == value.indexOf('/') }
            val uri = runCatching { URI(if (qualified) value else "//$value") }
                .getOrNull() ?: error("请检查网址和路径编码")
            val scheme = uri.scheme.orEmpty().lowercase()
            require(scheme in listOf("", "http", "https")) { "仅支持 HTTP 和 HTTPS" }
            val authority = uri.rawAuthority.orEmpty()
            require(authority.isNotEmpty() && '@' !in authority && '%' !in authority &&
                uri.rawQuery == null && uri.rawFragment == null) {
                "请填写主机，可带端口和路径，请去掉账号、查询串和片段"
            }
            val bracket = authority.startsWith('[')
            val rawHost = if (bracket) authority.substringBefore(']') + "]" else authority.substringBefore(':')
            val suffix = authority.drop(rawHost.length)
            val port = when {
                suffix.isNotEmpty() -> {
                    require(suffix.startsWith(':') && suffix.drop(1).all { it in '0'..'9' }) { "请检查端口" }
                    suffix.drop(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: error("端口须为 1 到 65535")
                }
                scheme == "http" -> 80
                scheme == "https" -> 443
                else -> 0
            }
            val host = if (bracket) {
                val ip = rawHost.removeSurrounding("[", "]")
                require(InetAddresses.isNumericAddress(ip)) { "请检查 IPv6 地址" }
                InetAddresses.parseNumericAddress(ip).hostAddress!!
            } else {
                val name = runCatching { IDN.toASCII(rawHost, IDN.USE_STD3_ASCII_RULES) }
                    .getOrNull().orEmpty().lowercase().removeSuffix(".")
                require(name.isNotEmpty() && name.length <= 253) { "请填写有效的主机名或 IP" }
                name
            }
            val path = uri.rawPath.orEmpty().ifEmpty { "/" }
            val wirePath = if (path.all { it.code < 128 }) path else URI(uri.toASCIIString()).rawPath
            return TargetAddress(scheme, host, port, wirePath)
        }
    }
}

internal data class ScopeRule(
    val address: String,
    val excluded: Boolean = false,
    val subdomains: Boolean = false,
    val exact: Boolean = false,
    val enabled: Boolean = true,
) {
    private val target = TargetAddress.parse(address)

    init {
        require(!subdomains || !target.numeric) { "IP 地址没有子域名" }
    }

    fun matches(origin: TargetAddress, path: String): Boolean {
        if (target.scheme.isNotEmpty() && target.scheme != origin.scheme ||
            target.port != 0 && target.port != origin.port) return false
        if (target.host != origin.host &&
            !(subdomains && !origin.numeric && origin.host.endsWith("." + target.host))) return false
        if (path == target.path) return true
        return !exact && path.startsWith(target.path.let { if (it.endsWith('/')) it else "$it/" })
    }

    fun toJson() = json(
        "Address" to address, "Exclude" to excluded, "Children" to subdomains,
        "Exact" to exact, "Enabled" to enabled,
    )

    companion object {
        fun from(j: Json) = ScopeRule(
            j.str("Address"), j.optBoolean("Exclude"), j.optBoolean("Children"),
            j.optBoolean("Exact"), j.optBoolean("Enabled", true),
        )
    }
}

internal data class TargetScope(val rules: List<ScopeRule> = emptyList()) {
    val active = rules.filter { it.enabled }
    val excludeOnly = active.isNotEmpty() && active.all { it.excluded }

    // Legacy scopes can contain duplicates or names rejected by the current
    // query engine. Cache parsed origins only for this fallback pass.
    fun matcher(): (Json) -> Boolean {
        val origins = mutableMapOf<String, TargetAddress>()
        return fun(row: Json): Boolean {
            val origin = row.str("Origin")
            if (origin.isEmpty() || active.isEmpty()) return false
            val target = runCatching { origins.getOrPut(origin) { TargetAddress.parse(origin) } }
                .getOrNull() ?: return false
            val path = row.str("Path").substringBefore('?').ifEmpty { "/" }
            var included = excludeOnly
            for (rule in active) if (rule.matches(target, path)) {
                if (rule.excluded) return false
                included = true
            }
            return included
        }
    }

    fun updated(index: Int, rule: ScopeRule): TargetScope {
        val next = rules.toMutableList()
        if (index < 0) next.add(rule) else next[index] = rule
        // Switching an existing rule on or off cannot change its identity.
        // Keep legacy rules editable even if the new parser rejects a name.
        if (index < 0 || rule.copy(enabled = rules[index].enabled) != rules[index]) {
            Bridge.invoke("query_scope", "Read" to json("rules" to org.json.JSONArray(next.map { it.condition() })))
        }
        return TargetScope(next)
    }
}

@Composable
internal fun ScopeEditor(
    app: CapApp,
    close: () -> Unit,
    index: Int = -1,
    initial: String = "",
    path: String = "",
) {
    val settings = app.analysisSettings
    val revision = remember { settings.revision }
    val current = settings.scope.rules.getOrNull(index)
    var address by remember { mutableStateOf(current?.address ?: initial) }
    var excluded by remember { mutableStateOf(current?.excluded == true) }
    var children by remember { mutableStateOf(current?.subdomains == true) }
    var exact by remember { mutableStateOf(current?.exact == true) }
    var remove by remember { mutableStateOf(false) }
    val rule = remember(address, excluded, children, exact, current) {
        runCatching { ScopeRule(address.trim(), excluded, children, exact, current?.enabled ?: true) }
    }
    val next = remember(rule, settings.scope) { rule.mapCatching { settings.scope.updated(index, it) } }
    val count = remember(next, app.viewedRows) {
        rule.getOrNull()?.takeIf { next.isSuccess }?.let { r ->
            val preview = TargetScope(listOf(r.copy(excluded = false, enabled = true)))
            app.selectRows(app.viewedRows, RecordFilter(inScope = true), scope = preview).size
        }
    }
    Sheet(
        if (current == null) "添加范围规则" else "编辑范围规则", close,
        footer = {
            Footer("保存规则", "取消", close, next.isSuccess) {
                if (settings.setTarget(next.getOrThrow(), revision)) close()
            }
        },
    ) {
        Gap(10)
        Box(Modifier.gutter()) {
            Segments(listOf("包含", "排除"), if (excluded) 1 else 0) { excluded = it == 1 }
        }
        Section("站点或路径", count?.let { "本会话匹配 $it 条" }.orEmpty())
        Entry(address, Modifier.gutter().fillMaxWidth(), "主机或网址", multi = true, minRows = 1) { address = it }
        if (initial.isNotEmpty() && path.startsWith('/')) {
            HLine(Modifier.gutter()) {
                Link("使用整站", Active) { address = initial; exact = false }
                Link("仅当前路径", Active) { address = initial + path; exact = true }
            }
        }
        if (address.isNotBlank() && next.isFailure) Note(next.exceptionOrNull()?.message ?: "请检查地址", true)
        Note("例如 https://api.example.test/v2。写明协议时使用对应默认端口。只写主机时匹配两种协议的所有端口。")
        Section("包含子域名") { Toggle(children, "包含子域名") { children = it } }
        Section("精确路径") { Toggle(exact, "精确路径") { exact = it } }
        Note(if (exact) "只匹配完全相同的路径，忽略查询串。" else "匹配该路径及下级目录，/v2 不会匹配 /v20。忽略查询串。")
        Note(if (settings.temporary) "规则仅在本次练习中可用，退出练习后清除。" else "规则保存在本机，仅用于显示筛选。")
        if (current != null) Box(Modifier.gutter()) { Link("删除规则", Danger) { remove = true } }
    }
    if (remove) Confirm("删除范围规则", if (settings.temporary) "将从本次练习中移除此规则。"
        else "其他会话中的范围筛选也会随之变化。", "删除", { remove = false }) {
        if (settings.setTarget(TargetScope(settings.scope.rules.filterIndexed { i, _ -> i != index }), revision)) close()
    }
}

@Composable
internal fun TargetScopePage(app: CapApp, close: () -> Unit, use: () -> Unit) {
    val settings = app.analysisSettings
    val scope = settings.scope
    var edit by remember { mutableStateOf<Int?>(null) }
    val rows = app.viewedRows
    val count = remember(rows, scope) { app.selectRows(rows, RecordFilter(inScope = true), scope = scope).size }
    Page(
        "目标范围", close,
        action = { Link("添加", Active, Glyph.Plus) { edit = -1 } },
        footer = {
            if (app.viewedSession.isNotBlank()) Footer("仅看范围内记录", "返回", close, scope.active.isNotEmpty(), use)
        },
    ) {
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                Metrics("匹配请求" to "$count", "包含规则" to scope.active.count { !it.excluded }.toString(),
                    "排除规则" to scope.active.count { it.excluded }.toString())
                Note(if (settings.temporary) "按原始 HTTP 地址筛选，排除优先。规则仅在本次练习中可用。"
                    else "按原始 HTTP 地址筛选，排除优先。规则在本机跨会话共用，不改变抓包、断点、改写或防护。")
                if (scope.excludeOnly) Note("仅启用了排除规则，将显示其余所有 HTTP 地址。", true)
                DividerLine(false)
            }
            if (scope.rules.isEmpty()) item {
                Empty(Glyph.ListFilter, "尚未添加范围规则", "从站点地图或请求详情添加，也可以在这里填写主机、端口和路径。") {
                    Act("添加范围规则", style = Style.Alt) { edit = -1 }
                }
            }
            itemsIndexed(scope.rules) { index, rule ->
                HLine(Modifier.fillMaxWidth().clickable { edit = index }.gutter().padding(vertical = 12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Label(rule.address, mono = true, color = if (rule.enabled) Ink else Muted, lines = 3)
                        Gap(4)
                        Label(listOfNotNull(if (rule.excluded) "排除" else "包含",
                            if (rule.subdomains) "含子域名" else null, if (rule.exact) "精确路径" else "含下级路径")
                            .joinToString(" · "), color = if (rule.excluded) Danger else Muted, size = 13)
                    }
                    Toggle(rule.enabled, "启用范围规则 ${index + 1}") {
                        settings.setTarget(scope.updated(index, rule.copy(enabled = it)))
                    }
                }
                DividerLine()
            }
        }
    }
    edit?.let { ScopeEditor(app, { edit = null }, index = it) }
}

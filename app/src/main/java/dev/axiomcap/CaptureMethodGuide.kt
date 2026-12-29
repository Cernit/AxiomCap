package dev.axiomcap

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

@Composable
internal fun CaptureMethodGuide(
    selected: Backend, live: Boolean, rootCoverage: RootCoverage?, preview: RootCoverage? = null, back: () -> Unit,
) {
    val coverage = if (selected == Backend.ROOT_PROXY) (if (live) rootCoverage else preview) else null
    Page("抓包方式对比", back) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = maxWidth / LocalDensity.current.fontScale
            val stacked = width < 340.dp
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                item {
                    Section("怎么选", (if (live) "抓包中 · " else "已选 · ") + selected.label)
                    Suggestion(stacked, Backend.VPN, "无需 Root。适合调试 HTTP/3、设置断点和修改请求。")
                    Suggestion(stacked, Backend.ROOT_PROXY, "需要保留现有 VPN，同时设置断点、改包或拦截流量。")
                    Suggestion(stacked, Backend.ECAPTURE, "不便安装证书或遇到证书固定时，可尝试只读查看 HTTPS。")
                    Gap(8)
                }
                stickyHeader {
                    @Composable
                    fun title(method: Backend, label: String = method.label) = Cell(
                        if (width < 240.dp) label.replace(' ', '\n') else label,
                        if (selected == method) Ink else Body,
                        current = selected == method,
                    )
                    ComparisonRow(
                        stacked, "对比项", title(Backend.VPN), title(Backend.ROOT_PROXY, "Root 代理"),
                        title(Backend.ECAPTURE), header = true,
                    )
                }
                item { NetworkSupport(stacked, coverage, live) }
                item { CertificateSupport(stacked) }
                item { ProtocolSupport(stacked, coverage) }
                item { DebugSupport(stacked) }
            }
        }
    }
}

@Composable
private fun Suggestion(stacked: Boolean, method: Backend, advice: String) {
    val modifier = Modifier.fillMaxWidth().gutter().padding(vertical = 7.dp)
    if (stacked) Column(modifier) {
        Label(method.label, bold = true)
        Label(advice, color = Body)
    } else HLine(modifier, 12) {
        Label(method.label, Modifier.weight(1f), 14, bold = true)
        Label(advice, Modifier.weight(2.2f), 14, Body)
    }
}

private data class Cell(val text: String, val color: Color = Color.Unspecified, val current: Boolean = false)

private val supported @Composable get() = Cell("支持", Green)
private val unsupported @Composable get() = Cell("不支持", Muted)
private val reported @Composable get() = Cell("依赖采集器", Gold)
private val readOnly @Composable get() = Cell("只读")
private val needsTrust @Composable get() = Cell("需信任", Gold)
private val passthrough @Composable get() = Cell("加密透传")
private val withModule @Composable get() = Cell("配模块支持", Green)

@Composable
private fun forwarding(enabled: Boolean?, live: Boolean) = when (enabled) {
    null -> Cell("视设备而定", Gold)
    true -> Cell(if (live) "已转发" else "可转发", Green)
    false -> Cell("直连", Muted)
}

@Composable
private fun NetworkSupport(stacked: Boolean, coverage: RootCoverage?, live: Boolean) {
    Section("权限与网络", when {
        coverage == null -> ""
        live -> "Root 列显示本次转发范围"
        else -> "Root 列显示转发能力检测结果"
    })
    ComparisonRow(stacked, "Root 权限", Cell("无需"), Cell("需要"), Cell("采集端需要"))
    ComparisonRow(stacked, "系统 VPN", Cell("占用"), Cell("不占用"), Cell("不占用"))
    ComparisonRow(stacked, "IPv4 TCP", supported, forwarding(coverage?.tcp4?.forwarded, live), reported)
    ComparisonRow(stacked, "IPv6 TCP", supported, forwarding(coverage?.tcp6?.forwarded, live), reported)
    ComparisonRow(stacked, "IPv4 UDP", supported, forwarding(coverage?.udp4?.forwarded, live), unsupported)
    ComparisonRow(stacked, "IPv6 UDP", supported, forwarding(coverage?.udp6?.forwarded, live), unsupported)
    ComparisonRow(stacked, "TCP 字节流和 UDP 数据报", supported, Cell("已转发连接"), unsupported)
    ComparisonRow(stacked, "原始包和 PCAPNG", Cell("指定单应用"), Cell("单应用 · 需 TUN"), unsupported)
    Note("普通抓包可从连接详情查看双向内容。选择独占 UID 的单个应用后，可在「其他设置」另存完整 IP 包。Root 录制原始包需双栈 TCP 和 UDP 都走 TUN。加密流量保留密文。")
    Note("本地 VPN 可能替换现有 VPN。当前网络有可用的 IPv6 地址和默认路由时才启用 IPv6，切换网络后自动更新。")
    Note("选择 Root 代理后会自动检测转发能力，无需等待即可抓包。IPv4 和 IPv6 分开选路。TCP 依次尝试 REDIRECT、TPROXY 和 TUN，UDP 依次尝试 TPROXY 和 TUN。未接管的流量保持直连。受 VPN 保护的连接可能抓不到。")
    Note("旁路不转发流量，只显示 eCapture 上报的 HTTP 消息。自动启停需要 Root 和兼容内核。手动订阅时，AxiomCap 不申请 Root。")
}

@Composable
private fun CertificateSupport(stacked: Boolean) {
    Section("HTTPS 与证书")
    ComparisonRow(stacked, "抓包 CA", needsTrust, needsTrust, Cell("无需"))
    ComparisonRow(stacked, "未装 CA", passthrough, passthrough, reported)
    ComparisonRow(stacked, "证书固定", withModule, withModule, reported)
    Note("本地 VPN 和 Root 代理都需要有效的抓包证书。首页「HTTPS 解析」显示证书就绪后，目标应用还要信任它。解析新连接时还需确认应用归属和范围内的服务器名（SNI）。")
    Note("在 Root + Zygisk 设备上，本地 VPN 和 Root 透明代理配合独立的 Zygisk 证书固定绕过模块可绕过常见应用的证书固定，并完整保留改包、断点、脚本和 HTTP/3；不需要绕过时仅安装系统证书模块即可，或将域名加入 HTTPS 透传。")
    Note("旁路不替换证书，也不解除证书固定，仍可作为无 Zygisk 或不便装 CA 时的只读备选方案。")
}

@Composable
private fun ProtocolSupport(stacked: Boolean, coverage: RootCoverage?) {
    val tcp = when {
        coverage == null -> Cell("需 TCP", Gold)
        coverage.tcp4.forwarded && coverage.tcp6.forwarded -> supported
        else -> Cell(coverage.tcpLabel, if (coverage.tcp) Gold else Muted)
    }
    val udp = when {
        coverage == null -> Cell("需 UDP", Gold)
        coverage.udp4.forwarded && coverage.udp6.forwarded -> supported
        else -> Cell(coverage.udpLabel, if (coverage.udp) Gold else Muted)
    }
    Section("协议解析")
    ComparisonRow(stacked, "HTTP/1.x", supported, tcp, readOnly)
    ComparisonRow(stacked, "HTTP/2", supported, tcp, readOnly)
    ComparisonRow(stacked, "HTTP/3", supported, udp, unsupported)
    ComparisonRow(stacked, "TLS 握手", supported, tcp, unsupported)
    ComparisonRow(stacked, "QUIC 握手", supported, udp, unsupported)
    Note("明文 HTTP/1.x 和 h2c 无需证书。HTTP/3（QUIC v1、v2 的 h3）需要解析 HTTPS 并转发对应 IP 版本的 UDP。Root 代理无法转发时可改用本地 VPN。")
    Note("加密透传时可查看传输字节和可识别的握手信息。其他 QUIC 和 DTLS 不解析正文。")
    ComparisonRow(stacked, "DNS · TCP", supported, tcp, unsupported)
    ComparisonRow(stacked, "DNS · UDP", supported, udp, unsupported)
    val http = when {
        coverage == null -> Cell("需转发", Gold)
        coverage.complete -> supported
        coverage.usable -> Cell("部分可用", Gold)
        else -> Cell("不可用", Muted)
    }
    ComparisonRow(stacked, "DoH", supported, http, reported)
    ComparisonRow(stacked, "gRPC", supported, http, reported)
    ComparisonRow(stacked, "SSE 实时预览", supported, tcp, unsupported)
    val readTCP = if (coverage != null && !(coverage.tcp4.forwarded && coverage.tcp6.forwarded)) tcp else readOnly
    ComparisonRow(stacked, "WebSocket", readOnly, readTCP, unsupported)
    ComparisonRow(stacked, "明文 MQTT", readOnly, readTCP, unsupported)
    Note("代理可查看 HTTP/1.1 升级后的 WebSocket 和 WSS 消息。旁路只接收已还原的 HTTP/1.x 和 HTTP/2，DoH、gRPC、gRPC-Web 和 Connect 的解析取决于收到的头部和正文。")
}

@Composable
private fun DebugSupport(stacked: Boolean) {
    Section("调试与控制")
    ComparisonRow(stacked, "按应用抓包", supported, supported, supported)
    ComparisonRow(stacked, "断点与改包", supported, supported, unsupported)
    ComparisonRow(stacked, "脚本改写", supported, supported, unsupported)
    ComparisonRow(stacked, "本次拦截", supported, supported, unsupported)
    ComparisonRow(stacked, "独立重放", supported, supported, supported)
    Note("三种方式都能多选、排除应用或抓取全部应用。eCapture 自动模式多选或排除时从全局事件中筛选，手动订阅只筛选收到的消息。")
    Note("断点和改写要求可解析的 HTTP 交换，流式或过大的正文可能跳过。")
    Note("通过完整性校验的请求可以编辑副本并独立重放。重放会另发请求，不会修改原连接。")
}

@Composable
private fun ComparisonRow(
    stacked: Boolean, name: String, vpn: Cell, root: Cell, observer: Cell, header: Boolean = false,
) {
    Column(Modifier.fillMaxWidth().background(if (header) Base else Paper)) {
        if (stacked && !header) Label(name, Modifier.gutter().padding(top = 10.dp), bold = true)
        HLine(Modifier.gutter().height(IntrinsicSize.Min), 0) {
            if (!stacked) Label(name, Modifier.weight(1.4f).padding(vertical = 7.dp), 13, if (header) Muted else Ink, bold = header)
            @Composable
            fun entry(method: Backend, cell: Cell) {
                val semantics = Modifier.semantics {
                    if (header) heading() else contentDescription = "$name，${method.label}，${cell.text}"
                }
                Box(
                    Modifier.weight(1f).fillMaxHeight().heightIn(min = if (header) 44.dp else 42.dp).then(semantics),
                    contentAlignment = Alignment.Center,
                ) {
                    Label(
                        cell.text, Modifier.padding(vertical = 7.dp), 13,
                        if (cell.color == Color.Unspecified) Body else cell.color,
                        weight = when {
                            cell.current -> FontWeight.Bold
                            header -> FontWeight.Medium
                            else -> FontWeight.Normal
                        },
                        align = TextAlign.Center,
                    )
                    if (cell.current) Box(
                        Modifier.align(Alignment.BottomCenter).size(24.dp, 3.dp).background(Ink, CircleShape)
                    )
                }
            }
            entry(Backend.VPN, vpn)
            entry(Backend.ROOT_PROXY, root)
            entry(Backend.ECAPTURE, observer)
        }
        DividerLine(!header)
    }
}

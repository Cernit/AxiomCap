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
    Page(uiText(R.string.compare_capture_methods), back) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = maxWidth / LocalDensity.current.fontScale
            val stacked = width < 340.dp
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                item {
                    Section(uiText(R.string.choosing_method), (if (live) uiText(R.string.capturemethodguide_capturing) else uiText(R.string.selected_method_prefix)) + selected.label)
                    Suggestion(stacked, Backend.VPN, uiText(R.string.no_root_needed_suitable_for_http))
                    Suggestion(stacked, Backend.ROOT_PROXY, uiText(R.string.keep_your_current_vpn_while_using))
                    Suggestion(stacked, Backend.ECAPTURE, uiText(R.string.read_only_https_inspection_when_installing))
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
                        stacked, uiText(R.string.feature), title(Backend.VPN), title(Backend.ROOT_PROXY, uiText(R.string.capturemethodguide_root_proxy)),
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

private val supported @Composable get() = Cell(uiText(R.string.supported), Green)
private val unsupported @Composable get() = Cell(uiText(R.string.unsupported), Muted)
private val reported @Composable get() = Cell(uiText(R.string.collector_dependent), Gold)
private val readOnly @Composable get() = Cell(uiText(R.string.read_only))
private val needsTrust @Composable get() = Cell(uiText(R.string.trust_required), Gold)
private val passthrough @Composable get() = Cell(uiText(R.string.encrypted_passthrough))
private val withModule @Composable get() = Cell(uiText(R.string.with_module), Green)

@Composable
private fun forwarding(enabled: Boolean?, live: Boolean) = when (enabled) {
    null -> Cell(uiText(R.string.device_dependent), Gold)
    true -> Cell(if (live) uiText(R.string.forwarded) else uiText(R.string.available), Green)
    false -> Cell(uiText(R.string.direct), Muted)
}

@Composable
private fun NetworkSupport(stacked: Boolean, coverage: RootCoverage?, live: Boolean) {
    Section(uiText(R.string.permissions_and_network), when {
        coverage == null -> ""
        live -> uiText(R.string.root_shows_current_forwarding)
        else -> uiText(R.string.root_shows_detected_capabilities)
    })
    ComparisonRow(stacked, uiText(R.string.root_access), Cell(uiText(R.string.not_required)), Cell(uiText(R.string.required)), Cell(uiText(R.string.collector_needs_it)))
    ComparisonRow(stacked, uiText(R.string.system_vpn), Cell(uiText(R.string.in_use)), Cell(uiText(R.string.free)), Cell(uiText(R.string.free)))
    ComparisonRow(stacked, "IPv4 TCP", supported, forwarding(coverage?.tcp4?.forwarded, live), reported)
    ComparisonRow(stacked, "IPv6 TCP", supported, forwarding(coverage?.tcp6?.forwarded, live), reported)
    ComparisonRow(stacked, "IPv4 UDP", supported, forwarding(coverage?.udp4?.forwarded, live), unsupported)
    ComparisonRow(stacked, "IPv6 UDP", supported, forwarding(coverage?.udp6?.forwarded, live), unsupported)
    ComparisonRow(stacked, uiText(R.string.tcp_streams_and_udp_datagrams), supported, Cell(uiText(R.string.forwarded_connections)), unsupported)
    ComparisonRow(stacked, uiText(R.string.raw_packets_and_pcapng), Cell(uiText(R.string.one_app)), Cell(uiText(R.string.one_app_tun)), unsupported)
    Note(uiText(R.string.view_both_directions_in_connection_details))
    Note(uiText(R.string.local_vpn_may_replace_an_existing))
    Note(uiText(R.string.root_proxy_checks_forwarding_in_the))
    Note(uiText(R.string.passive_mode_only_shows_http_messages))
}

@Composable
private fun CertificateSupport(stacked: Boolean) {
    Section(uiText(R.string.https_and_certificates))
    ComparisonRow(stacked, uiText(R.string.capture_ca), needsTrust, needsTrust, Cell(uiText(R.string.not_required)))
    ComparisonRow(stacked, uiText(R.string.ca_absent), passthrough, passthrough, reported)
    ComparisonRow(stacked, uiText(R.string.certificate_pinning), withModule, withModule, reported)
    Note(uiText(R.string.local_vpn_and_root_proxy_require))
    Note(uiText(R.string.on_rooted_zygisk_devices_the_separate))
    Note(uiText(R.string.passive_mode_leaves_certificates_and_pinning))
}

@Composable
private fun ProtocolSupport(stacked: Boolean, coverage: RootCoverage?) {
    val tcp = when {
        coverage == null -> Cell(uiText(R.string.needs_tcp), Gold)
        coverage.tcp4.forwarded && coverage.tcp6.forwarded -> supported
        else -> Cell(coverage.tcpLabel, if (coverage.tcp) Gold else Muted)
    }
    val udp = when {
        coverage == null -> Cell(uiText(R.string.needs_udp), Gold)
        coverage.udp4.forwarded && coverage.udp6.forwarded -> supported
        else -> Cell(coverage.udpLabel, if (coverage.udp) Gold else Muted)
    }
    Section(uiText(R.string.protocol_support))
    ComparisonRow(stacked, "HTTP/1.x", supported, tcp, readOnly)
    ComparisonRow(stacked, "HTTP/2", supported, tcp, readOnly)
    ComparisonRow(stacked, "HTTP/3", supported, udp, unsupported)
    ComparisonRow(stacked, uiText(R.string.tls_handshake), supported, tcp, unsupported)
    ComparisonRow(stacked, uiText(R.string.quic_handshake), supported, udp, unsupported)
    Note(uiText(R.string.plain_http_x_and_h2c_need))
    Note(uiText(R.string.encrypted_passthrough_shows_byte_counts_and))
    ComparisonRow(stacked, "DNS · TCP", supported, tcp, unsupported)
    ComparisonRow(stacked, "DNS · UDP", supported, udp, unsupported)
    val http = when {
        coverage == null -> Cell(uiText(R.string.needs_forwarding), Gold)
        coverage.complete -> supported
        coverage.usable -> Cell(uiText(R.string.partial), Gold)
        else -> Cell(uiText(R.string.unavailable), Muted)
    }
    ComparisonRow(stacked, "DoH", supported, http, reported)
    ComparisonRow(stacked, "gRPC", supported, http, reported)
    ComparisonRow(stacked, uiText(R.string.live_sse_preview), supported, tcp, unsupported)
    val readTCP = if (coverage != null && !(coverage.tcp4.forwarded && coverage.tcp6.forwarded)) tcp else readOnly
    ComparisonRow(stacked, "WebSocket", readOnly, readTCP, unsupported)
    ComparisonRow(stacked, uiText(R.string.plain_mqtt), readOnly, readTCP, unsupported)
    Note(uiText(R.string.proxies_show_websocket_and_wss_after))
}

@Composable
private fun DebugSupport(stacked: Boolean) {
    Section(uiText(R.string.debugging_and_controls))
    ComparisonRow(stacked, uiText(R.string.capture_by_app), supported, supported, supported)
    ComparisonRow(stacked, uiText(R.string.breakpoints_and_edits), supported, supported, unsupported)
    ComparisonRow(stacked, uiText(R.string.scripted_rewrites), supported, supported, unsupported)
    ComparisonRow(stacked, uiText(R.string.capturemethodguide_replay), supported, supported, supported)
    Note(uiText(R.string.all_methods_support_including_or_excluding))
    Note(uiText(R.string.rewrite_guide_limits))
    Note(uiText(R.string.you_can_edit_and_replay_a))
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

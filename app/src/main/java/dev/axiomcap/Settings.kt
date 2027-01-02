package dev.axiomcap

import android.Manifest
import android.net.InetAddresses
import android.os.Build
import android.util.Patterns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import io.github.suqi8.coui.kmp.basic.LinearProgressIndicator
import io.github.suqi8.coui.kmp.basic.RadioButton
import kotlinx.coroutines.*

// After capture stops, the picker and guide both describe the next capture.
internal val CapApp.methodSetup get() = if (debug) captureSetup else setup

@Composable
internal fun LanAccessSetting(app: CapApp, label: String = uiText(R.string.local_network_access)) {
    if (Build.VERSION.SDK_INT < 37) return
    var allowed by remember { mutableStateOf(app.lanAllowed()) }
    if (!allowed) {
        val permit = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            allowed = it
        }
        InfoRow(label, uiText(R.string.grant_as_needed)) { permit.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }
    }
}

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
    Sheet(uiText(R.string.capture_method), close) {
        if (app.debug) Note(uiText(R.string.this_session_is_using_stop_capture, app.captureSetup.backendLabel))
        Section(uiText(R.string.method)) { Link(uiText(R.string.compare_methods), Active, Glyph.Columns2, compare) }
        GroupCard {
            Mode(
                Backend.VPN.label,
                uiText(R.string.best_compatibility_uses_the_system_vpn),
                on = selected == "vpn",
                enabled = editable,
            ) {
                select("vpn")
            }
            DividerLine()
            Mode(
                Backend.ROOT_PROXY.label,
                uiText(R.string.requires_root_leaves_the_system_vpn),
                on = selected == "tproxy",
                enabled = editable,
            ) {
                select("tproxy")
            }
            DividerLine()
            Mode(
                Backend.ECAPTURE.label,
                uiText(R.string.ecapture_can_display_some_https_data),
                on = selected == Backend.ECAPTURE.id,
                enabled = editable,
            ) { select(Backend.ECAPTURE.id) }
        }
        if (selected == Backend.ECAPTURE.id) {
            val pkg = app.collector
            Section(uiText(R.string.collection_mode), if (setup.managed) uiText(R.string.requires_root) else uiText(R.string.local_websocket))
            if (editable) {
                Box(Modifier.gutter()) {
                    Segments(listOf(uiText(R.string.automatic), uiText(R.string.manual)), if (setup.managed) 0 else 1) {
                        app.configure(setup.copy(autoObserver = it == 0))
                    }
                }
                Gap(8)
            }
            if (setup.managed) {
                Note(uiText(R.string.start_and_stop_ecapture_automatically_single))
                Section("eCapture", "${pkg.version} · ${pkg.arch}")
                if (pkg.installed) {
                    GroupCard {
                        InfoRow(
                            uiText(R.string.ecapture_installed),
                            if (editable) uiText(R.string.remove) else pkg.version,
                            click = if (editable) pkg::remove else null,
                        )
                    }
                } else {
                    val archive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
                        if (it != null) pkg.install(it)
                    }
                    Note(uiText(R.string.download_the_official_package_from_github, pkg.file.name))
                    Act(
                        if (pkg.installing) uiText(R.string.settings_installing_and_verifying) else uiText(R.string.download_and_install_ecapture),
                        Modifier.gutter().fillMaxWidth(),
                        enabled = editable && !pkg.installing,
                    ) { pkg.install() }
                    if (pkg.installing) LinearProgressIndicator(Modifier.gutter().fillMaxWidth())
                    else if (editable) Act(uiText(R.string.import_official_archive), Modifier.gutter().padding(top = 8.dp).fillMaxWidth(), Style.Alt) {
                        archive.launch(arrayOf("*/*"))
                    }
                }
                if (pkg.issue.isNotEmpty()) Note(pkg.issue, true)
                Note(uiText(R.string.use_only_on_trusted_test_devices))
            } else {
                HLine(Modifier.gutter().padding(vertical = 6.dp), 6) {
                    Label("ws://127.0.0.1:", mono = true)
                    if (editable) {
                        Entry(
                            setup.observerPort.takeIf { it != 0 }?.toString().orEmpty(),
                            Modifier.width(96.dp),
                            hint = uiText(R.string.port),
                            description = uiText(R.string.ecapture_subscription_port),
                        ) { value ->
                            if (value.length <= 5 && value.all { it in '0'..'9' })
                                app.configure(setup.copy(observerPort = value.toIntOrNull() ?: 0))
                        }
                    } else Label(setup.observerPort.toString(), mono = true)
                    Label("/", mono = true)
                }
                if (setup.observerPort !in 1..65535) Note(uiText(R.string.enter_a_port_between_and), true)
                Note(uiText(R.string.start_local_ecapture_with_ecapture_v2))
                Note(uiText(R.string.local_subscriptions_have_no_authentication_use), true)
            }
        }
        if (selected == "vpn" && !app.running && remember(app.running) { app.hasVpn })
            Note(uiText(R.string.another_vpn_is_active_and_may), true)
        if (selected == "tproxy") {
            if (remember(app.running) { app.hasVpn })
                Note(uiText(R.string.another_vpn_is_active_root_proxy))
            if (app.debug) {
                Section(uiText(R.string.current_forwarding_scope))
                app.rootCoverage?.let { RootPaths(app, it) }
            } else {
                val check = app.rootCheck
                Section(uiText(R.string.root_forwarding_check)) {
                    if (editable && setup.apps.ready && check != null && !check.checking)
                        Link(uiText(R.string.check_again), Active) { app.checkRoot() }
                }
                if (setup.apps.ready) RootCheckDetails(app, check)
                else Note(uiText(R.string.the_check_runs_automatically_after_a))
            }
        }
        GroupCard(Modifier.padding(top = 12.dp)) {
            LanAccessSetting(app)
            HLine(
                Modifier.fillMaxWidth().clickable { showInfo = !showInfo }.gutter().heightIn(min = 56.dp)
            ) {
                Label(uiText(R.string.device_info), Modifier.weight(1f), 16, Ink)
                DisclosureChevron(showInfo)
            }
            if (showInfo) {
                DividerLine()
                InfoRow(uiText(R.string.device), Build.MODEL)
                DividerLine()
                InfoRow(uiText(R.string.system), "Android " + Build.VERSION.RELEASE)
                DividerLine()
                InfoRow(
                    uiText(R.string.available_methods),
                    uiText(R.string.local_vpn_root_proxy_permission_required),
                )
                Note(uiText(R.string.only_capture_apps_you_are_authorized))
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
            .padding(vertical = 12.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Label(
                title,
                size = 16,
                color = if (on) Active else Ink,
                bold = on,
            )
            Gap(3)
            Label(description, size = 13, color = Muted)
        }
        RadioButton(on, onClick = null, enabled = enabled)
    }
}

@Composable
internal fun DisclosureChevron(expanded: Boolean, color: Color = Muted, size: Int = 18) {
    val rotation = animateFloatAsState(if (expanded) 180f else 0f, tween(200), label = "disclosure")
    Box(Modifier.graphicsLayer { rotationZ = rotation.value }) {
        IconLine(Glyph.ChevronDown, color, size)
    }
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
fun RowScope.AppIdentity(id: String, name: String = appName(id), scope: String = uiText(R.string.excludes_axiomcap_itself)) {
    AppIcon(id)
    Column(Modifier.weight(1f)) {
        Label(name, size = 16, bold = true, lines = 1)
        Gap(4)
        Label(id.ifEmpty { scope }, size = 13, color = Muted, lines = 2)
    }
}

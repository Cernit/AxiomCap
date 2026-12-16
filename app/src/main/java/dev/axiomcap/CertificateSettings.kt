package dev.axiomcap

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.*

@Composable
internal fun CertificateSettings(
    app: CapApp,
    https: Boolean,
    hasTarget: Boolean,
    toggle: (Boolean) -> Unit,
) {
    var refresh by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Result<String>?>(null) }
    fun recheck() {
        result = null
        refresh++
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { recheck() }

    fun export(uri: Uri?, module: Boolean) {
        if (uri == null) return
        saving = true
        app.work {
            try {
                withContext(Dispatchers.IO) {
                    val ca = checkNotNull(DebugCa.load(generate = true))
                    val bytes = if (module) ca.module(app) else ca.pem()
                    checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "无法写入文件" }
                        .use { it.write(bytes) }
                }
                result = Result.success(if (module) "已导出 ZIP，安装并重启后请重新检测。" else "已导出公开证书。")
            } catch (ex: Exception) {
                result = Result.failure(ex)
            } finally {
                saving = false
                refresh++
            }
        }
    }
    val crt =
        rememberLauncherForActivityResult(CreateDocument("application/x-x509-ca-cert")) {
            export(it, false)
        }
    val zip =
        rememberLauncherForActivityResult(CreateDocument("application/zip")) { export(it, true) }

    Section("调试所选应用的 HTTPS") {
        Toggle(https, "开启 HTTPS 调试", hasTarget, toggle)
    }
    if (!hasTarget) Note("请先指定一个应用。选择全部应用时，HTTPS 保持透传。", true)
    else Note("开启后将尝试解析所选应用的 HTTPS 请求。仅用于已获授权的测试。")
    DividerLine()
    // Reserve space for the fingerprint while the sheet measures its expanded position.
    Column(Modifier.heightIn(min = 124.dp)) { CertificateStatus(refresh, ::recheck) }
    result?.let {
        if (it.isFailure) Note("导出失败 · ${it.exceptionOrNull()?.message.orEmpty()}", true)
        else Note(it.getOrThrow())
    }
    Act("导出 Magisk / KernelSU 模块", Modifier.gutter().fillMaxWidth(), Style.Alt, !saving) {
        zip.launch("axiomcap-ca.zip")
    }
    Note("在 Root 管理器中安装 ZIP 并重启。其他应用也可能信任此系统 CA。测试后请移除模块并重启。", true)
    Act("导出调试证书", Modifier.gutter().fillMaxWidth(), Style.Alt, !saving) {
        crt.launch("axiomcap-ca.crt")
    }
    Note("也可让测试构建单独信任 .crt。检测仅反映本应用可见的证书库，目标应用可能另有信任配置或证书固定。")
    Gap(6)
}

@Composable
private fun CertificateStatus(refresh: Int, recheck: () -> Unit) {
    var ca by remember { mutableStateOf<DebugCa?>(null) }
    var status by remember { mutableStateOf("检测中…") }
    var location by remember { mutableStateOf<CaLocation?>(null) }
    LaunchedEffect(refresh) {
        status = "检测中…"
        try {
            val (local, found) =
                withContext(Dispatchers.IO) {
                    val local = DebugCa.load()
                    local to local?.deviceLocation()
                }
            ca = local
            location = found
            status = found?.title ?: "尚未生成，首次导出时创建"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ca = null
            location = null
            status = e.message ?: "无法读取本地证书"
        }
    }
    HLine(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp)) {
        Label(status, Modifier.weight(1f), size = 15, bold = true)
        Link("重新检测", click = recheck)
    }
    if (ca == null) {
        Note("调试 CA 有效期 30 天。更换测试应用后无需重装。模块和 .crt 均只包含公开证书。")
    }
    ca?.let {
        val now = System.currentTimeMillis()
        val expiry = it.certificate.notAfter.time
        val expired = expiry <= now
        val future = it.certificate.notBefore.time > now
        val date = stamp(expiry, "yyyy-MM-dd HH:mm")
        val advice =
            when {
                future -> "证书尚未生效，请检查系统时间。"
                expired -> "已于 $date 过期，请重新导出并安装。"
                location == CaLocation.USER -> "仅用户证书，目标应用可能不信任。有效期至 $date"
                location == CaLocation.DIFFERENT -> "请更新已安装的证书。当前证书有效期至 $date"
                else -> "有效期至 $date"
            }
        Label(advice, Modifier.gutter(), 13, color = if (expired || future) Danger else Muted)
        Gap(5)
        HLine(Modifier.gutter()) {
            Label("SHA-256", size = 12, color = Muted)
            SelectionContainer {
                Label(
                    it.fingerprint.chunked(32).joinToString("\n"),
                    size = 12,
                    color = Body,
                    mono = true,
                )
            }
        }
        Gap(14)
    }
}

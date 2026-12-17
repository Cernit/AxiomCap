package dev.axiomcap

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal fun CapApp.httpsHint(): String {
    val https = setup.https
    return when {
        certificate == null -> "正在检测抓包证书…"
        debug && captureSetup.https != https -> "证书状态已变化，重新开始抓包后生效。"
        httpsPolicy.bypass -> "当前设置为全部透传。只展示连接信息。"
        https -> "证书已就绪。仅在目标应用信任且协议与范围匹配时，才能解析新连接。"
        else -> "HTTPS 加密透传，只显示连接信息。安装有效证书后，下次抓包时自动解析。"
    }
}

@Composable
internal fun CertificateSheet(app: CapApp, close: () -> Unit) {
    Sheet("HTTPS 抓包", close) { CertificateSettings(app) }
}

@Composable
private fun CertificateSettings(app: CapApp) {
    var saving by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Result<String>?>(null) }
    fun recheck() {
        if (checking) return
        checking = true
        app.work {
            try {
                app.refreshCertificate()
            } finally {
                checking = false
            }
        }
    }
    LaunchedEffect(Unit) { recheck() }

    fun export(uri: Uri?, module: Boolean) {
        if (uri == null) return
        saving = true
        app.work {
            try {
                withContext(Dispatchers.IO) {
                    DebugCa.export { ca ->
                        val bytes = if (module) ca.module(app) else ca.pem()
                        checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "无法写入文件" }
                            .use { it.write(bytes) }
                    }
                }
                result = Result.success(if (module) "已导出模块。" else "已导出公开证书。")
            } catch (ex: Exception) {
                result = Result.failure(ex)
            } finally {
                saving = false
                recheck()
            }
        }
    }
    val crt =
        rememberLauncherForActivityResult(CreateDocument("application/x-x509-ca-cert")) {
            export(it, false)
        }
    val zip =
        rememberLauncherForActivityResult(CreateDocument("application/zip")) { export(it, true) }

    Note(app.httpsHint())
    HttpsScopeEditor(app)
    DividerLine()
    Column(Modifier.heightIn(min = 124.dp)) {
        CertificateDetails(app.certificate, checking, ::recheck)
    }
    result?.let {
        if (it.isFailure) Note("导出失败 · ${it.exceptionOrNull()?.message.orEmpty()}", true)
        else Note(it.getOrThrow())
    }
    Act("导出抓包证书", Modifier.gutter().fillMaxWidth(), Style.Alt, !saving) {
        crt.launch("axiomcap-ca.crt")
    }
    Note("在系统设置中将 .crt 安装为 CA 证书。部分应用不信任用户证书，或使用了证书固定，可能无法建立连接。")
    Act("导出 Magisk / KernelSU 模块", Modifier.gutter().fillMaxWidth(), Style.Alt, !saving) {
        zip.launch("axiomcap-ca.zip")
    }
    Note("安装模块后，重启设备即可。")
    Gap(6)
}

@Composable
private fun CertificateDetails(state: CertificateStatus?, checking: Boolean, recheck: () -> Unit) {
    val ca = state?.ca
    val location = state?.location
    val status = when {
        checking || state == null -> "检测中…"
        location == CaLocation.ABSENT -> "未安装抓包证书"
        else -> state.location.title
    }
    HLine(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp)) {
        Label(status, Modifier.weight(1f), size = 15, bold = true)
        Link("重新检测", click = recheck)
    }
    if (ca == null) {
        Note("首次导出时生成证书，有效期 99 年。导出的文件不含私钥。")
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
        if (it.legacyLifetime && !expired && !future) Note("重新导出并安装，即可换用有效期为 99 年的证书。")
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

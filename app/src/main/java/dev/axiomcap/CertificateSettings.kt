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
    val current = setup
    return when {
        current.target.isBlank() && certificate?.usable() == true ->
            "全部应用模式下，HTTPS 加密透传。选择单个应用即可抓取支持的 HTTPS 内容。"
        current.target.isBlank() -> "全部应用模式下，HTTPS 加密透传。抓取内容需指定一个应用并安装证书。"
        certificate == null -> "正在检测抓包证书…"
        debug && captureSetup.https != current.https -> "证书状态已变化，重新开始抓包后生效。"
        current.https -> "抓包时自动解析所选应用支持的 HTTPS 请求和响应。"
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
                    val ca = checkNotNull(DebugCa.load(generate = true))
                    val bytes = if (module) ca.module(app) else ca.pem()
                    checkNotNull(app.contentResolver.openOutputStream(uri, "wt")) { "无法写入文件" }
                        .use { it.write(bytes) }
                }
                result = Result.success(if (module) "已导出 ZIP，安装并重启后生效。" else "已导出公开证书。")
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
    Note("在 Root 管理器中安装 ZIP 并重启。其他应用也可能信任此系统 CA。测试后请移除模块并重启。", true)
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
        Note("首次导出时生成证书，有效期 30 天。更换应用无需重装。导出的文件不含私钥。")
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

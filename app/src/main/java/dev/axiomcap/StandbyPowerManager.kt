package dev.axiomcap

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.*
import androidx.core.content.edit
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*

// Bind both local operations to the installed variant at build time.
// No caller-supplied package name, user input or remote request reaches su.
internal fun batteryCommand(enable: Boolean) =
    if (enable) "/system/bin/cmd deviceidle whitelist +${BuildConfig.APPLICATION_ID}"
    else "/system/bin/cmd deviceidle whitelist -${BuildConfig.APPLICATION_ID}"

private fun changeBatterySetting(enable: Boolean) {
    val child = RootProxy.spawnSu("-c", batteryCommand(enable))
    try {
        child.outputStream.close()
        check(child.waitFor(15, TimeUnit.SECONDS)) { "Root 授权超时，请检查系统电池设置。" }
        check(child.exitValue() == 0) { "Root 未授权或系统不支持，请在系统电池设置中调整。" }
    } finally {
        if (child.isAlive) child.destroyForcibly()
        child.inputStream.close()
        child.errorStream.close()
    }
}

internal data class StandbyPowerState(
    val exempt: Boolean,
    val managed: Boolean,
    val restricted: Boolean,
    val lowPower: String,
    val lastExit: String,
)

// A system battery preference outlives a remote session. Only an explicit
// change on the phone may write it. A pre-existing exemption stays user-owned.
internal class StandbyPowerManager(
    private val app: CapApp,
    private val change: (Boolean) -> Unit = ::changeBatterySetting,
) {
    private val power = app.getSystemService(PowerManager::class.java)
    private val activity = app.getSystemService(ActivityManager::class.java)
    private val prefs = app.getSharedPreferences("remote", Application.MODE_PRIVATE)
    var state by mutableStateOf<StandbyPowerState?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var issue by mutableStateOf("")
        private set

    private fun exempt() = power.isIgnoringBatteryOptimizations(app.packageName)
    private fun managed() = prefs.getBoolean("managedExemption", false)

    private fun read(): StandbyPowerState {
        val allowed = exempt()
        if (!allowed && managed()) prefs.edit { remove("managedExemption") }
        val lowPower = when {
            Build.VERSION.SDK_INT < 33 -> "系统无此限制"
            !power.isLowPowerStandbyEnabled -> "未开启"
            Build.VERSION.SDK_INT >= 34 && power.isExemptFromLowPowerStandby -> "已豁免"
            else -> "已开启，熄屏可能断网"
        }
        val exit = if (Build.VERSION.SDK_INT < 30) null else runCatching {
            activity.getHistoricalProcessExitReasons(app.packageName, 0, 5)
                .firstOrNull { it.processName == app.packageName }?.let {
                    val reason = when (it.reason) {
                        ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足"
                        ApplicationExitInfo.REASON_USER_REQUESTED -> "用户操作"
                        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> "崩溃"
                        ApplicationExitInfo.REASON_ANR -> "无响应"
                        else -> "系统代码 ${it.reason}"
                    }
                    "${stamp(it.timestamp, "MM-dd HH:mm")} · $reason"
                }
        }.getOrNull()
        return StandbyPowerState(allowed, allowed && managed(), activity.isBackgroundRestricted,
            lowPower, exit.orEmpty())
    }

    fun refresh() = update(null)
    fun configure(enable: Boolean) = update(enable)

    private fun update(enable: Boolean?) {
        if (busy) return
        busy = true
        issue = ""
        app.tasks.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (enable != null && exempt() != enable) {
                        check(enable || managed()) { "已有系统豁免请在电池设置中管理。" }
                        change(enable)
                        check(exempt() == enable) { "系统未确认修改，请检查电池设置。" }
                        // The KTX edit helper discards the result of commit().
                        @Suppress("UseKtx")
                        val saved = prefs.edit().putBoolean("managedExemption", enable).commit()
                        check(saved) {
                            "无法保存修改记录，请在系统电池设置中核对。"
                        }
                    }
                }
            } catch (e: Exception) {
                issue = if (e is IllegalStateException) e.message.orEmpty() else "未能使用 Root，请检查授权。"
            } finally {
                state = withContext(Dispatchers.IO) { runCatching { read() }.getOrNull() }
                if (state == null) issue = "无法读取省电状态，请在系统设置中核对。"
                busy = false
            }
        }
    }
}

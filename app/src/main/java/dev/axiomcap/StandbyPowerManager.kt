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
        check(child.waitFor(15, TimeUnit.SECONDS)) { uiText(R.string.root_authorization_timed_out_check_battery) }
        check(child.exitValue() == 0) { uiText(R.string.root_denied_or_unsupported_adjust_system) }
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
            Build.VERSION.SDK_INT < 33 -> uiText(R.string.no_system_restriction)
            !power.isLowPowerStandbyEnabled -> uiText(R.string.disabled)
            Build.VERSION.SDK_INT >= 34 && power.isExemptFromLowPowerStandby -> uiText(R.string.exempt)
            else -> uiText(R.string.on_screen_off_may_disconnect_the)
        }
        val exit = if (Build.VERSION.SDK_INT < 30) null else runCatching {
            activity.getHistoricalProcessExitReasons(app.packageName, 0, 5)
                .firstOrNull { it.processName == app.packageName }?.let {
                    val reason = when (it.reason) {
                        ApplicationExitInfo.REASON_LOW_MEMORY -> uiText(R.string.low_memory)
                        ApplicationExitInfo.REASON_USER_REQUESTED -> uiText(R.string.user_action)
                        ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE -> uiText(R.string.crash)
                        ApplicationExitInfo.REASON_ANR -> uiText(R.string.no_response)
                        else -> uiText(R.string.system_code, it.reason)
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
                        check(enable || managed()) { uiText(R.string.manage_the_existing_exemption_in_battery) }
                        change(enable)
                        check(exempt() == enable) { uiText(R.string.change_unconfirmed_check_battery_settings) }
                        // The KTX edit helper discards the result of commit().
                        @Suppress("UseKtx")
                        val saved = prefs.edit().putBoolean("managedExemption", enable).commit()
                        check(saved) {
                            uiText(R.string.couldnt_save_change_log_check_system)
                        }
                    }
                }
            } catch (e: Exception) {
                issue = if (e is IllegalStateException) e.message.orEmpty() else uiText(R.string.root_unavailable_check_permission)
            } finally {
                state = withContext(Dispatchers.IO) { runCatching { read() }.getOrNull() }
                if (state == null) issue = uiText(R.string.cant_read_power_status_check_system)
                busy = false
            }
        }
    }
}

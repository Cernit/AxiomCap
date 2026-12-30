package dev.axiomcap

import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StandbyPowerTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp

    // This is a host setting. Do not require a background Activity launch.
    private fun set(manager: StandbyPowerManager, on: Boolean?) = runBlocking(Dispatchers.Main) {
        if (on == null) manager.refresh() else manager.configure(on)
        withTimeout(5000) { while (manager.busy) delay(25) }
    }

    @Test fun failedRootNeverClaimsAnExemption() {
        assumeTrue(!app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName))
        val denied = StandbyPowerManager(app) { error("未授权") }
        set(denied, true)
        assertEquals("未授权", denied.issue)
        assertFalse(denied.state!!.managed)
        val ignored = StandbyPowerManager(app) {}
        set(ignored, true)
        assertTrue(ignored.issue.isNotEmpty())
        assertFalse(ignored.state!!.exempt)
    }

    // Use the test shell, never su. Only a disposable emulator or a
    // separately opted-in, isolated test APK may change its exemption.
    @Test fun isolatedBatteryExemptionRoundTrip() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("standbyPower") == "isolated")
        val system = app.getSystemService(PowerManager::class.java)
        val name = app.packageName
        assumeTrue(Build.HARDWARE in setOf("ranchu", "goldfish") ||
            (name == "dev.axiomcap.devicetest" && args.getString("isolatedDevice") == "true"))
        assumeTrue(!system.isIgnoringBatteryOptimizations(name))
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(on: Boolean) {
            val command = batteryCommand(on)
            assertEquals("/system/bin/cmd deviceidle whitelist ${if (on) "+" else "-"}$name", command)
            val fd = automation.executeShellCommand(command)
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
        }
        val manager = StandbyPowerManager(app, ::shell)
        try {
            set(manager, true)
            assertTrue(manager.issue, manager.state!!.managed)
            assertTrue(system.isIgnoringBatteryOptimizations(name))
            set(manager, false)
            assertFalse(manager.state!!.exempt)
            assertFalse(system.isIgnoringBatteryOptimizations(name))

            shell(true)
            set(manager, true)
            assertTrue(manager.state!!.exempt)
            assertFalse(manager.state!!.managed)
            set(manager, false)
            assertTrue(manager.issue.isNotEmpty())
            assertTrue(system.isIgnoringBatteryOptimizations(name))
        } finally {
            shell(false)
            set(manager, null)
            assertFalse(system.isIgnoringBatteryOptimizations(name))
        }
    }
}

package dev.axiomcap

import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StandbyPowerTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as CapApp

    private fun set(manager: StandbyPowerManager, on: Boolean) {
        ui.runOnIdle { manager.configure(on) }
        ui.waitUntil(5000) { !manager.busy }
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

    // Explicit opt-in on a disposable emulator. Exercise the exact deviceidle
    // operations via the test shell, without requesting root on a user's phone.
    @Test fun isolatedBatteryExemptionRoundTrip() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("standbyPower") == "isolated")
        val system = app.getSystemService(PowerManager::class.java)
        val name = app.packageName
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
            ui.runOnIdle { manager.refresh() }
            ui.waitUntil(5000) { !manager.busy }
            assertFalse(system.isIgnoringBatteryOptimizations(name))
        }
    }
}

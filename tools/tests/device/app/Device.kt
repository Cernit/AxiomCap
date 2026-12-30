package dev.axiomcap

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.io.File
import kotlinx.coroutines.*

internal fun shell(command: String) {
    val fd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
    ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
}

// The test device restricts launching the workspace from a background app.
internal suspend fun workspace(app: CapApp): MainActivity {
    check(app.packageName == "dev.axiomcap.devicetest")
    shell("am start -W -n ${app.packageName}/dev.axiomcap.MainActivity")
    return withTimeout(10000) {
        var activity: MainActivity? = null
        while (activity == null) {
            activity = withContext(Dispatchers.Main) {
                ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().singleOrNull()
            }
            if (activity == null) delay(100)
        }
        activity
    }
}

internal fun File.publish(name: String, data: Json) {
    val tmp = File(this, "tmp")
    tmp.writeText(data.toString())
    check(tmp.renameTo(File(this, name)))
}

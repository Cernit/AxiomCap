package dev.axiomcap

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test

// The PC owns the token. Only the code and the public connection parameters
// cross the isolated app's ADB mailbox. Never approve a request in this test.
class LanRejectionTest {
    @get:Rule val ui = createEmptyComposeRule()

    private fun click(label: String) {
        val node = hasText(label)
        ui.waitUntil(10_000) { ui.onAllNodes(node).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(node).apply { if (!isDisplayed()) performScrollTo() }.performClick()
    }

    @Test fun rejectWeb() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp
        val run = InstrumentationRegistry.getArguments().getString("run").orEmpty()
        check(app.packageName == "dev.axiomcap.phase7" && run.matches(Regex("[0-9a-f]{12}")))
        val directory = File(app.cacheDir, run)
        check(directory.mkdir())
        val remote = app.remote
        check(remote.state.port == 0 && !app.running && !app.hasVpn)
        val activity = runBlocking { workspace(app) }
        try {
            ui.runOnIdle {
                app.tab = WorkspaceTab.TOOLS
                app.toolsTab = ToolsTab.BOX
            }
            click("远程连接")
            click("局域网 HTTPS")
            click("开启局域网 30 分钟")
            ui.waitUntil(10_000) { !remote.busy && remote.state.lan.isNotEmpty() }
            val first = remote.state
            directory.publish("ready", json("port" to first.port, "lan" to first.lan, "pin" to first.pin))
            val request = File(directory, "request")
            ui.waitUntil(30_000) { request.exists() }
            val command = request.readText().trim()
            check(command.matches(Regex("reject [0-9]{6}")))
            val code = command.substringAfter(' ')
            ui.waitUntil(8000) {
                remote.state.peers.any { it.pending && it.client == "web" && it.code == code }
            }
            ui.onNode(hasText("核对 $code")).assertExists()
            click("拒绝电脑网页请求")
            ui.waitUntil(8000) { !remote.busy && remote.state.peers.none { it.client == "web" } }
            check(remote.state.window == first.window)
            directory.publish("ack", json("command" to command))
            // Keep this window open until the first desktop response arrives.
            ui.waitUntil(20_000) { request.readText().trim() == "stop" }
            check(remote.state.window == first.window)
        } finally {
            ui.runOnIdle { remote.stop() }
            ui.waitUntil(8000) { remote.state.port == 0 && !remote.standby.active }
            ui.runOnIdle { activity.finish() }
        }
    }
}

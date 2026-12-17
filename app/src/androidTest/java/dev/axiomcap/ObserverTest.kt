package dev.axiomcap

import android.content.Intent
import android.os.Build
import android.util.Base64
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ObserverTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    // Golden binary messages serialized with upstream v2.12.0 LogEntry.
    // Heartbeat, GET /observed?page=1, then 200 "pong" 54 ms later.
    private fun publish(server: ServerSocket, disconnected: CountDownLatch) {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val frames = assets.open("ecapture-v2.frames").bufferedReader().use { it.readLines() }
        thread(isDaemon = true) {
            val socket = runCatching { server.accept() }.getOrNull() ?: return@thread
            socket.use {
                it.soTimeout = 20000
                val input = it.getInputStream().bufferedReader()
                val key = generateSequence { input.readLine() }.takeWhile { line -> line.isNotEmpty() }
                    .first { line -> line.startsWith("Sec-WebSocket-Key:", true) }
                    .substringAfter(":").trim()
                while (!input.readLine().isNullOrEmpty()) Unit
                val digest = MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                val output = DataOutputStream(it.getOutputStream())
                output.writeBytes("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n")
                output.writeBytes("Sec-WebSocket-Accept: " + Base64.encodeToString(digest, Base64.NO_WRAP) + "\r\n")
                output.writeBytes("Sec-WebSocket-Protocol: ecapture.v2\r\n\r\n")
                for (frame in frames) {
                    val bytes = Base64.decode(frame, Base64.DEFAULT)
                    output.writeByte(0x82)
                    if (bytes.size < 126) output.writeByte(bytes.size)
                    else {
                        output.writeByte(126)
                        output.writeShort(bytes.size)
                    }
                    output.write(bytes)
                }
                output.flush()
                if (input.read() == -1) disconnected.countDown()
            }
        }
    }

    @Test
    fun managedModeSupportsAllAppsAndKeepsManualPort() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        try {
            ui.runOnIdle {
                app.stop()
                app.session = ""
                app.tab = 0
                app.selected = ""
                app.configure(Setup("ecapture", observerPort = 23456, autoObserver = true))
                assertTrue(app.config("debug").optBoolean("AutoObserver"))
                assertEquals("", app.config("debug").str("Target"))
                assertFalse(app.config("guard").optBoolean("AutoObserver"))
            }
            ui.onNodeWithText("全部应用").assertExists()
            ui.onNodeWithText("选择抓包范围").assertDoesNotExist()
            if (app.collector.installed) ui.onNodeWithText("开始抓包").assertIsEnabled()
            else ui.onNodeWithText("开始抓包").assertIsNotEnabled()
            ui.onNodeWithText("抓包方式").performClick()
            if (!app.collector.installed) {
                ui.onNodeWithText("下载并安装 eCapture").assertIsEnabled()
                ui.onNodeWithText("导入官方压缩包").assertExists()
            }
            ui.onNodeWithContentDescription("eCapture 订阅端口").assertDoesNotExist()
            ui.onNodeWithText("手动订阅").performClick()
            ui.onNodeWithContentDescription("eCapture 订阅端口").assertTextContains("23456")
            ui.onNodeWithText("自动启停").performClick()
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.runOnIdle {
                assertTrue(app.setup.managed)
                assertEquals(23456, app.setup.observerPort)
                assertFalse(app.hasRootSession())
            }
        } finally {
            ui.runOnIdle { app.configure(original) }
        }
    }

    @Test
    fun observerPickerSupportsAnyAppAndAllAppsWithoutManualSubscription() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        val previousSession = app.session
        val managed = Setup("ecapture", observerPort = 23456, autoObserver = true)
        val ordinary =
            app.packageManager.queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0,
            ).map { it.activityInfo.packageName }
                .first { it != app.packageName }
        try {
            ui.runOnIdle {
                app.stop()
                app.session = ""
                app.selected = ""
                app.tab = 0
                app.configure(managed)
            }
            ui.onNode(hasText("全部应用") and hasClickAction()).performClick()
            ui.onNode(hasText("全部应用") and isSelectable()).assertIsSelected()
            ui.onNodeWithText("改用手动订阅").assertDoesNotExist()
            ui.onNodeWithText("确认选择").assertIsEnabled()
            ui.onNodeWithText("取消").performClick()
            ui.runOnIdle { assertEquals(managed, app.setup) }

            ui.onNode(hasText("全部应用") and hasClickAction()).performClick()
            val search = ui.onNodeWithContentDescription("搜索应用名称、包名或 UID")
            search.performTextReplacement("no.such.app.on.this.device.123456789")
            ui.waitUntil(5000) {
                ui.onAllNodesWithText("没有匹配的应用", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            search.performTextReplacement(ordinary)
            ui.onNode(hasText(ordinary) and isSelectable()).assertIsDisplayed().performClick()
            ui.runOnIdle { assertEquals(managed, app.setup) }
            ui.onNodeWithText("改用手动订阅").assertDoesNotExist()
            ui.onNodeWithText("连接信息").assertDoesNotExist()
            ui.onNodeWithText("确认选择").assertIsDisplayed().performClick()
            ui.runOnIdle {
                assertEquals(managed.copy(target = ordinary), app.setup)
                assertEquals(ordinary, app.config("debug").str("Target"))
                assertTrue(app.config("debug").optBoolean("AutoObserver"))
                assertFalse(app.hasRootSession())
            }
            ui.onNodeWithText("Root 连接观察").assertDoesNotExist()
            ui.onNodeWithText("eBPF 旁路").assertExists()
            ui.onNodeWithText("eCapture 订阅").assertDoesNotExist()
            ui.onNode(hasText(ordinary) and hasClickAction()).performClick()
            ui.onNode(hasText("全部应用") and isSelectable()).performClick()
            ui.onNodeWithText("改用手动订阅").assertDoesNotExist()
            ui.onNodeWithText("确认选择").performClick()
            ui.runOnIdle {
                assertEquals(managed, app.setup)
                assertTrue(app.config("debug").optBoolean("AutoObserver"))
                assertEquals("", app.config("debug").str("Target"))
                assertFalse(app.running)
            }
            ui.onNodeWithText("全部应用").assertExists()
            ui.onNodeWithText("127.0.0.1:23456").assertDoesNotExist()
        } finally {
            ui.runOnIdle {
                app.session = previousSession
                app.configure(original)
            }
        }
    }

    @Test
    fun managedProcessClosesOnFailedStartAndOnStop() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        // Only a pipe and status markers. No su, network or installed probe.
        fun child(status: String) = ProcessBuilder("/system/bin/sh", "-c", "echo $status; read -r stop; exit 0").start()
        val failed = child("EXIT")
        assertTrue(runCatching { ManagedObserver.awaitReady(failed) }.isFailure)
        assertFalse(failed.isAlive)
        val owned = child("READY")
        val external = child("READY")
        try {
            val collector = ManagedObserver.awaitReady(owned)
            ui.runOnIdle {
                app.stop()
                app.configure(Setup("ecapture", autoObserver = true))
                app.attachBackend(collector, "ecapture", "dev.sample")
                app.activated("debug", "managed_fixture")
                assertTrue(app.hasRootSession())
                app.stopCapture()
            }
            ui.waitUntil(6000) { !app.busy && !app.running }
            assertFalse(owned.isAlive)
            assertTrue(external.isAlive)
            assertFalse(app.hasRootSession())
        } finally {
            owned.outputStream.close()
            external.outputStream.close()
            ui.runOnIdle {
                app.stop()
                app.session = ""
                app.configure(original)
            }
        }
    }

    @Test
    fun unavailableSubscriptionDoesNotStartVpnOrReplaceSession() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        val session = app.session
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        try {
            ui.runOnIdle {
                app.stop()
                app.session = "previous_capture"
                app.configure(Setup("ecapture", observerPort = port, autoObserver = false))
                assertFalse(app.targetBackend("guard").controlsTraffic)
                assertEquals("ecapture", app.config("guard").str("Backend"))
                app.start("debug")
            }
            ui.waitUntil(8000) { !app.busy }
            ui.runOnIdle {
                assertFalse(app.running)
                assertEquals("previous_capture", app.session)
                assertFalse(Bridge.invoke("health").optBoolean("Healthy"))
                app.configure(app.setup.copy(backend = "vpn"))
                assertEquals(port, app.setup.observerPort)
                assertTrue(app.targetBackend("debug").requiresVpn)
            }
        } finally {
            ui.runOnIdle {
                app.stop()
                app.session = session
                app.configure(original)
            }
        }
    }

    @Test
    fun readOnlySubscriptionAndStop() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        val disconnected = CountDownLatch(1)
        var session = ""
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            try {
                publish(server, disconnected)
                ui.runOnIdle {
                    app.stop()
                    app.session = ""
                    app.tab = 0
                    app.selected = ""
                    app.filterSession = ""
                    app.configure(Setup(observerPort = server.localPort, autoObserver = false))
                }
                ui.onNodeWithText("抓包方式").performClick()
                ui.onNode(hasText("eBPF 旁路") and isSelectable()).performClick()
                ui.onNodeWithContentDescription("eCapture 订阅端口").assertTextContains(server.localPort.toString())
                ui.onNodeWithContentDescription("关闭").performClick()
                ui.onNodeWithText("eCapture 订阅").assertExists()
                ui.onNodeWithText("HTTPS").assertDoesNotExist()
                ui.runOnIdle {
                    val cfg = app.config("debug")
                    assertEquals("ecapture", cfg.str("Backend"))
                    assertFalse(cfg.optBoolean("HTTPS"))
                    assertEquals(0, cfg.getJSONArray("Rules").length())
                    assertFalse(app.targetBackend("debug").requiresVpn)
                    // Do not require a system notification prompt on newer emulators.
                    if (Build.VERSION.SDK_INT >= 33) app.start("debug")
                }
                if (Build.VERSION.SDK_INT < 33) ui.onNodeWithText("开始抓包").performClick()
                ui.waitUntil(10000) { app.debug && app.viewedRows.any { it.optInt("Code") == 200 } }
                session = app.session
                val row = app.viewedRows.single()
                assertEquals(54L, row.optLong("Duration"))
                assertEquals("dev.sample", row.str("App"))
                assertTrue(row.optBoolean("ReadOnly"))
                assertTrue(row.optBoolean("CanReplay"))
                assertFalse(row.ticket())
                ui.onNodeWithText("/observed?page=1").performClick()
                ui.waitUntil(5000) { ui.onAllNodesWithText("独立重放").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("独立重放").assertIsEnabled()
                ui.onNodeWithText("设置断点").assertDoesNotExist()
                ui.onNodeWithContentDescription("关闭预览").performClick()
                ui.onNodeWithText("停止").performClick()
                ui.waitUntil(5000) { !app.running }
                assertTrue(disconnected.await(3, TimeUnit.SECONDS))
                ui.onNodeWithText("保存").assertExists()
            } finally {
                ui.runOnIdle {
                    app.stop()
                    app.configure(original)
                    app.selected = ""
                    app.session = ""
                }
                if (session.isNotEmpty()) Bridge.invoke("delete", "Session" to session)
            }
        }
    }
}

package dev.axiomcap

import android.content.Intent
import android.util.Base64
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

internal object ObserverFixture {
    // Golden binary messages serialized with upstream v2.12.0 LogEntry.
    // Heartbeat, GET /observed?page=1, then 200 "pong" 54 ms later.
    fun publish(server: ServerSocket, disconnected: CountDownLatch, sensitiveSample: Boolean = false,
        requests: Int = 1, beforeRequest: (Int) -> Unit = {}) {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val frames = assets.open("ecapture-v2.frames").bufferedReader().use { it.readLines() }
        thread(isDaemon = true) {
            val socket = runCatching { server.accept() }.getOrNull() ?: return@thread
            socket.use {
                it.soTimeout = if (requests > 1) 60000 else 20000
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
                val messages = frames.map { String(Base64.decode(it, Base64.DEFAULT), Charsets.ISO_8859_1) }
                try {
                    repeat(requests) { i ->
                        beforeRequest(i)
                        // Keep the field at six bytes so protobuf lengths stay valid.
                        val query = when {
                            sensitiveSample -> "pwd=xy"
                            requests > 1 -> "i=" + i.toString().padStart(4, '0')
                            else -> "page=1"
                        }
                        for (frame in messages) {
                            val bytes = frame.replace("page=1", query).toByteArray(Charsets.ISO_8859_1)
                            output.writeByte(0x82)
                            if (bytes.size < 126) output.writeByte(bytes.size)
                            else {
                                output.writeByte(126)
                                output.writeShort(bytes.size)
                            }
                            output.write(bytes)
                        }
                        output.flush()
                    }
                    if (input.read() == -1) disconnected.countDown()
                } catch (_: java.net.SocketException) {
                    disconnected.countDown()
                }
            }
        }
    }
}

@RunWith(AndroidJUnit4::class)
class ObserverTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun managedModeSupportsAllAppsAndKeepsManualPort() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        try {
            ui.runOnIdle {
                app.stop()
                app.session = ""
                app.book.followCapture()
                app.tab = WorkspaceTab.CAPTURE
                app.selected = ""
                app.configure(Setup("ecapture", observerPort = 23456, autoObserver = true))
                assertTrue(app.config("debug").optBoolean("AutoObserver"))
                assertEquals("", app.config("debug").str("Target"))
            }
            ui.onNodeWithText("全部应用").assertExists()
            ui.onNodeWithText("选择抓包范围").assertDoesNotExist()
            if (app.collector.installed) {
                ui.onNodeWithText("开始抓包").assertIsEnabled()
                ui.onNodeWithText("抓包方式").performClick()
            } else {
                ui.onNodeWithText("开始抓包").assertDoesNotExist()
                ui.onNodeWithText("检查抓包方式").assertIsEnabled().performClick()
                assertFalse(app.running)
            }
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
                app.book.followCapture()
                app.selected = ""
                app.tab = WorkspaceTab.CAPTURE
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
            ui.waitUntil(5000) { !app.workspace.saving }
            ui.runOnIdle {
                assertEquals(managed.copy(apps = CaptureApps.forTarget(ordinary)), app.setup)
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
            ui.waitUntil(5000) { !app.workspace.saving }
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
                app.activated("managed_fixture")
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
                app.capture.start()
            }
            ui.waitUntil(8000) { !app.busy }
            ui.runOnIdle {
                assertFalse(app.running)
                assertEquals("previous_capture", app.session)
                assertFalse(Bridge.invoke("health").optBoolean("Healthy"))
                app.configure(app.setup.copy(backend = "vpn"))
                assertEquals(port, app.setup.observerPort)
                assertTrue(app.methodSetup.capabilities.requiresVpn)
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
    fun pluginFindingsAndPlaintextHistorySurviveMemoryDeletion() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        ui.waitUntil(8000) { !app.plugins.busy }
        org.junit.Assume.assumeTrue(!app.running && app.plugins.items.isEmpty())
        val raw = examplePluginBytes("passive")
        val pkg = inspectPlugin(raw).pkg
        val disconnected = CountDownLatch(1)
        var session = ""
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            try {
                ObserverFixture.publish(server, disconnected, sensitiveSample = true)
                pkg.call("install", "Data" to raw.pluginData())
                pkg.call("enable")
                ui.runOnIdle {
                    app.plugins.refresh()
                    app.session = ""
                    app.tab = WorkspaceTab.CAPTURE
                    app.selected = ""
                    app.book.followCapture()
                    app.configure(Setup("ecapture", observerPort = server.localPort, autoObserver = false))
                }
                ui.runOnIdle {
                    val storage = app.config("debug").getJSONObject("Recording")
                    assertEquals(1024, storage.getInt("BudgetMiB"))
                    assertEquals(65536, storage.getInt("BodyKiB"))
                    assertFalse(storage.has("Key"))
                    app.capture.start()
                }
                ui.waitUntil(10000) { app.debug && app.viewedRows.any { it.optInt("Code") == 200 && it.str("Scan") == "done" } }
                session = app.session
                assertEquals(RecordingOptions(), app.recordingOptions)
                val x = app.viewedRows.single()
                val issues = x.getJSONArray("Findings")
                assertEquals("querySecret", issues.getJSONObject(0).str("id"))
                assertFalse(issues.toString().contains("pwd=xy"))
                assertEquals(1, Bridge.invoke("health").optInt("Flagged"))
                ui.onNodeWithText("打标记").performClick()
                ui.onNodeWithText("立即标记").performClick()
                ui.onNodeWithText("标记 1").assertExists()
                val marker = app.viewedMoments.single()
                ui.onNodeWithText("暂停列表").performClick()
                assertEquals(setOf(x.str("ID")), app.frozenIds)
                ui.onNodeWithText("恢复 +0").assertExists()
                ui.onNodeWithText("恢复列表").performClick()
                assertNull(app.frozenIds)
                ui.runOnIdle {
                    assertTrue(app.capture.togglePause())
                    assertTrue(Bridge.invoke("health").getBoolean("CapturePaused"))
                    assertNull(app.frozenIds)
                }
                ui.onNodeWithText("抓包已暂停").assertExists()
                ui.onNodeWithText("恢复抓包").performClick()
                assertFalse(Bridge.invoke("health").getBoolean("CapturePaused"))
                assertEquals(session, app.session)
                ui.onNodeWithText("清屏").performClick()
                ui.runOnIdle {
                    assertTrue(app.filter.since >= marker.at)
                    assertEquals(1, app.viewedRows.size)
                }
                ui.onNodeWithText("重置").performClick()
                ui.onNodeWithText("被动检查").performClick()
                ui.onNodeWithText("检查详情").assertDoesNotExist()
                ui.onNodeWithText("有发现的请求").assertExists()
                ui.onNodeWithText(issues.getJSONObject(0).str("title")).performClick()
                ui.onNodeWithText("GET  /observed").performClick()
                ui.waitUntil(5000) { app.selected == x.str("ID") }
                ui.onNodeWithContentDescription("返回").performClick()
                ui.onNodeWithContentDescription("返回").performClick()
                ui.runOnIdle { app.stopCapture() }
                ui.waitUntil(6000) { !app.running && app.recordingStatus?.count == 1 && !app.recordingStatus!!.closing }
                ui.onNodeWithText("查看全部发现").performClick()
                ui.waitUntil(5000) { ui.onAllNodesWithText("匹配 1 / 1 条").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("时间标记").performClick()
                ui.onNodeWithText(marker.label).assertExists()
                ui.onNodeWithText("所有时间").performClick()
                ui.onNodeWithText("/observed").performClick()
                ui.waitUntil(5000) { ui.onAllNodesWithText("记录详情").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("被动检查 · 1 项").performClick()
                ui.onNodeWithText("查看证据").performScrollTo().performClick()
                ui.onNodeWithText("查询参数").assertExists()
                ui.onNodeWithText("pwd").assertExists()
                ui.onNodeWithText("响应").performClick()
                ui.onNodeWithText("导出正文").assertExists()
                assertTrue(disconnected.await(3, TimeUnit.SECONDS))
                val onDisk = File(app.noBackupFilesDir, "captures/$session")
                assertTrue(onDisk.isDirectory)
                val content = File(onDisk, "traffic").readText()
                assertTrue(content.contains("example.test"))
                assertTrue(content.contains("pwd=xy"))
                assertTrue(content.contains("querySecret"))
                assertEquals(session, Json(File(onDisk, "info").readText()).str("ID"))
                Bridge.invoke("delete", "Session" to session)
                val store = RecordingStore(app)
                runBlocking {
                    val items = store.read("recordList").getJSONArray("Items").objects()
                    assertTrue(items.any { it.str("ID") == session && !it.optBoolean("Active") })
                    val page = store.read("recordPage", session, "Action" to "issues", "Token" to "observed")
                    assertEquals(listOf(marker), page.moments())
                    val row = page.getJSONArray("Rows").objects().single()
                    assertEquals("/observed", row.str("Path"))
                    val result = store.read("recordDetail", session, "Rev" to row.getLong("Offset"), "ID" to row.str("ID"))
                    assertEquals(issues.toString(), result.getJSONObject("Row").getJSONArray("Findings").toString())
                    assertEquals(4, result.getJSONObject("Stored").getInt("res"))
                }
            } finally {
                ui.runOnIdle {
                    app.stop()
                    app.configure(original)
                    app.selected = ""
                    app.book.followCapture()
                    app.session = ""
                    app.openQueue++
                    app.recordingStatus = null
                }
                if (session.isNotEmpty()) {
                    Bridge.invoke("delete", "Session" to session)
                    ui.waitUntil(6000) { !Bridge.invoke("recordStatus").optBoolean("Closing") }
                    deleteFixture(app.recordings.root, session)
                }
                pkg.call("remove")
                ui.runOnIdle { app.plugins.refresh() }
            }
        }
    }

    @Test
    fun readOnlySubscriptionAndStop() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        val reviewed = app.reviewedCapturePermissions
        val disconnected = CountDownLatch(1)
        var session = ""
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            try {
                ObserverFixture.publish(server, disconnected)
                ui.runOnIdle {
                    app.stop()
                    app.session = ""
                    app.tab = WorkspaceTab.CAPTURE
                    app.selected = ""
                    app.book.followCapture()
                    app.configure(Setup(observerPort = server.localPort, autoObserver = false))
                }
                ui.onNodeWithText("抓包方式").performClick()
                ui.onNode(hasText("eBPF 旁路") and isSelectable()).performClick()
                ui.onNodeWithContentDescription("eCapture 订阅端口").assertTextContains(server.localPort.toString())
                ui.onNodeWithContentDescription("关闭").performClick()
                ui.onNodeWithText("127.0.0.1:${server.localPort}").assertExists()
                ui.onNodeWithText("手动订阅只读", substring = true).assertExists()
                ui.onNodeWithText("HTTPS").assertDoesNotExist()
                ui.runOnIdle {
                    val cfg = app.config("debug")
                    assertEquals("ecapture", cfg.str("Backend"))
                    assertFalse(cfg.optBoolean("HTTPS"))
                    assertEquals(0, cfg.getJSONArray("Rules").length())
                    assertFalse(app.methodSetup.capabilities.requiresVpn)
                }
                val review = app.needsCapturePermissionReview()
                ui.onNodeWithText("开始抓包").performClick()
                if (review) {
                    ui.waitUntil(5000) { ui.onAllNodesWithText("跳过并启动").fetchSemanticsNodes().isNotEmpty() }
                    ui.onNodeWithText("本地 VPN 授权").assertDoesNotExist()
                    ui.onNodeWithText("跳过并启动").performClick()
                }
                ui.waitUntil(10000) { app.debug && app.viewedRows.any { it.optInt("Code") == 200 } }
                session = app.session
                val row = app.viewedRows.single()
                assertEquals(54L, row.optLong("Duration"))
                assertEquals("dev.sample", row.str("App"))
                assertTrue(row.optBoolean("ReadOnly"))
                assertTrue(row.optBoolean("CanReplay"))
                assertFalse(row.ticket())
                ui.onNodeWithText("/observed?page=1").performClick()
                ui.waitUntil(5000) { ui.onAllNodesWithText("重放").fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithText("重放").assertIsEnabled()
                ui.onNodeWithText("设置断点").assertDoesNotExist()
                ui.onNodeWithContentDescription("返回").performClick()
                ui.onNodeWithText("停止").performClick()
                ui.waitUntil(5000) { !app.running }
                assertTrue(disconnected.await(3, TimeUnit.SECONDS))
                ui.onNodeWithText("保存会话").assertDoesNotExist()
                ui.waitUntil(5000) { app.saved.any { it.session == session && it.count == 1 } }
                ui.onNodeWithText("全部记录").assertDoesNotExist()
                ui.onNodeWithText("/observed?page=1").assertExists()
                ui.onNodeWithContentDescription("排序").assertExists()
                ui.onNodeWithText("新建会话").performClick()
                Bridge.invoke("delete", "Session" to session)
                ui.waitUntil(5000) { app.rows.none { it.str("Session") == session } }
                ui.onNodeWithContentDescription("切换会话").performClick()
                ui.onNodeWithText("抓包记录").performClick()
                ui.onAllNodesWithText("· 1 条 ·", substring = true).onFirst().performClick()
                ui.waitUntil(5000) { app.personalSession == session && app.viewedRows.size == 1 }
                ui.onNodeWithText("全部记录").assertDoesNotExist()
                ui.onNodeWithText("/observed?page=1").assertExists()
                ui.onNodeWithText("继续抓包").assertDoesNotExist()
                ui.onNodeWithText("新建会话").assertExists()
                ui.onNodeWithText("/observed?page=1").performClick()
                ui.waitUntil(5000) { ui.onAllNodesWithText("导出正文").fetchSemanticsNodes().isNotEmpty() }
            } finally {
                ui.runOnIdle {
                    app.stop()
                    app.reviewedCapturePermissions = reviewed
                    app.configure(original)
                    app.selected = ""
                    app.session = ""
                }
                if (session.isNotEmpty()) {
                    ui.waitUntil(6000) { !Bridge.invoke("recordStatus").optBoolean("Closing") }
                    ui.runOnIdle {
                        app.book.followCapture()
                        app.tab = WorkspaceTab.CAPTURE
                        app.remove(session)
                    }
                    ui.waitUntil(5000) { app.saved.none { it.session == session } }
                }
            }
        }
    }
}

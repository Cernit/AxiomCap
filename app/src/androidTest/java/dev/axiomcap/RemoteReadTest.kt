package dev.axiomcap

import android.app.NotificationManager
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

// Exercise the real loopback listener without changing the app's network
// security configuration or exposing a test-only approval HTTP endpoint.
internal fun post(port: Int, operation: String, body: Json, token: String = "", status: Int = 200): Json {
    val data = body.toString().toByteArray()
    val host = "127.0.0.1:$port"
    return Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 5000
        val headers = buildString {
            append("POST /v1/$operation HTTP/1.1\r\nHost: $host\r\nOrigin: http://$host\r\n")
            if (token.isNotEmpty()) append("Authorization: Bearer $token\r\n")
            append("Content-Type: application/json\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n")
        }
        socket.getOutputStream().apply { write(headers.toByteArray()); write(data); flush() }
        val reply = socket.getInputStream().bufferedReader()
        assertEquals(status.toString(), reply.readLine().split(' ')[1])
        while (!reply.readLine().isNullOrEmpty()) Unit
        Json(reply.readText())
    }
}

@RunWith(AndroidJUnit4::class)
class RemoteReadTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun tap(matcher: SemanticsMatcher) {
        ui.waitUntil(8000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(matcher).performClick()
    }

    private fun grant(matcher: SemanticsMatcher) {
        // A toggle near the bottom of a lazy item can be behind a snackbar
        // from a preceding test. Check its state before leaving the section.
        ui.onNode(matcher).performScrollTo()
            .assertIsOff().performSemanticsAction(SemanticsActions.OnClick).assertIsOn()
    }

    @Test fun approveOnPhoneThenReadAfterClosingWorkspace() {
        val app = ui.activity.application as CapApp
        val root = app.recordings.root
        val previous = app.tab
        val recent = app.recentFeatures
        val tools = app.toolsTab
        val preview = app.readSessionFile(SessionFormat.HAR, null)
        val id = app.readSessionFile(SessionFormat.HAR, null, preview).getString("Session")
        try {
            runBlocking(Dispatchers.Main) {
                app.refresh()
                app.tab = WorkspaceTab.TOOLS
                app.toolsTab = ToolsTab.BOX
            }
            val selection = app.viewedSession
            val expected = app.rows.single { it.str("Session") == id && it.optInt("Code") == 503 }.str("ID")
            tap(hasText("远程连接"))
            tap(hasText("开启 30 分钟"))
            ui.waitUntil(5000) { app.remote.state.port != 0 }
            val port = app.remote.state.port
            val pair = post(port, "pair", json("client" to "web"))
            val token = pair.getString("token")
            assertEquals("needs_device_action", post(port, "sessions_list", json(), token, 403).str("error"))
            tap(hasText("核对 " + pair.getString("code")))
            val chosen = hasContentDescription(id.take(8), substring = true)
            val list = ui.onNode(hasScrollToIndexAction())
            list.performScrollToNode(chosen)
            grant(chosen)
            list.performScrollToIndex(0)
            tap(hasText("额外查询权限"))
            grant(hasContentDescription("允许匹配请求和响应正文预览"))
            tap(hasText("额外查询权限"))
            tap(hasText("报文读取与对比"))
            grant(hasContentDescription("允许读取正文预览、表单和原始字节"))
            tap(hasText("授权 1 个会话"))
            ui.waitUntil(5000) { app.remote.state.peers.singleOrNull()?.sessions == setOf(id) }
            val peer = app.remote.state.peers.single()
            assertFalse(peer.allowStatus)
            assertEquals(setOf("bodies"), peer.queryFields)
            assertEquals(setOf("bodies"), peer.detailFields)
            ui.activityRule.scenario.close()
            assertEquals(setOf("bodies"), post(port, "capabilities", json(), token).getJSONArray("queryFields").strings())

            val listed = post(port, "sessions_list", json(), token)
            assertEquals(id, listed.getJSONArray("items").objects().single().str("sessionId"))
            val query = json("sessionId" to id, "source" to "closedHistory", "filter" to json("upstreamCode" to 503))
            val page = post(port, "records_list", query, token)
            val ref = page.getJSONArray("items").objects().single().getJSONObject("ref")
            assertEquals(expected, ref.str("recordId"))
            val lookup = json("ref" to ref, "source" to "closedHistory", "version" to page.str("version"))
            assertEquals(910, post(port, "records_get", lookup, token).getInt("durationMs"))
            val inspect = lookup.copy().put("direction", "response").put("part", "body")
            assertEquals("try again", post(port, "records_inspect", inspect, token).messageFields().single().value)
            assertEquals("forbidden", post(port, "records_inspect", inspect.copy().put("part", "headers"), token, 403).str("error"))
            val other = post(port, "records_list", json("sessionId" to id, "source" to "closedHistory"), token)
                .getJSONArray("items").objects().single { it.optLong("durationMs") == 254L }.getJSONObject("ref")
            val compare = json("left" to ref, "right" to other, "source" to "closedHistory", "version" to page.str("version"),
                "direction" to "response", "part" to "body")
            val diff = post(port, "records_compare", compare, token)
            assertEquals(-656L, diff.getLong("durationDeltaMs"))
            assertEquals(5, diff.getInt("changed"))
            val text = json("term" to "try again", "scope" to "responseBody")
            val filters = json("category" to "http", "order" to "duration", "status" to 5, "text" to text)
            query.put("filter", filters)
            val matched = post(port, "records_list", query, token)
            assertEquals(expected, matched.getJSONArray("items").objects().single().getJSONObject("ref").str("recordId"))
            assertFalse(matched.toString().contains("try again"))
            val report = post(port, "records_analyze", query, token).getJSONObject("report")
            assertEquals(910L, report.getJSONObject("latency").getLong("p95Ms"))
            assertEquals(expected, report.getJSONArray("ranked").getJSONObject(0).getString("id"))
            assertFalse(report.has("sites") || report.has("messages"))
            assertEquals("forbidden", post(port, "records_analyze", query.copy().put("ref", ref), token, 403).str("error"))
            text.put("scope", "all")
            assertEquals("forbidden", post(port, "records_list", query, token, 403).str("error"))
            assertEquals(selection, app.viewedSession)
            Bridge.invoke("remoteRevoke", "ID" to peer.id)
            assertEquals("unauthorized", post(port, "records_get", lookup, token, 401).str("error"))
            assertEquals("unauthorized", post(port, "records_compare", compare, token, 401).str("error"))
        } finally {
            Bridge.invoke("remoteStop")
            Bridge.invoke("recordDelete", "Path" to root, "Session" to id)
            runBlocking(Dispatchers.Main) {
                app.remote.refresh()
                app.refresh()
                app.tab = previous
                app.toolsTab = tools
                app.recentFeatures = recent
            }
        }
    }

    @Test fun analysisOnlyGrantHasNoSessionAndNoImplicitPermissions() {
        val app = ui.activity.application as CapApp
        val previous = app.tab
        val tools = app.toolsTab
        val recent = app.recentFeatures
        val sample = analysisExamples()
        try {
            runBlocking(Dispatchers.Main) {
                app.tab = WorkspaceTab.TOOLS
                app.toolsTab = ToolsTab.BOX
            }
            tap(hasText("远程连接"))
            tap(hasText("开启 30 分钟"))
            ui.waitUntil(5000) { app.remote.state.port != 0 }
            val port = app.remote.state.port
            val pair = post(port, "pair", json("client" to "web"))
            val token = pair.getString("token")
            tap(hasText("核对 " + pair.str("code")))
            ui.onNodeWithText("解码、预览与插件工具").performScrollTo().performClick()
            val grantProto = hasContentDescription(analysisToolLabels.getValue("records_protobuf"))
            grant(grantProto)
            ui.onNodeWithText("确认所选授权").assertIsNotEnabled()
            ui.onNode(grantProto).performSemanticsAction(SemanticsActions.OnClick).assertIsOff()
            grant(hasContentDescription(analysisToolLabels.getValue("bytes_transform")))
            grant(hasContentDescription(analysisToolLabels.getValue("scripts_check")))
            tap(hasText("确认所选授权"))
            ui.waitUntil(5000) { app.remote.state.peers.singleOrNull()?.pending == false }
            val peer = app.remote.state.peers.single()
            assertEquals(setOf("bytes_transform", "scripts_check"), peer.analysisTools)
            assertTrue(peer.sessions.isEmpty() && peer.queryFields.isEmpty() && peer.detailFields.isEmpty())
            assertEquals(0, post(port, "sessions_list", json(), token).getJSONArray("items").length())
            val input = sample.getJSONObject("transform")
            assertEquals(sample.getJSONObject("transformed").toString(), post(port, "bytes_transform", input, token).toString())
            val draft = json("script" to sample.getJSONObject("script"))
            assertTrue(post(port, "scripts_check", draft, token).getBoolean("valid"))
            assertEquals("forbidden", post(port, "scripts_test", draft, token, 403).str("error"))
            assertEquals("forbidden", post(port, "bytes_smart_decode", sample.getJSONObject("smart"), token, 403).str("error"))
            Bridge.invoke("remoteRevoke", "ID" to peer.id)
            assertEquals("unauthorized", post(port, "bytes_transform", input, token, 401).str("error"))
        } finally {
            Bridge.invoke("remoteStop")
            runBlocking(Dispatchers.Main) {
                app.remote.refresh()
                app.tab = previous
                app.toolsTab = tools
                app.recentFeatures = recent
            }
        }
    }

    @Test fun grantAnnotationsAndReviewOneDeletionAtATime() {
        val app = ui.activity.application as CapApp
        val root = app.recordings.root
        val previous = app.tab
        val tools = app.toolsTab
        val recent = app.recentFeatures
        val preview = app.readSessionFile(SessionFormat.HAR, null)
        val id = app.readSessionFile(SessionFormat.HAR, null, preview).getString("Session")
        try {
            runBlocking(Dispatchers.Main) {
                app.refresh()
                app.tab = WorkspaceTab.TOOLS
                app.toolsTab = ToolsTab.BOX
            }
            tap(hasText("远程连接"))
            tap(hasText("开启 30 分钟"))
            ui.waitUntil(5000) { app.remote.state.port != 0 }
            val port = app.remote.state.port
            val pair = post(port, "pair", json("client" to "web"))
            val token = pair.getString("token")
            tap(hasText("核对 " + pair.str("code")))
            val list = ui.onNode(hasScrollToIndexAction())
            val chosen = hasContentDescription(id.take(8), substring = true)
            list.performScrollToNode(chosen)
            grant(chosen)
            list.performScrollToIndex(0)
            ui.onNodeWithText("标注、文件与处置").performScrollTo().performClick()
            grant(hasContentDescription("读写工作集标记与备注"))
            grant(hasContentDescription("删除整个会话"))
            tap(hasText("确认所选授权"))
            ui.waitUntil(5000) { app.remote.state.peers.singleOrNull()?.sessions == setOf(id) }
            val caps = post(port, "capabilities", json(), token)
            val operations = caps.getJSONArray("operations").strings()
            assertTrue("records_annotate" in operations && "session_delete" in operations)
            assertFalse("files_stage" in operations || "records_replay" in operations)
            val session = json("instanceId" to caps.str("instanceId"), "sessionId" to id)
            val query = json("sessionId" to id, "source" to "workingSet", "limit" to 1)
            val row = post(port, "records_list", query, token).getJSONArray("items").getJSONObject(0)
            val record = row.getJSONObject("ref").str("recordId")
            val target = json("recordId" to record, "revision" to row.str("revision"))
            val edit = session.copy().put("operationId", java.util.UUID.randomUUID().toString())
                .put("source", "workingSet").put("targets", JSONArray().put(target)).put("comment", "客户核对")
            assertEquals(1, post(port, "records_annotate", edit, token).getInt("changed"))
            ui.waitUntil(8000) { app.rows.any { it.str("ID") == record && it.str("Comment") == "客户核对" } }
            for ((button, expected) in listOf("拒绝" to "rejected", "确认删除" to "succeeded")) {
                val op = java.util.UUID.randomUUID().toString()
                val request = session.copy().put("operationId", op)
                assertEquals("pending", post(port, "session_delete", request, token).str("state"))
                ui.waitUntil(8000) { app.remote.state.peers.singleOrNull()?.review?.str("operationId") == op }
                ui.onNodeWithText("核对变更申请").performScrollTo().performClick()
                tap(hasText(button))
                ui.waitUntil(8000) { app.remote.state.audit.any { it.str("operationId") == op && it.str("state") == expected } }
                assertEquals(expected, post(port, "operations_get", json("operationId" to op), token).str("state"))
                assertEquals(expected, post(port, "session_delete", request, token).str("state"))
                assertEquals(expected == "rejected", app.rows.any { it.str("ID") == record })
            }
        } finally {
            Bridge.invoke("remoteStop")
            Bridge.invoke("recordDelete", "Path" to root, "Session" to id)
            runBlocking(Dispatchers.Main) {
                app.remote.refresh()
                app.refresh()
                app.tab = previous
                app.toolsTab = tools
                app.recentFeatures = recent
            }
        }
    }

    @Test fun remoteAndCaptureHaveIndependentLifetimes() {
        val app = ui.activity.application as CapApp
        val host = app.remote.standby
        val enabled = host.enabled
        val original = app.setup
        val previous = app.session
        val root = app.recordings.root
        val disconnected = CountDownLatch(1)
        var id = ""
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            try {
                ObserverFixture.publish(server, disconnected)
                val standby = host.notificationsAllowed()
                ui.runOnIdle {
                    host.configure(standby)
                    app.remote.start()
                }
                ui.waitUntil(8000) { !app.remote.busy && host.active == standby && app.remote.state.port != 0 }
                val initial = app.remote.state.port
                ui.runOnIdle {
                    app.configure(Setup("ecapture", observerPort = server.localPort, autoObserver = false))
                    app.start("debug")
                }
                ui.waitUntil(10000) { app.debug && !app.busy && app.viewedRows.any { it.optInt("Code") == 200 } }
                id = app.session
                fun approve(port: Int): String {
                    val pair = post(port, "pair", json("client" to "web"))
                    val peer = Bridge.invoke("remoteStatus").getJSONArray("peers").getJSONObject(0)
                    assertEquals(peer.str("code"), pair.str("code"))
                    Bridge.invoke("remoteApprove", "ID" to peer.str("id"), "IDs" to JSONArray(listOf(id)),
                        "Action" to "capture_status")
                    return pair.getString("token")
                }
                val token = approve(initial)
                assertTrue(post(initial, "capabilities", json(), token).getJSONArray("queryFields").strings().isEmpty())
                assertTrue(post(initial, "capabilities", json(), token).getJSONArray("detailFields").strings().isEmpty())
                ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                val capture = post(initial, "capture_status", json(), token)
                assertTrue(capture.getBoolean("running"))
                assertEquals(id, capture.getString("sessionId"))
                val query = json("sessionId" to id, "source" to "workingSet")
                val row = post(initial, "records_list", query, token).getJSONArray("items").objects().single()
                assertEquals(54L, row.getLong("durationMs"))
                query.put("source", "closedHistory")
                assertEquals("history_active", post(initial, "records_list", query, token, 409).str("error"))

                runBlocking(Dispatchers.Main) { app.remote.stop() }
                ui.waitUntil(5000) { !host.active && app.remote.state.port == 0 }
                val local = runBlocking { app.recordings.core.captureStatus() }
                assertTrue(local.running)
                assertFalse(local.standby)
                assertTrue(local.startRequiresWorkspace)
                assertEquals(1L, disconnected.count)
                ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                val port = Bridge.invoke("remoteStart", "Path" to root).getInt("port")
                val next = approve(port)
                assertEquals("unauthorized", post(port, "sessions_list", json(), token, 401).str("error"))
                ui.runOnIdle { app.stopCapture() }
                ui.waitUntil(6000) { !app.running && app.saved.any { it.session == id } }
                assertTrue(disconnected.await(3, TimeUnit.SECONDS))
                ui.activityRule.scenario.close()
                assertFalse(post(port, "capture_status", json(), next).getBoolean("running"))
                val saved = post(port, "records_list", query, next).getJSONArray("items").objects().single()
                assertEquals(row.getJSONObject("ref").str("recordId"), saved.getJSONObject("ref").str("recordId"))
            } finally {
                Bridge.invoke("remoteStop")
                runBlocking(Dispatchers.Main) {
                    app.remote.refresh()
                    host.configure(enabled)
                    if (app.running) app.stop()
                    app.configure(original)
                    app.session = previous
                }
                if (id.isNotEmpty()) Bridge.invoke("recordDelete", "Path" to root, "Session" to id)
                runBlocking(Dispatchers.Main) { app.refresh() }
            }
        }
    }

    @Test fun serviceLossReleasesCaptureWithoutRevokingTheReader() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        val previous = app.session
        val disconnected = CountDownLatch(1)
        var session = ""
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            try {
                ObserverFixture.publish(server, disconnected)
                ui.runOnIdle {
                    app.configure(Setup("ecapture", observerPort = server.localPort, autoObserver = false))
                    app.start("debug")
                }
                ui.waitUntil(8000) { app.debug && !app.busy }
                session = app.session
                val port = Bridge.invoke("remoteStart", "Path" to app.recordings.root).getInt("port")
                val token = post(port, "pair", json("client" to "web")).getString("token")
                val id = Bridge.invoke("remoteStatus").getJSONArray("peers").getJSONObject(0).str("id")
                Bridge.invoke("remoteApprove", "ID" to id, "Action" to "capture_status",
                    "IDs" to JSONArray(listOf(session)), "Controls" to JSONArray(listOf("capture_pause")))
                val stale = ui.runOnIdle { TileLaunch.create(app) }
                assertTrue(app.stopService(Intent(app, CaptureService::class.java)))
                ui.waitUntil(8000) { !app.running && !app.busy }
                assertTrue(disconnected.await(3, TimeUnit.SECONDS))
                assertFalse(app.hasRootSession())
                assertFalse(post(port, "capture_status", json(), token).getBoolean("running"))
                val pause = json("operationId" to java.util.UUID.randomUUID().toString(), "sessionId" to session)
                assertEquals("stale_session", post(port, "capture_pause", pause, token, 409).str("error"))
                ui.runOnIdle {
                    app.newCapture()
                    assertNull(TileLaunch.consume(stale))
                }
            } finally {
                Bridge.invoke("remoteStop")
                ui.runOnIdle { if (app.running) app.stop() }
                ui.waitUntil(8000) { !app.busy && !Bridge.invoke("recordStatus").optBoolean("Closing") }
                ui.runOnIdle {
                    app.configure(original)
                    app.session = previous
                    if (session.isNotEmpty()) app.remove(session)
                }
                ui.waitUntil(5000) { app.saved.none { it.session == session } }
            }
        }
    }

    @Test fun approvedCaptureControlsKeepTheirScopeWithoutTheWorkspace() = controls(false)

    @Test fun standbyStartsTwiceWithoutReturningToWorkspace() = controls(true)

    private fun controls(standby: Boolean) {
        val app = ui.activity.application as CapApp
        val host = app.remote.standby
        val enabled = host.enabled
        if (standby) org.junit.Assume.assumeTrue(host.notificationsAllowed())
        val original = app.setup
        val previous = app.session
        val sessions = mutableListOf<String>()
        val actions = listOf("capture_start", "capture_pause", "capture_resume", "capture_mark", "capture_stop")
        ui.waitUntil(8000) { !app.plugins.busy }
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val setup = Setup("ecapture", observerPort = server.localPort, autoObserver = false)
            try {
                ui.runOnIdle {
                    host.configure(standby)
                    app.remote.start()
                }
                ui.waitUntil(8000) { !app.remote.busy && host.active == standby && app.remote.state.port != 0 }
                val port = app.remote.state.port
                val token = post(port, "pair", json("client" to "web")).getString("token")
                val peer = Bridge.invoke("remoteStatus").getJSONArray("peers").getJSONObject(0)
                ui.runOnIdle {
                    app.configure(setup)
                    Bridge.invoke("remoteApprove", "ID" to peer.str("id"), "Action" to "capture_status",
                        "Controls" to JSONArray(actions), "Profile" to app.capture.savedProfile())
                }
                fun call(name: String, body: Json = json(), code: Int = 200) = post(port, name, body, token, code)
                fun request() = json("operationId" to java.util.UUID.randomUUID().toString())
                fun run(name: String, body: Json, expected: String = ""): Json {
                    val key = json("operationId" to body.getString("operationId"))
                    var result = call(name, body)
                    val deadline = android.os.SystemClock.elapsedRealtime() + 8000
                    while (result.str("state") == "pending" && android.os.SystemClock.elapsedRealtime() < deadline) {
                        Thread.sleep(40)
                        result = call("operations_get", key)
                    }
                    assertEquals(result.toString(), if (expected.isEmpty()) "succeeded" else "failed", result.str("state"))
                    assertEquals(expected, result.str("error"))
                    return result
                }
                val caps = call("capabilities")
                assertTrue(caps.getJSONArray("operations").strings().containsAll(actions))
                assertEquals(standby, caps.getBoolean("standby"))
                assertEquals(!standby, caps.getBoolean("startRequiresWorkspace"))
                if (standby) ui.activityRule.scenario.close()
                runBlocking(Dispatchers.Main) { app.configure(setup.copy(observerPort = 12345)) }
                run("capture_start", request(), "needs_device_action")
                assertFalse(app.running)
                runBlocking(Dispatchers.Main) { app.configure(setup) }
                repeat(2) { round ->
                    val disconnected = CountDownLatch(1)
                    ObserverFixture.publish(server, disconnected)
                    val status = run("capture_start", request()).getJSONObject("status")
                    assertEquals(!standby, status.getBoolean("workspaceVisible"))
                    assertFalse(status.getBoolean("controlsTraffic"))
                    val session = status.getString("sessionId")
                    assertFalse(session in sessions)
                    sessions += session
                    assertEquals(session, app.session)
                    assertEquals(0, call("sessions_list").getInt("total"))
                    fun target() = request().put("sessionId", session)
                    if (round == 0) {
                        runBlocking(Dispatchers.Main) { app.freezeList() }
                        val frozen = app.frozenIds
                        if (!standby) ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                        run("capture_pause", target())
                        assertTrue(app.capturePaused)
                        val mark = target().put("label", "打开商品")
                        val moment = run("capture_mark", mark).getJSONObject("moment")
                        assertEquals(moment.str("ID"), run("capture_mark", mark).getJSONObject("moment").str("ID"))
                        assertEquals("打开商品", app.moments[session]!!.single().label)
                        run("capture_resume", target())
                        assertFalse(app.capturePaused)
                        assertEquals(frozen, app.frozenIds)
                    }
                    val stopped = run("capture_stop", target())
                    assertEquals("off", stopped.getJSONObject("status").getString("mode"))
                    assertTrue(disconnected.await(3, TimeUnit.SECONDS))
                    assertEquals("stale_session", call("capture_pause", target(), 409).str("error"))
                    if (standby) {
                        val off = call("capture_status")
                        assertTrue(off.getBoolean("standby"))
                        assertFalse(off.getBoolean("workspaceVisible"))
                        assertNull(app.capture.service)
                    } else if (round == 0) {
                        assertEquals("needs_device_action", call("capture_start", request(), 403).str("error"))
                        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                    }
                }
                server.close()
                run("capture_start", request(), "switch_failed")
                assertFalse(app.running || app.busy || app.hasRootSession())
                assertEquals(sessions.last(), app.session)
                if (standby) {
                    runBlocking(Dispatchers.Main) { host.restrictStart() }
                    assertTrue(call("capabilities").getBoolean("startRequiresWorkspace"))
                    assertTrue(call("capture_status").getBoolean("standby"))
                    assertEquals("needs_device_action", call("capture_start", request(), 403).str("error"))
                    runBlocking(Dispatchers.Main) { host.configure(false) }
                    assertFalse(call("capabilities").getBoolean("standby"))
                    assertEquals(port, app.remote.state.port)
                }
            } finally {
                Bridge.invoke("remoteStop")
                runBlocking(Dispatchers.Main) {
                    app.remote.refresh()
                    host.configure(enabled)
                    if (app.running) app.stop()
                }
                ui.waitUntil(8000) { !app.busy && !Bridge.invoke("recordStatus").optBoolean("Closing") }
                runBlocking(Dispatchers.Main) {
                    app.configure(original)
                    app.session = previous
                    app.refresh()
                    for (id in sessions) app.remove(id)
                }
                ui.waitUntil(5000) { app.saved.none { it.session in sessions } }
                // No Activity remains to flush apply() when instrumentation
                // tears down this process immediately after the last test.
                app.getSharedPreferences("workspace", 0).edit(commit = true) {}
                app.getSharedPreferences("remote", 0).edit(commit = true) {}
            }
        }
    }

    @Test fun cancelledStandbyStartDoesNotKillTheNextWindow() {
        val app = ui.activity.application as CapApp
        val remote = app.remote
        val host = remote.standby
        org.junit.Assume.assumeTrue(host.notificationsAllowed())
        val previous = host.enabled
        try {
            ui.runOnIdle {
                host.configure(false)
                remote.start()
            }
            ui.waitUntil(8000) { !remote.busy && remote.state.port != 0 }
            val first = remote.state.window
            ui.runOnIdle {
                // Cancel before the main thread can deliver onStartCommand.
                host.configure(true)
                remote.stop(first)
            }
            ui.waitUntil(8000) { !host.active && remote.state.port == 0 }
            ui.runOnIdle { remote.start() }
            ui.waitUntil(8000) { host.active && !remote.busy }
            assertNotEquals(first, remote.state.window)
            assertTrue(post(remote.state.port, "pair", json("client" to "web")).has("code"))
        } finally {
            Bridge.invoke("remoteStop")
            runBlocking(Dispatchers.Main) {
                remote.refresh()
                host.configure(previous)
            }
        }
    }

    @Test fun standbyNotificationBelongsToOneWindow() {
        val app = ui.activity.application as CapApp
        val remote = app.remote
        val host = remote.standby
        org.junit.Assume.assumeTrue(host.notificationsAllowed())
        val previous = host.enabled
        val manager = app.getSystemService(NotificationManager::class.java)
        fun action() = manager.activeNotifications.firstOrNull { it.id == 42 }?.notification?.actions?.single()?.actionIntent
        fun open() {
            ui.runOnIdle { remote.start() }
            ui.waitUntil(8000) { host.active && action() != null && !remote.busy }
        }
        try {
            ui.runOnIdle { host.configure(true) }
            open()
            val old = action()!!
            // Simulate an independent engine stop. No remote screen is open.
            Bridge.invoke("remoteStop")
            ui.waitUntil(8000) { !host.active && remote.state.port == 0 && action() == null }
            open()
            val current = action()!!
            assertNotEquals(old, current)
            old.send()
            ui.waitForIdle()
            assertTrue(host.active)
            assertTrue(Bridge.invoke("remoteStatus").getInt("port") > 0)
            current.send()
            ui.waitUntil(8000) { !host.active && remote.state.port == 0 && action() == null }
        } finally {
            Bridge.invoke("remoteStop")
            runBlocking(Dispatchers.Main) {
                remote.refresh()
                host.configure(previous)
            }
        }
    }
}

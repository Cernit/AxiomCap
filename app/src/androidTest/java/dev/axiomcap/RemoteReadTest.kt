package dev.axiomcap

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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

@RunWith(AndroidJUnit4::class)
class RemoteReadTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    // Exercise the real loopback listener without changing the app's network
    // security configuration or exposing a test-only approval HTTP endpoint.
    private fun post(port: Int, operation: String, body: Json, token: String = "", status: Int = 200): Json {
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

    private fun tap(matcher: SemanticsMatcher) {
        ui.waitUntil(8000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(matcher).performClick()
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
            tap(hasText("远程只读"))
            tap(hasText("开启 30 分钟"))
            ui.waitUntil(5000) { app.remote.state.port != 0 }
            val port = app.remote.state.port
            val pair = post(port, "pair", json("client" to "web"))
            val token = pair.getString("token")
            assertEquals("needs_device_action", post(port, "sessions_list", json(), token, 403).str("error"))
            tap(hasText("核对 " + pair.getString("code")))
            tap(hasContentDescription(id.take(8), substring = true))
            tap(hasText("额外查询权限"))
            tap(hasContentDescription("允许匹配请求和响应正文预览"))
            tap(hasText("额外查询权限"))
            tap(hasText("报文读取与对比"))
            tap(hasContentDescription("允许读取正文预览、表单和原始字节"))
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

    @Test fun remoteAndCaptureHaveIndependentLifetimes() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        val previous = app.session
        val root = app.recordings.root
        val disconnected = CountDownLatch(1)
        var id = ""
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            try {
                ObserverFixture.publish(server, disconnected)
                val initial = Bridge.invoke("remoteStart", "Path" to root).getInt("port")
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

                Bridge.invoke("remoteStop")
                assertTrue(runBlocking { app.recordings.core.captureStatus().running })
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
                    if (app.running) app.stop()
                    app.configure(original)
                    app.session = previous
                }
                if (id.isNotEmpty()) Bridge.invoke("recordDelete", "Path" to root, "Session" to id)
                runBlocking(Dispatchers.Main) { app.refresh() }
            }
        }
    }
}

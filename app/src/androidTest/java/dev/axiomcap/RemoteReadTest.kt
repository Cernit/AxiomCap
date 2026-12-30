package dev.axiomcap

import android.app.NotificationManager
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.InetAddress
import java.net.ServerSocket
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

    private fun tap(matcher: SemanticsMatcher) {
        ui.waitUntil(8000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(matcher).performClick()
    }

    private val pc = RemoteComputer()

    private fun pairInWorkspace(app: CapApp): Int {
        tap(hasText("远程连接/AI"))
        tap(hasText("ADB 转发"))
        tap(hasText("开启 ADB 连接"))
        ui.waitUntil(8000) { app.remote.state.port != 0 }
        val port = app.remote.state.port
        pc.pair(port, approve = false)
        ui.waitUntil(5000) { app.remote.state.peers.any { it.id == pc.id && it.pending } }
        val peer = app.remote.state.peers.first { it.id == pc.id }
        ui.onNodeWithText(peer.code.chunked(3).joinToString(" ")).assertExists()
        assertTrue(peer.expiresMs - System.currentTimeMillis() in 280_000L..300_000L)
        val timer = hasText("剩余时间 ", substring = true)
        val initial = ui.onNode(timer).assertIsDisplayed().fetchSemanticsNode()
            .config[SemanticsProperties.Text].single().text
        ui.waitUntil(3000) { ui.onAllNodes(hasText(initial)).fetchSemanticsNodes().isEmpty() }
        ui.onNode(timer).assertIsDisplayed()
        tap(hasText("确认配对"))
        ui.waitUntil(5000) { app.remote.state.peers.any { it.id == pc.id && !it.pending } }
        return port
    }

    @Test fun approveOnPhoneThenReadAfterClosingWorkspace() {
        val app = ui.activity.application as CapApp
        val root = app.recordings.root
        val previous = app.tab
        val recent = app.recentFeatures
        val tools = app.toolsTab
        val id = app.importShopFixture()
        try {
            runBlocking(Dispatchers.Main) {
                app.refresh()
                app.tab = WorkspaceTab.TOOLS
                app.toolsTab = ToolsTab.BOX
            }
            val selection = app.viewedSession
            val expected = app.rows.single { it.str("Session") == id && it.optInt("Code") == 503 }.str("ID")
            val port = pairInWorkspace(app)
            ui.activityRule.scenario.close()
            val caps = pc.post(port, "capabilities")
            assertTrue("bodies" in caps.getJSONArray("queryFields").strings())
            assertTrue("headers" in caps.getJSONArray("detailFields").strings())
            val listed = pc.post(port, "sessions_list", json())
            assertTrue(listed.getJSONArray("items").objects().any { it.str("sessionId") == id })
            val query = json("sessionId" to id, "source" to "closedHistory", "filter" to json("upstreamCode" to 503))
            val page = pc.post(port, "records_list", query)
            val ref = page.getJSONArray("items").objects().single().getJSONObject("ref")
            assertEquals(expected, ref.str("recordId"))
            val lookup = json("ref" to ref, "source" to "closedHistory", "version" to page.str("version"))
            assertEquals(910, pc.post(port, "records_get", lookup).getInt("durationMs"))
            val inspect = lookup.copy().put("direction", "response").put("part", "body")
            assertEquals("try again", pc.post(port, "records_inspect", inspect).messageFields().single().value)
            pc.post(port, "records_inspect", inspect.copy().put("part", "headers"))
            val other = pc.post(port, "records_list", json("sessionId" to id, "source" to "closedHistory"))
                .getJSONArray("items").objects().single { it.optLong("durationMs") == 254L }.getJSONObject("ref")
            val compare = json("left" to ref, "right" to other, "source" to "closedHistory", "version" to page.str("version"),
                "direction" to "response", "part" to "body")
            val diff = pc.post(port, "records_compare", compare)
            assertEquals(-656L, diff.getLong("durationDeltaMs"))
            assertEquals(5, diff.getInt("changed"))
            val text = json("term" to "try again", "scope" to "responseBody")
            val filters = json("category" to "http", "order" to "duration", "status" to 5, "text" to text)
            query.put("filter", filters)
            val matched = pc.post(port, "records_list", query)
            assertEquals(expected, matched.getJSONArray("items").objects().single().getJSONObject("ref").str("recordId"))
            assertFalse(matched.toString().contains("try again"))
            val report = pc.post(port, "records_analyze", query).getJSONObject("report")
            val outcomes = report.getJSONObject("outcomes")
            assertEquals(1, outcomes.getInt("confirmedFailures"))
            assertEquals(0, outcomes.getInt("knownNonFailures"))
            assertEquals(0, outcomes.getInt("unknown"))
            assertEquals(910L, report.getJSONObject("latency").getLong("p95Ms"))
            assertEquals(expected, report.getJSONArray("ranked").getJSONObject(0).getString("id"))
            assertTrue(report.has("sites") && report.has("messages"))
            assertFalse(report.toString().contains("shop.example.test"))
            val described = pc.post(port, "records_analyze", query.copy().put("includeContext", true)
                .put("version", matched.str("version"))).getJSONObject("report").getJSONObject("sites")
            val route = described.getJSONArray("topRoutes").getJSONObject(0)
            assertEquals("shop.example.test", described.getJSONArray("topSites").getJSONObject(0).str("host"))
            assertEquals("shop.example.test", route.str("host"))
            assertEquals("GET", route.str("method"))
            assertEquals("/v2/items", route.str("path"))
            assertEquals(expected, route.str("id"))
            pc.post(port, "records_analyze", query.copy().put("ref", ref))
            text.put("scope", "all")
            pc.post(port, "records_list", query)
            assertEquals(selection, app.viewedSession)
            pc.revoke()
            assertEquals("unauthorized", pc.post(port, "records_get", lookup, 401).str("error"))
            assertEquals("unauthorized", pc.post(port, "records_compare", compare, 401).str("error"))
        } finally {
            pc.revoke()
            Bridge.invoke("remoteStop")
            deleteFixture(root, id)
            runBlocking(Dispatchers.Main) {
                app.remote.refresh()
                app.refresh()
                app.tab = previous
                app.toolsTab = tools
                app.recentFeatures = recent
            }
        }
    }

    @Test fun sameNameCannotInheritAccessAfterRestart() {
        val app = ui.activity.application as CapApp
        val guest = RemoteComputer()
        try {
            val port = startTestRemote(app)
            pc.pair(port)
            val ops = pc.post(port, "capabilities").getJSONArray("operations").strings()
            assertTrue(ops.containsAll(listOf("bytes_smart_decode", "scripts_check", "records_get", "session_delete")))
            guest.post(port, "capabilities", status = 401)
            Bridge.invoke("remoteStop")
            val next = startTestRemote(app)
            pc.post(next, "capture_status")
            guest.post(next, "sessions_list", status = 401)
            guest.pair(next, approve = false)
            guest.revoke()
            guest.post(next, "capabilities", status = 401)
            pc.post(next, "capabilities")
        } finally {
            pc.revoke()
            guest.revoke()
            Bridge.invoke("remoteStop")
            runBlocking(Dispatchers.Main) { app.remote.refresh() }
        }
    }

    @Test fun pairOnceForAnnotationsAndAutomaticDelete() {
        val app = ui.activity.application as CapApp
        val root = app.recordings.root
        val previous = app.tab
        val tools = app.toolsTab
        val recent = app.recentFeatures
        val id = app.importShopFixture()
        try {
            runBlocking(Dispatchers.Main) {
                app.refresh()
                app.tab = WorkspaceTab.TOOLS
                app.toolsTab = ToolsTab.BOX
            }
            val port = pairInWorkspace(app)
            val caps = pc.post(port, "capabilities", json())
            val operations = caps.getJSONArray("operations").strings()
            assertTrue("records_annotate" in operations && "session_delete" in operations)
            assertTrue("files_stage" in operations && "records_replay" in operations)
            val session = json("instanceId" to caps.str("instanceId"), "sessionId" to id)
            val query = json("sessionId" to id, "source" to "workingSet", "limit" to 1)
            val row = pc.post(port, "records_list", query).getJSONArray("items").getJSONObject(0)
            val record = row.getJSONObject("ref").str("recordId")
            val target = json("recordId" to record, "revision" to row.str("revision"))
            val edit = session.copy().put("operationId", java.util.UUID.randomUUID().toString())
                .put("source", "workingSet").put("targets", JSONArray().put(target)).put("comment", "客户核对")
            assertEquals(1, pc.post(port, "records_annotate", edit).getInt("changed"))
            ui.waitUntil(8000) { app.rows.any { it.str("ID") == record && it.str("Comment") == "客户核对" } }
            val op = java.util.UUID.randomUUID().toString()
            val request = session.copy().put("operationId", op)
            assertEquals("pending", pc.post(port, "session_delete", request).str("state"))
            val result = pc.await(port, "operations_get", json("operationId" to op)) { it.str("state") != "pending" && it.str("state") != "executing" }
            assertEquals("succeeded", result.str("state"))
            assertEquals("succeeded", pc.post(port, "session_delete", request).str("state"))
            ui.waitUntil(8000) { app.rows.none { it.str("ID") == record } }
        } finally {
            pc.revoke()
            Bridge.invoke("remoteStop")
            deleteFixture(root, id)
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
                    app.capture.start()
                }
                ui.waitUntil(10000) { app.debug && !app.busy && app.viewedRows.any { it.optInt("Code") == 200 } }
                id = app.session
                pc.pair(initial)
                assertTrue("bodies" in pc.post(initial, "capabilities").getJSONArray("detailFields").strings())
                ui.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                val capture = pc.post(initial, "capture_status", json())
                assertTrue(capture.getBoolean("running"))
                assertEquals(id, capture.getString("sessionId"))
                val query = json("sessionId" to id, "source" to "workingSet")
                val row = pc.post(initial, "records_list", query).getJSONArray("items").objects().single()
                assertEquals(54L, row.getLong("durationMs"))
                val live = query.copy().put("source", "liveHistory")
                val snapshot = pc.post(initial, "records_list", live.copy().put("includeContext", true))
                val item = snapshot.getJSONArray("items").objects().single()
                val ref = item.getJSONObject("ref")
                assertEquals(row.getJSONObject("ref").str("recordId"), ref.str("recordId"))
                assertTrue(snapshot.getLong("snapshotMs") > 0)
                assertEquals("/observed", item.getJSONObject("context").str("path"))
                val version = snapshot.str("version")
                val request = json("ref" to ref, "source" to "liveHistory", "version" to version,
                    "direction" to "response", "encoding" to "utf8")
                assertEquals("pong", pc.post(initial, "records_body", request).str("data"))
                val analysis = pc.post(initial, "records_analyze", live.put("version", version))
                assertEquals(1, analysis.getJSONObject("report").getInt("http"))
                assertTrue(pc.post(initial, "capture_status", json()).getBoolean("running"))
                query.put("source", "closedHistory")
                assertEquals("history_active", pc.post(initial, "records_list", query, 409).str("error"))

                runBlocking(Dispatchers.Main) { app.remote.stop() }
                ui.waitUntil(5000) { !host.active && app.remote.state.port == 0 }
                val local = runBlocking { app.recordings.core.captureStatus() }
                assertTrue(local.running)
                assertFalse(local.standby)
                assertTrue(local.startRequiresWorkspace)
                assertEquals(1L, disconnected.count)
                ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                val port = startTestRemote(app)
                pc.post(port, "sessions_list")
                ui.runOnIdle { app.stopCapture() }
                ui.waitUntil(6000) { !app.running && app.saved.any { it.session == id } }
                assertTrue(disconnected.await(3, TimeUnit.SECONDS))
                ui.activityRule.scenario.close()
                assertFalse(pc.post(port, "capture_status", json()).getBoolean("running"))
                val saved = pc.post(port, "records_list", query).getJSONArray("items").objects().single()
                assertEquals(row.getJSONObject("ref").str("recordId"), saved.getJSONObject("ref").str("recordId"))
            } finally {
                pc.revoke()
                Bridge.invoke("remoteStop")
                runBlocking(Dispatchers.Main) {
                    app.remote.refresh()
                    host.configure(enabled)
                    if (app.running) app.stop()
                    app.configure(original)
                    app.session = previous
                }
                if (id.isNotEmpty()) deleteFixture(root, id)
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
                    app.capture.start()
                }
                ui.waitUntil(8000) { app.debug && !app.busy }
                session = app.session
                val port = startTestRemote(app)
                pc.pair(port)
                val stale = ui.runOnIdle { TileLaunch.create(app) }
                assertTrue(app.stopService(Intent(app, CaptureService::class.java)))
                ui.waitUntil(8000) { !app.running && !app.busy }
                assertTrue(disconnected.await(3, TimeUnit.SECONDS))
                assertFalse(app.hasRootSession())
                assertFalse(pc.post(port, "capture_status", json()).getBoolean("running"))
                val pause = json("operationId" to java.util.UUID.randomUUID().toString(), "sessionId" to session)
                assertEquals("stale_session", pc.post(port, "capture_pause", pause, 409).str("error"))
                ui.runOnIdle {
                    app.newCapture()
                    assertNull(TileLaunch.consume(stale))
                }
            } finally {
                pc.revoke()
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
        val actions = listOf("capture_apps", "capture_preflight", "capture_start", "capture_pause", "capture_resume", "capture_mark", "capture_stop")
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
                ui.runOnIdle { app.configure(setup) }
                pc.pair(port)
                fun call(name: String, body: Json = json(), code: Int = 200) = pc.post(port, name, body, code)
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
                assertFalse(caps.getBoolean("startRequiresWorkspace"))
                if (standby) ui.activityRule.scenario.close()
                val pkg = app.launcherApps().first().activityInfo.packageName
                val search = call("capture_apps", json("query" to pkg))
                assertEquals("packageName", search.str("matchedBy"))
                val matches = search.getJSONArray("items").objects()
                assertEquals("all", search.str("targetMode"))
                assertTrue(matches.any { it.str("packageName") == pkg && !it.has("uid") &&
                    it.getBoolean("installed") && it.getBoolean("launchable") && !it.getBoolean("configured") })
                val label = matches.first { it.str("packageName") == pkg }.str("label")
                val labels = call("capture_apps", json("query" to label.take(80), "byLabel" to true))
                assertEquals("label", labels.str("matchedBy"))
                assertTrue(labels.getJSONArray("items").objects().any { it.str("packageName") == pkg })
                val missing = "dev.axiomcap.uninstalled"
                for (obsolete in listOf("basicVpn" to true, "packageName" to pkg)) {
                    assertEquals("invalid_argument", call("capture_preflight", json(obsolete), 400).str("error"))
                    assertEquals("invalid_argument", call("capture_start", request().put(obsolete.first, obsolete.second), 400).str("error"))
                }
                runBlocking(Dispatchers.Main) { app.configure(setup.copy(apps = CaptureApps.forTarget(missing))) }
                val saved = call("capture_apps", json("query" to "Uninstalled"))
                assertEquals("include", saved.str("targetMode"))
                val configured = saved.getJSONArray("items").objects().single { it.str("packageName") == missing }
                assertTrue(configured.getBoolean("configured"))
                assertFalse(configured.getBoolean("launchable"))
                assertTrue(configured.has("installed") && configured.isNull("installed"))
                assertEquals("target_unavailable", call("capture_preflight").str("blocker"))
                assertEquals("target_unavailable", run("capture_start", request(), "needs_device_action").str("blocker"))
                assertNull(app.capture.service)
                assertEquals(previous, app.session)
                repeat(2) { round ->
                    val apps = if (round == 0) CaptureApps.forTarget(pkg) else CaptureApps.All
                    val base = call("config_get").getString("savedRevision")
                    val preview = json("expectedRevision" to base, "patch" to json("target" to apps.selection()))
                    val change = call("config_preview", preview).getJSONObject("change")
                    call("config_apply", json("expectedRevision" to base, "confirmationId" to change.str("confirmationId")))
                    val revision = pc.await(port, "config_get", json()) {
                        it.getJSONObject("change").str("state") == "saved"
                    }.getString("savedRevision")
                    val disconnected = CountDownLatch(1)
                    ObserverFixture.publish(server, disconnected)
                    val preflight = call("capture_preflight")
                    assertTrue(preflight.toString(), preflight.getBoolean("ready"))
                    assertEquals("ecapture", preflight.str("backend"))
                    assertEquals(if (round == 0) "include" else "all", preflight.str("targetMode"))
                    val status = run("capture_start", request()).getJSONObject("status")
                    assertEquals(!standby && round == 0, status.getBoolean("workspaceVisible"))
                    assertEquals(if (round == 0) pkg else "", status.str("packageName"))
                    assertEquals(status.str("packageName"), app.captureSetup.target)
                    assertEquals(app.setup, app.captureSetup)
                    assertEquals(apps, app.setup.apps)
                    assertEquals(revision, call("config_get").str("savedRevision"))
                    assertEquals("capture_running", call("capture_preflight").str("blocker"))
                    assertFalse(status.getBoolean("controlsTraffic"))
                    val session = status.getString("sessionId")
                    assertFalse(session in sessions)
                    sessions += session
                    assertEquals(session, app.session)
                    assertTrue(call("sessions_list").getJSONArray("items").objects().any { it.str("sessionId") == session })
                    fun target() = request().put("sessionId", session)
                    if (round == 0) {
                        runBlocking(Dispatchers.Main) { app.freezeList() }
                        val frozen = app.frozenIds
                        if (!standby) ui.activityRule.scenario.close()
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
                    }
                }
                server.close()
                run("capture_start", request(), "switch_failed")
                assertFalse(app.running || app.busy || app.hasRootSession())
                assertEquals(sessions.last(), app.session)
                runBlocking(Dispatchers.Main) { host.restrictStart() }
                assertTrue(call("capabilities").getBoolean("startRequiresWorkspace"))
                assertEquals("background_restricted", call("capture_preflight").str("blocker"))
                assertEquals(standby, call("capture_status").getBoolean("standby"))
                assertEquals("needs_device_action", call("capture_start", request(), 403).str("error"))
                if (standby) {
                    runBlocking(Dispatchers.Main) { host.configure(false) }
                    assertFalse(call("capabilities").getBoolean("standby"))
                    assertEquals(port, app.remote.state.port)
                }
            } finally {
                pc.revoke()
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
            pc.pair(remote.state.port, approve = false)
        } finally {
            pc.revoke()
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
            pc.revoke()
            Bridge.invoke("remoteStop")
            runBlocking(Dispatchers.Main) {
                remote.refresh()
                host.configure(previous)
            }
        }
    }
}

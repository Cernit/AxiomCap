package dev.axiomcap

import android.util.Base64
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket

@RunWith(AndroidJUnit4::class)
class RepeaterTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as CapApp
    private val session = fixtureId()
    private val id = fixtureId()
    private val path = "/items?page=1"
    private val created = mutableSetOf<String>()

    private fun sync(job: suspend () -> Unit) = runBlocking { withContext(Dispatchers.Main) { job() } }

    @Before fun start() {
        ui.runOnIdle {
            app.selected = ""
            app.filterSession = ""
            app.tab = WorkspaceTab.CAPTURE
        }
    }

    @After fun clean() {
        ui.runOnIdle {
            app.selected = ""
            app.filterSession = ""
            app.tab = WorkspaceTab.CAPTURE
            app.repeater.tabs.toList().forEach { app.repeater.close(it) }
        }
        for (s in created) {
            deleteFixture(app.recordings.root, s)
            sync { app.forgetSession(s) }
        }
    }

    private fun waitLabel(value: String, substring: Boolean = false) {
        ui.waitUntil(10_000) {
            ui.onAllNodesWithText(value, substring = substring)
                .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
    }

    private fun tap(value: String) {
        waitLabel(value)
        ui.onNodeWithText(value).performClick()
    }

    private fun icon(label: String) = ui.onNodeWithContentDescription(label).performClick()

    private fun type(label: String, value: String) {
        ui.onNodeWithContentDescription(label).performTextReplacement(value)
        Espresso.closeSoftKeyboard()
    }

    private fun message(body: String) = json("Body" to Base64.encodeToString(body.toByteArray(), Base64.NO_WRAP),
        "Headers" to json("Content-Type" to JSONArray().put("application/json")), "Size" to body.toByteArray().size)

    private fun seed(port: Int, openTab: Boolean = true) {
        created.add(session)
        val request = message("").put("URL", "http://127.0.0.1:$port$path").put("Method", "GET")
        val row = json(
            "ID" to id, "Session" to session, "Source" to "本地 VPN", "State" to "已完成",
            "Host" to "127.0.0.1", "Port" to port, "Path" to path, "Method" to "GET",
            "Protocol" to "HTTP/1.1", "At" to System.currentTimeMillis(), "Duration" to 20,
            "Code" to 200, "CanReplay" to true, "Request" to request,
            "Response" to message("""{"page":"1","items":["oak","lime"]}""").put("Code", 200),
        )
        app.openFixture(json("Rows" to JSONArray().put(row)))
        sync {
            app.refresh()
            app.filterSession = session
        }
        tap(path)
        if (openTab) {
            tap("发送到重发器")
            waitLabel("重发器")
        }
    }

    private fun send() {
        tap("发送")
        tap("发送新请求")
        ui.waitUntil(10_000) {
            app.repeater.active?.let { !it.sending && it.result != null && it.response } == true
        }
        waitLabel("响应正文")
    }

    @Test fun offlineExampleSavesIndependentNamedCopy() {
        tap("重发")
        tap("试用离线示例")
        send()
        waitLabel("oak", true)
        ui.runOnIdle {
            val tab = app.repeater.active!!
            created.add(tab.source!!.session)
            assertEquals("$REPEATER_DEMO/items?page=1", tab.original.url)
            assertTrue(app.rows.single(tab.source!!::matches).str("IP").isBlank())
        }
        tap("请求")
        type("参数值", "2")
        icon("标签操作")
        tap("另存为命名副本")
        waitLabel("创建副本")
        type("副本名称", "示例第二页")
        tap("创建副本")
        ui.waitUntil(5_000) { app.replayDrafts.values.any { it.name == "示例第二页" } }
        icon("草稿与发送历史")
        tap("示例第二页")
        waitLabel("重发器")
        ui.onNodeWithContentDescription("参数值").assertTextContains("2")
        ui.runOnIdle {
            assertEquals(2, app.repeater.tabs.size)
            assertTrue(app.repeater.active!!.runs.isEmpty())
            assertEquals(1, app.repeater.tabs.first().runs.size)
        }
        send()
        waitLabel("pine", true)
        tap("对比原记录")
        waitLabel("items[1]")
        tap("完成")
    }

    @Test fun externalRecordIsReadOnlyAndCanCompareRecordedResponses() {
        created.add(session)
        val child = fixtureId()
        fun recorded(rowID: String, page: Int): Json {
            val route = "/items?page=$page"
            val request = message("").put("URL", "https://shop.example.test$route").put("Method", "GET")
            return json(
                "ID" to rowID, "Session" to session, "Source" to if (page == 1) "本地 VPN" else "独立重放",
                "State" to "已完成", "Host" to "shop.example.test", "Path" to route, "Method" to "GET",
                "Protocol" to "HTTP/1.1", "At" to System.currentTimeMillis() + page, "Duration" to 20,
                "Code" to 200, "CanReplay" to true, "Request" to request, "Parent" to if (page == 1) "" else id,
                "Response" to message("""{"items":["item-$page"]}""").put("Code", 200),
                "Delivered" to message("""{"items":["display-$page"]}""").put("Code", 200),
            )
        }
        app.openFixture(json("Rows" to JSONArray().put(recorded(id, 1)).put(recorded(child, 2))))
        sync { app.refresh(); app.filterSession = session }
        tap(path)
        tap("在重发器查看")
        waitLabel("只读", true)
        ui.onNodeWithText("发送").assertDoesNotExist()
        ui.onNodeWithContentDescription("目标地址与参数").assertDoesNotExist()
        icon("下一次发送")
        waitLabel("item-2", true)
        tap("实际交付")
        waitLabel("display-2", true)
        tap("上游响应")
        waitLabel("item-2", true)
        ui.onNodeWithText("载入请求").assertDoesNotExist()
        ui.runOnIdle {
            assertFalse(app.repeater.active!!.editable)
            assertEquals(child, app.repeater.active!!.result)
        }
        tap("对比原记录")
        waitLabel("items[0]")
        tap("完成")
        ui.runOnIdle { assertEquals(2, app.rows.count { it.str("Session") == session }) }
    }

    @Test fun standaloneRequestsValidateLocallyBeforeConfirmation() {
        tap("重发")
        tap("新建空白请求")
        type("目标地址与参数", "https://example.test/items")
        tap("发送")
        waitLabel("仅向本机开发接口", true)
        ui.onNodeWithText("发送新请求").assertDoesNotExist()
        type("目标地址与参数", "http://127.0.0.1:9080/items")
        tap("请求头")
        type("编辑请求头", "Cookie: synthetic")
        tap("发送")
        waitLabel("仅供查看", true)
        ui.runOnIdle {
            val tab = app.repeater.active!!
            assertTrue(tab.runs.isEmpty())
            assertNull(tab.source)
        }
    }

    @Test fun formAndRawViewsKeepTheSameOfflineRequest() {
        tap("重发")
        tap("试用离线示例")
        type("方法", "POST")
        type("目标地址与参数", "$REPEATER_DEMO/echo?x=1&x=2&flag")
        tap("请求头")
        type("编辑请求头", "Content-Type: $FORM_TYPE; charset=UTF-8\nX-Region: en\nX-Region: zh")
        tap("正文")
        type("编辑正文", "label=oak")
        tap("参数")
        ui.onNodeWithContentDescription("表单值").performScrollTo()
        type("表单值", "pine + fir")
        tap("原文")
        val content = "label=pine+%2B+fir"
        ui.onNodeWithContentDescription("编辑请求原文").assertTextContains(content, substring = true)
        send()
        val ref = ui.runOnIdle { app.repeater.active!!.source!! }
        created.add(ref.session)
        val detail = localDetail(ref.id)
        val request = detail.getJSONObject("Request")
        assertEquals("POST", request.str("Method"))
        assertEquals("$REPEATER_DEMO/echo?x=1&x=2&flag", request.str("URL"))
        assertEquals(content, request.body().text())
        val regions = request.getJSONObject("Headers").getJSONArray("X-Region")
        assertEquals(listOf("en", "zh"), List(regions.length(), regions::getString))
        val response = Json(detail.getJSONObject("Response").body().decodeToString())
        assertEquals(content, response.str("body"))
        val repeated = response.getJSONObject("query").getJSONArray("x")
        assertEquals(listOf("1", "2"), List(repeated.length(), repeated::getString))
        tap("请求")
        tap("参数")
        ui.onNodeWithContentDescription("表单值").assertTextContains("pine + fir")
    }

    @Test fun fullScreenRawEditorRejectsOversizedPasteAndKeepsTheLastText() {
        tap("重发")
        tap("试用离线示例")
        tap("原文")
        icon("全屏编辑")
        waitLabel("编辑请求原文")
        val sheet = hasAnyAncestor(isDialog())
        val area = ui.onNode(hasContentDescription("编辑请求原文") and sheet)
        val before = ui.runOnIdle { app.repeater.active!!.raw!! }
        area.performTextReplacement("字".repeat(90_000))
        ui.onNode(hasText("已保留上次输入", substring = true) and sheet).assertIsDisplayed()
        area.assertTextContains(before)
        val after = before.replace("page=1", "page=2")
        area.performTextReplacement(after)
        Espresso.closeSoftKeyboard()
        tap("完成")
        tap("参数")
        ui.onNodeWithContentDescription("参数值").assertTextContains("2")
        ui.runOnIdle {
            assertTrue(app.repeater.active!!.runs.isEmpty())
            assertTrue(app.repeater.active!!.issue.isEmpty())
        }
    }

    @Test fun pickerFindsImportedLocalSampleButDoesNotEnableEditing() {
        created.add(session)
        val route = "/offline-inventory?item=37"
        val request = message("").put("URL", "http://127.0.0.1:8091$route").put("Method", "GET")
        val row = json(
            "ID" to id, "Session" to session, "Source" to HAR_SOURCE, "State" to "已完成",
            "Method" to "GET", "Host" to "127.0.0.1", "Path" to route, "Port" to 8091,
            "Protocol" to "HTTP/1.1", "At" to System.currentTimeMillis(), "Duration" to 8,
            "CanReplay" to false, "ReadOnly" to true, "Request" to request,
            "Code" to 200, "Response" to message("""{"item":"pencil"}""").put("Code", 200),
        )
        app.openFixture(json("Rows" to JSONArray().put(row)))
        sync { app.refresh() }
        tap("重发")
        icon("新建重发标签")
        waitLabel("新建重发标签")
        type("搜索主机、方法或路径", "nothing-here")
        waitLabel("没有匹配的请求", true)
        type("搜索主机、方法或路径", "offline-inventory")
        ui.onNode(hasText(route) and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        waitLabel("只读", true)
        ui.onNodeWithText("发送").assertDoesNotExist()
        tap("响应  200")
        waitLabel("pencil", true)
        ui.runOnIdle { assertFalse(app.repeater.active!!.editable) }
    }

    @Test fun stopWhileWaitingAfterRotationDoesNotSubmitAgain() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            seed(server.localPort)
            tap("发送")
            tap("发送新请求")
            server.accept().use { pending ->
                pending.soTimeout = 5_000
                assertTrue(pending.getInputStream().bufferedReader().readLine().contains(path))
                ui.waitUntil(5_000) { app.repeater.active?.result != null }
                ui.activityRule.scenario.recreate()
                waitLabel("停止等待")
                tap("请求")
                type("参数值", "2")
                tap("停止等待")
                ui.waitUntil(8_000) { app.repeater.active?.sending == false }
                ui.onNodeWithContentDescription("参数值").assertTextContains("2")
                ui.runOnIdle {
                    val tab = app.repeater.active!!
                    assertEquals(1, tab.runs.size)
                    assertTrue(tab.unsaved)
                    val reply = app.rows.single { it.str("Parent") == id }
                    assertEquals("重放失败", reply.str("State"))
                    assertEquals("已停止等待响应", reply.str("Note"))
                }
            }
        }
    }

    @Test fun pendingRequestCompletesInItsOwnTabWhileAnOfflineTabIsActive() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 8_000
            seed(server.localPort)
            val first = ui.runOnIdle { app.repeater.active!! }
            tap("发送")
            tap("发送新请求")
            server.accept().use { pending ->
                pending.soTimeout = 8_000
                val input = pending.getInputStream().bufferedReader()
                assertTrue(input.readLine().contains(path))
                while (!input.readLine().isNullOrEmpty()) { /* Drain headers. */ }
                ui.waitUntil(5_000) { first.sending && first.result != null }
                icon("新建重发标签")
                tap("试用离线示例")
                type("参数值", "2")
                send()
                waitLabel("pine", true)
                val second = ui.runOnIdle { app.repeater.active!! }
                created.add(second.source!!.session)
                assertNotSame(first, second)
                assertTrue(first.sending)
                pending.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nContent-Length: 5\r\nContent-Type: text/plain\r\n\r\nfirst".toByteArray()
                )
                ui.waitUntil(8_000) { !first.sending }
                ui.runOnIdle {
                    assertSame(second, app.repeater.active)
                    assertEquals(1, first.runs.size)
                    assertEquals(1, second.runs.size)
                    assertNotEquals(first.result, second.result)
                    assertNotEquals(first.source!!.session, second.source!!.session)
                    app.repeater.select(first)
                }
                waitLabel("first", true)
                ui.runOnIdle { app.repeater.select(second) }
                waitLabel("pine", true)
            }
        }
    }

    @Test fun oneShotEditorCanMoveUnsentChangesIntoANewTab() {
        LocalOrigin().use { server ->
            seed(server.port, openTab = false)
            tap("独立重放")
            waitLabel("带入当前编辑")
            type("参数值", "2")
            tap("发送到重发器")
            waitLabel("重发器")
            ui.onNodeWithContentDescription("参数值").assertTextContains("2")
            ui.runOnIdle {
                val tab = app.repeater.active!!
                assertTrue(tab.unsaved)
                assertTrue(tab.original.url.endsWith(path))
                assertTrue(tab.runs.isEmpty())
                assertTrue(server.requests.isEmpty())
            }
            send()
            waitLabel("pine", true)
            assertEquals(listOf("/items?page=2"), server.requests.toList())
            assertTrue(localDetail(id).getJSONObject("Request").str("URL").endsWith(path))
        }
    }

    @Test fun editResendBrowseRestoreAndCompareWithoutLeavingTheTab() {
        LocalOrigin().use { server ->
            seed(server.port)
            tap("原始响应  200")
            waitLabel("oak", true)
            ui.runOnIdle { assertTrue(app.repeater.active!!.runs.isEmpty()) }
            tap("请求")
            type("参数值", "2")
            tap("发送")
            tap("取消")
            assertTrue(server.requests.isEmpty())
            send()
            waitLabel("pine", true)
            tap("请求")
            type("参数值", "3")
            send()
            waitLabel("第 2 次")
            ui.runOnIdle {
                assertEquals(WorkspaceTab.REPEATER, app.tab)
                assertEquals("", app.selected)
                assertEquals("", app.filterSession)
                val tab = app.repeater.active!!
                assertEquals(2, tab.runs.size)
                assertEquals(tab.runs.toSet(), app.rows.filter { it.str("Parent") == id }.map { it.str("ID") }.toSet())
            }
            tap("对比上次")
            waitLabel("记录对比")
            waitLabel("items[1]")
            tap("完成")
            tap("请求")
            type("参数值", "4")
            icon("上一次发送")
            waitLabel("第 1 次")
            tap("请求")
            ui.onNodeWithContentDescription("参数值").assertTextContains("4")
            tap("响应  200")
            tap("载入请求")
            tap("载入")
            ui.onNodeWithContentDescription("参数值").assertTextContains("2")
            assertEquals(listOf("/items?page=2", "/items?page=3"), server.requests.toList())
            assertTrue(localDetail(id).getJSONObject("Request").str("URL").endsWith(path))
        }
    }

    @Test fun standaloneRawRequestCreatesOnlyOneSessionOnConfirmation() {
        LocalOrigin().use { server ->
            tap("重发")
            tap("新建空白请求")
            tap("原文")
            tap("HTTP")
            type("编辑请求原文", "GET /items?page=2 HTTP/1.1\nHost: 127.0.0.1:${server.port}\nX-Test: A\nX-Test: B\n\n")
            tap("发送")
            tap("取消")
            assertTrue(server.requests.isEmpty())
            ui.runOnIdle { assertNull(app.repeater.active!!.source) }
            send()
            ui.runOnIdle {
                val tab = app.repeater.active!!
                val ref = tab.source!!
                created.add(ref.session)
                assertEquals(ref.id, tab.result)
                val row = app.rows.single(ref::matches)
                assertEquals("重发器", row.str("Source"))
                assertTrue(row.str("Parent").isEmpty())
                assertNotEquals(app.session, ref.session)
            }
            tap("请求")
            tap("参数")
            type("参数值", "1")
            send()
            assertEquals(listOf("/items?page=2", path), server.requests.toList())
            ui.runOnIdle {
                val tab = app.repeater.active!!
                val rows = app.rows.filter { it.str("Session") == tab.source!!.session }
                assertEquals(2, rows.size)
                assertEquals(tab.source!!.id, rows.single { it.str("ID") == tab.result }.str("Parent"))
            }
        }
    }

    @Test fun copiesKeepEvenInvalidEditsAcrossNavigationAndRotation() {
        LocalOrigin().use { server ->
            seed(server.port)
            type("参数值", "2")
            icon("标签操作")
            tap("复制标签")
            icon("标签操作")
            tap("重命名标签")
            type("标签名称", "副本")
            tap("保存名称")
            tap("原文")
            type("编辑请求原文", "GET /unfinished")
            tap("发送")
            waitLabel("空行", true)
            tap("工具")
            tap("重发")
            waitLabel("副本")
            ui.activityRule.scenario.recreate()
            waitLabel("副本")
            ui.onNodeWithContentDescription("编辑请求原文").assertTextContains("GET /unfinished")
            tap("/items")
            ui.onNodeWithContentDescription("参数值").assertTextContains("2")
            tap("副本")
            icon("关闭标签")
            tap("关闭标签")
            ui.runOnIdle { assertEquals(1, app.repeater.tabs.size) }
            deleteFixture(app.recordings.root, session)
            sync { app.refresh() }
            ui.runOnIdle {
                assertTrue(app.repeater.tabs.isEmpty())
                assertNull(app.repeater.active)
            }
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test fun searchLimitsAndStaleReviewDoNotSubmit() {
        assertEquals(Feature.REPEATER, findFeatures("Repeater").first())
        assertEquals(Feature.REPEATER, findFeatures("重发").first())
        LocalOrigin().use { server ->
            seed(server.port)
            sync {
                val state = app.repeater
                val tab = state.active!!
                val review = state.review(tab)
                tab.edit(tab.request.copy(url = tab.request.url + "&changed"))
                state.send(tab, review)
                assertFalse(tab.sending)
                assertTrue(tab.issue.isNotEmpty())
                repeat(REPEATER_LIMIT - 1) { assertTrue(state.duplicate(tab)) }
                assertFalse(state.blank())
                assertEquals(REPEATER_LIMIT, state.tabs.size)
                assertEquals(REPEATER_LIMIT, state.tabs.map { it.number }.distinct().size)
                assertTrue(state.tabs.all { it.runs.isEmpty() })
                assertTrue(server.requests.isEmpty())
            }
        }
    }
}

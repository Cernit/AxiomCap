package dev.netlab

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class LibraryTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val server = MockWebServer()
    private lateinit var model: LabModel
    private lateinit var original: Target

    @Before fun prepare() {
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        ui.runOnIdle {
            model = ViewModelProvider(ui.activity)[LabModel::class.java]
            original = model.target
            model.changeTarget(Target("http://127.0.0.1:${server.port}", "", echo = true))
        }
    }

    @After fun restore() {
        ui.runOnIdle {
            model.stop()
            model.changeTarget(original)
        }
        server.shutdown()
    }

    @Test fun searchRunAndCopyBinaryWithoutResending() {
        server.enqueue(MockResponse().setHeader("Content-Type", "application/protobuf"))
        server.enqueue(MockResponse().setHeader("Content-Type", "application/x-protobuf"))
        server.enqueue(MockResponse().setResponseCode(403))
        ui.onNode(hasSetTextAction()).performTextInput("/proto/")
        ui.onNode(hasSetTextAction()).performImeAction()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("发送匹配项").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("发送匹配项").performClick()
        ui.waitUntil(5_000) { model.history.size == 3 && model.running == null }
        val sent = List(3) { checkNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
        assertEquals(listOf("/proto/item", "/proto/gzip", "/proto/incomplete"), sent.map { it.path })
        assertEquals(1, sent.map { it.getHeader("X-NetLab-Run") }.distinct().size)
        assertNotNull(sent.first().getHeader("X-NetLab-Run"))
        assertEquals(3, sent.map { it.getHeader("X-NetLab-Id") }.distinct().size)
        ui.onNodeWithText("查看记录", substring = true).performClick()
        ui.onNodeWithText("变化与失败  1").performClick()
        ui.onNodeWithText("原始状态应为 200").assertExists()
        ui.onNodeWithText("最近一组").performClick()
        val name = "Protobuf · 商品库存"
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(name))
        ui.onNodeWithText(name).performClick()
        ui.onNodeWithText("复制到自定义编辑").performClick()
        ui.onNodeWithText("Hex").assertIsSelected()
        ui.runOnIdle {
            assertEquals(sent.first().body.readByteString().hex(), model.draft.body)
            assertEquals("Content-Type: application/protobuf", model.draft.headers)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun editProtobufBeforeSendingAndRejectIncompleteHex() {
        server.enqueue(MockResponse().setBody("ok"))
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Protobuf  ›"))
        ui.onNodeWithText("Protobuf  ›").performClick()
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Protobuf · 商品库存"))
        ui.onNodeWithText("Protobuf · 商品库存").performTouchInput { longClick() }
        ui.onNodeWithText("Hex").assertIsSelected()
        ui.runOnIdle {
            assertEquals(itemBytes.hex(), model.draft.body)
            assertNull(model.running)
            assertEquals(0, server.requestCount)
        }
        ui.onNodeWithText(itemBytes.hex()).performScrollTo().performTextReplacement("08 9")
        ui.onNodeWithText("发送 POST").performScrollTo().performClick()
        ui.onNodeWithText("Hex 应为成对的十六进制字符", substring = true).assertExists()
        assertEquals(0, server.requestCount)
        val edited = itemBytes.hex().dropLast(2) + "07"
        ui.onNodeWithText("08 9").performScrollTo().performTextReplacement(edited)
        ui.onNodeWithText("发送 POST").performScrollTo().performClick()
        val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("/proto/item", request.path)
        assertEquals("application/protobuf", request.getHeader("Content-Type"))
        assertEquals(edited, request.body.readByteString().hex())
        assertEquals(1, server.requestCount)
    }

    @Test fun stopDuringBreakpointWaitCancelsTheRestOfTheGroup() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        ui.onNodeWithText("等待断点").performClick()
        ui.onNodeWithContentDescription("发送商城 · 库存与重试组的 4 项请求").performClick()
        val first = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("close", first.getHeader("Connection"))
        ui.onNodeWithText("停止").performClick()
        ui.waitUntil(5_000) { model.running == null }
        ui.onNodeWithText("已停止发送").assertIsDisplayed()
        assertEquals(1, server.requestCount)
        assertTrue(model.history.isEmpty())
    }

    @Test fun targetChangesKeepEditedDraftAndRejectInvalidLanAddresses() {
        val edited = Draft("POST", "https://example.test/cart", "X-Tag: local", "{}")
        ui.runOnIdle {
            model.draft = edited
            model.waitForBreakpoints = true
            model.changeTarget(Target.Acceptance)
            assertFalse(model.waitForBreakpoints)
            assertEquals(edited, model.draft)
        }
        ui.onNodeWithText("目标  ·  验收").performClick()
        ui.onNodeWithText("局域网").performScrollTo().performClick()
        ui.onNode(hasSetTextAction()).performTextReplacement("0.0.0.0")
        ui.onNodeWithText("保存目标").performScrollTo().performClick()
        ui.onNodeWithText("请填写电脑的局域网 IPv4 地址", substring = true).assertExists()
        ui.runOnIdle { assertEquals(Target.Acceptance, model.target) }
        ui.onNode(hasSetTextAction()).performTextReplacement("10.0.2.2")
        ui.onNodeWithText("保存目标").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(Target.lan("10.0.2.2"), model.target)
            assertEquals(edited, model.draft)
            assertEquals(0, server.requestCount)
        }
        // The batch button is hidden until the dialog's keyboard has closed.
        ui.waitUntil(5_000) { ui.onAllNodesWithText("10 组  ·  共 50 项").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun copyingAnExampleOnlyReplacesAnEditedDraftAfterConfirmation() {
        val edited = Draft("POST", "https://example.test/cart", "X-Tag: local", "{}")
        server.enqueue(MockResponse().setBody("{}"))
        val sample = ui.runOnIdle {
            model.draft = edited
            samples(model.target).first().also { model.send(listOf(it)) }
        }
        ui.waitUntil(5_000) { model.latest != null && model.running == null }
        ui.onNodeWithText(sample.title).performClick()
        ui.onNodeWithText("复制到自定义编辑").performClick()
        ui.onNodeWithText("保留草稿").performClick()
        ui.runOnIdle { assertEquals(edited, model.draft) }
        ui.onNodeWithText("复制到自定义编辑").performClick()
        ui.onNodeWithText("替换草稿").performClick()
        ui.runOnIdle {
            assertEquals(sample.toDraft(), model.draft)
            assertEquals(1, server.requestCount)
        }
    }
}

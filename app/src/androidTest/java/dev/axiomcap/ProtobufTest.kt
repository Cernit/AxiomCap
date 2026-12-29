package dev.axiomcap

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProtobufTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun label(text: String, substring: Boolean = false): SemanticsNodeInteraction {
        val nodes = ui.onAllNodesWithText(text, substring)
        try {
            ui.waitUntil(8000) { nodes.fetchSemanticsNodes().isNotEmpty() }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Missing $text", e)
        }
        return nodes[0]
    }

    private fun tap(text: String) {
        label(text).performScrollTo().performClick()
    }

    private fun frame(data: ByteArray, flag: Int = 0) =
        byteArrayOf(flag.toByte(), 0, 0, 0, data.size.toByte()) + data

    @Test fun importAndInspectBothSidesOfStream() {
        val app = ui.activity.application as CapApp
        val library = app.protoLibrary
        ui.waitUntil(8000) { !library.busy }
        val original = library.active
        val existing = library.groups.map { it.str("ID") }
        val proto = File.createTempFile("inventory", ".proto", app.cacheDir)
        proto.writeText("""
            syntax="proto3";
            package demo;
            message Query { uint32 id = 1; }
            message Item { message Shop { string city = 1; } Shop store = 1; repeated uint32 bins = 2; }
            service Inventory { rpc Watch(Query) returns (stream Item); }
        """.trimIndent())
        val request = frame(byteArrayOf(8, 42))
        val first = frame(byteArrayOf(10, 4, 10, 2, 72, 90, 18, 2, 1, 2))
        val response = first + frame(byteArrayOf(18, 1, 3)) +
            frame("grpc-status: 7\r\ngrpc-message: permission%20denied\r\n".toByteArray(), 128)
        val exchange = ("POST /demo.Inventory/Watch HTTP/2\r\nHost: example.test\r\n" +
            "Content-Type: application/grpc-web+proto\r\nContent-Length: ${request.size}\r\n\r\n").toByteArray() +
            request + ("HTTP/2 200 OK\r\nContent-Type: application/grpc-web+proto\r\n" +
                "Content-Length: ${response.size}\r\n\r\n").toByteArray() + response
        val result = importFixture(app.recordings.root, "https", exchange.pluginData())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val filter = IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            addDataType("*/*")
        }
        val choice = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(proto)))
        val picker = instrumentation.addMonitor(filter, choice, true)
        try {
            runBlocking(Dispatchers.Main) {
                app.refresh()
                app.book.select(result.str("sessionId"), WorkspaceTab.CAPTURE)
                app.selected = result.str("recordId")
            }
            label("7 PERMISSION_DENIED · 权限不足")
            label("permission denied")
            tap("1 · 消息")
            label("推测")
            tap("类型库")
            tap("导入 .proto 或 .protoset")
            label("确认导入").performClick()
            label(proto.name)
            assertEquals(1, picker.hits)
            ui.onNodeWithContentDescription("关闭").performClick()
            label("demo.Item")
            label("demo.Inventory.Watch · 服务端流")
            tap("#1  store")
            label("#1  city")
            label("\"HZ\"")
            tap("#2  bins")
            label("[1]")
            tap("JSON")
            label("\"store\"", true)
            tap("2 · 消息")
            label("demo.Item")
            tap("3 · 尾部字段")
            label("gRPC-Web 尾部字段")
            label("permission%20denied")
            tap("请求")
            tap("1 · 消息")
            label("demo.Query")
            label("#1  id")
            label("42")
            tap("选类型")
            label("demo.Item").performClick()
            label("未定义的字段", true)
            // The expanded frame also has its own byte view.
            ui.onAllNodesWithText("十六进制").onLast().performScrollTo().performClick()
            label("HEX", true)
            tap("消息")
            label("demo.Item")
            tap("选类型")
            label("自动匹配").performClick()
            label("demo.Query")
            val row = Bridge.invoke("detail", "ID" to result.str("recordId"))
            assertArrayEquals(request, row.getJSONObject("Request").body())
            assertArrayEquals(response, row.getJSONObject("Response").body())
        } finally {
            instrumentation.removeMonitor(picker)
            ui.runOnIdle { app.selected = ""; app.book.followCapture() }
            ui.waitUntil(8000) { !library.busy }
            val added = library.groups.firstOrNull { it.str("ID") !in existing }
            if (added != null) {
                ui.runOnIdle { library.update("remove", added.str("ID")) }
                ui.waitUntil(8000) { !library.busy }
            }
            if (library.active != original) {
                ui.runOnIdle { library.update("select", original) }
                ui.waitUntil(8000) { !library.busy }
            }
            deleteFixture(app.recordings.root, result.str("sessionId"))
            runBlocking(Dispatchers.Main) { app.refresh() }
            proto.delete()
        }
    }
}

package dev.axiomcap

import android.content.ClipboardManager
import android.graphics.Bitmap
import android.util.Base64
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class)
class AnalysisTest {
    // Let the Compose test clock resume UI work after background archive reads.
    @get:Rule val ui = createAndroidComposeRule<MainActivity>(effectContext = StandardTestDispatcher())
    private val app get() = ui.activity.application as CapApp
    private val session = fixtureId()
    private fun rowId(index: Int) = index.toString(16).padStart(6, '0') + session.takeLast(18)
    private val now = System.currentTimeMillis()

    private fun sync(job: suspend () -> Unit) = runBlocking {
        withContext(Dispatchers.Main) { job() }
    }

    private fun waitText(value: String, substring: Boolean = false) {
        ui.waitUntil(8000) {
            ui.onAllNodesWithText(value, substring = substring).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun tap(value: String) {
        waitText(value)
        ui.onNodeWithText(value).performClick()
    }

    private fun msg(body: String, type: String = "application/json") = json(
        "Headers" to json("Content-Type" to JSONArray().put(type)),
        "Body" to Base64.encodeToString(body.toByteArray(), Base64.NO_WRAP),
        "Size" to body.toByteArray().size,
    )

    private fun row(index: Int, path: String, payload: String, code: Int = 200, port: Int = 443): Json {
        val url = "https://api.example.test:$port$path"
        val request = msg("q=old+value&q=%2B&flag&empty=", FORM_TYPE)
            .put("Method", "POST").put("URL", url)
        request.getJSONObject("Headers").put("Cookie", JSONArray().put("name=private-cookie; next=hidden"))
        val response = msg(payload).put("Code", code)
        response.getJSONObject("Headers").put("Set-Cookie", JSONArray().put("foo=cookie-value; Path=/"))
        return json(
            "ID" to rowId(index),
            "Session" to session, "At" to now + index,
            "Host" to "api.example.test", "Method" to "POST", "Path" to path,
            "Protocol" to "HTTPS/2", "Code" to code, "State" to "已完成",
            "Duration" to (10L * index), "Source" to "本地 VPN",
            "CanReplay" to true, "Request" to request, "Response" to response,
            "Size" to response.optLong("Size"),
        )
    }

    private val pathA = "/items?page=1"
    private val pathB = "/items?page=2"
    private val pathC = "/other?data=eyJhIjoxfQ%3D%3D"
    private fun seed(additional: List<Json> = emptyList(), persist: Boolean = false) {
        val rows = listOf(
            row(1, pathA, """{"items":["oak","lime"]}"""),
            row(2, pathB, """{"items":["oak","pine"]}""", 503),
            row(3, pathC, """{"items":["rice"]}""", port = 8443),
        ) + additional
        app.openFixture(json("Version" to 1, "Rows" to JSONArray(rows)), persist)
        sync {
            app.refresh()
            app.book.select(session, WorkspaceTab.CAPTURE)
            app.filter = RecordFilter()
            app.category = 0
            app.tab = WorkspaceTab.CAPTURE
            app.selected = ""
        }
        waitText(additional.lastOrNull()?.str("Path") ?: pathA)
    }

    @After
    fun clean() {
        ui.runOnIdle {
            app.selected = ""
            app.book.followCapture()
            app.tab = WorkspaceTab.CAPTURE
            app.remove(session)
        }
        ui.waitUntil(5000) { app.rows.none { it.str("Session") == session } }
    }

    @Test
    fun searchIncludesHeaderValuesAndNavigatesInDisplayOrder() {
        seed()
        val cookieHits = TextQuery("private-cookie", "headers").search(session).hits
        assertEquals(3, cookieHits.size)
        assertTrue(cookieHits.values.all { it.version == "Request" && it.match == "private-cookie" })
        assertEquals(3, TextQuery("cookie-value").search(session).hits.size)
        assertEquals(3, TextQuery("q=old+value", "requestBody").search(session).hits.size)
        assertEquals(0, TextQuery("OAK", "responseBody", caseSensitive = true).search(session).hits.size)
        ui.onNodeWithContentDescription("全文搜索").performClick()
        tap("响应正文")
        ui.onNodeWithContentDescription("正则表达式").performClick()
        val term = ui.onNodeWithContentDescription("输入要查找的内容")
        term.performTextReplacement("[")
        Espresso.closeSoftKeyboard()
        tap("搜索并筛选")
        waitText("正则表达式无效", true)
        term.performTextReplacement("O.k")
        Espresso.closeSoftKeyboard()
        tap("搜索并筛选")
        waitText("搜索「O.k」")
        ui.onNodeWithText("2 条").assertExists()
        ui.onNodeWithText(pathC).assertDoesNotExist()
        tap(pathB)
        waitText("请求详情")
        ui.onNodeWithText("响应").assertIsSelected()
        ui.onNodeWithContentDescription("下一条记录").performClick()
        waitText(pathA)
        ui.onNodeWithContentDescription("下一条记录").assertIsNotEnabled()
        ui.onNodeWithContentDescription("返回").performClick()
        tap("重新搜索")
        tap("移除条件")
        waitText(pathC)
    }

    @Test
    fun searchOpensTheMatchedStreamMessageAndResponseHeaders() {
        val messages = JSONArray()
        repeat(20) { i ->
            messages.put(msg(if (i == 2) "needle frame" else "frame $i", "text/plain")
                .put("At", now + i).put("Kind", "文本"))
        }
        val socket = row(4, "/live", "", 101)
            .put("Application", "WebSocket").put("MessageCount", 26).put("Messages", messages)
        seed(listOf(socket))
        val match = TextQuery("needle", "messages").search(session)
        assertEquals(9, match.hits.values.single().messageIndex)
        sync { app.filter = RecordFilter(text = match) }
        tap("/live")
        waitText("needle frame")
        ui.onNodeWithText("needle frame").assertIsDisplayed()
        ui.onNodeWithContentDescription("返回").performClick()
        sync { app.filter = RecordFilter(text = TextQuery("cookie-value", "headers").search(session)) }
        tap(pathB)
        waitText("Set-Cookie")
        ui.onNodeWithText("响应").assertIsSelected()
        ui.onNodeWithText("••••••").assertDoesNotExist()
        ui.onNodeWithText("cookie-value", substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun longHeadersExpandIndependentlyAndCopyCompleteValues() {
        val path = "/long-headers"
        val record = row(4, path, "{}")
        val cookie = "session=" + "abc123".repeat(100) + "; end=request"
        val token = "Bearer " + "abc123".repeat(90)
        val setCookie = "a=" + "x".repeat(300) + "; Path=/"
        record.getJSONObject("Request").getJSONObject("Headers")
            .put("Cookie", JSONArray().put(cookie)).put("Authorization", JSONArray().put(token))
        record.getJSONObject("Response").getJSONObject("Headers")
            .put("Set-Cookie", JSONArray().put(setCookie).put("b=second; HttpOnly"))
        seed(listOf(record))
        tap(path)
        tap("请求")
        ui.onNodeWithText("已遮盖").assertDoesNotExist()
        ui.onNodeWithText("显示原值").assertDoesNotExist()
        ui.onNodeWithText(cookie).assertDoesNotExist()
        ui.onNodeWithContentDescription("展开 Content-Type").assertDoesNotExist()
        ui.onNodeWithContentDescription("复制 Cookie").performScrollTo().performClick()
        val clipboard = ui.activity.getSystemService(ClipboardManager::class.java)
        ui.waitUntil(3000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == cookie }
        assertFalse(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        ui.onNodeWithContentDescription("展开 Cookie").performScrollTo().performClick()
        ui.onNodeWithText(cookie).assertExists()
        ui.onNodeWithContentDescription("展开 Authorization").assertExists()
        ui.onNodeWithContentDescription("收起 Cookie").performClick()
        ui.onNodeWithText(cookie).assertDoesNotExist()
        ui.onNodeWithContentDescription("展开 Authorization").performScrollTo().performClick()
        ui.onNodeWithText(token).assertExists()
        tap("对比")
        waitText("选择记录 B")
        ui.onNodeWithText("同类请求").assertDoesNotExist()
        ui.onNodeWithText("当前会话").assertIsSelected()
        Espresso.pressBack()
        ui.onNodeWithContentDescription("收起 Authorization").assertIsDisplayed()
        ui.onNodeWithText("响应").performScrollTo().performClick()
        ui.onNodeWithText("响应头").performScrollTo().performClick()
        ui.onNodeWithContentDescription("展开 Set-Cookie").performScrollTo().performClick()
        ui.onNodeWithText("$setCookie\nb=second; HttpOnly").assertExists()
        ui.onNodeWithText("请求").performScrollTo().performClick()
        ui.onNodeWithContentDescription("展开 Authorization").assertExists()
    }

    @Test
    fun veryLongResponseHeaderCanPageToTheEndAndCollapseAgain() {
        val path = "/large-response-header"
        val record = row(4, path, "{}")
        val value = "a".repeat(8192) + "last-value"
        record.getJSONObject("Response").getJSONObject("Headers")
            .put("X-Trace", JSONArray().put(value))
        seed(listOf(record))
        tap(path)
        waitText("响应头")
        ui.onNodeWithText("响应头").performScrollTo().performClick()
        ui.onNodeWithContentDescription("展开 X-Trace").performScrollTo().performClick()
        waitText("1 / 3")
        repeat(2) {
            ui.onNodeWithText("下一页").performScrollTo().assertIsDisplayed().performTouchInput { click() }
        }
        ui.onNodeWithText("3 / 3").assertExists()
        ui.onNodeWithText("last-value").performScrollTo().assertIsDisplayed()
        ui.onNodeWithContentDescription("收起 X-Trace").performScrollTo().performClick()
        ui.onNodeWithText("last-value").assertDoesNotExist()
        ui.onNodeWithText("下一页").assertDoesNotExist()
    }

    @Test
    fun overviewShowsRecordedHttpsResultAndOnlyTheMenuChangesFutureConnections() {
        val policy = app.httpsPolicy
        try {
            ui.runOnIdle { app.updateHttpsPolicy(HttpsPolicy()) }
            seed(persist = true)
            tap(pathB)
            waitText("导出正文")
            ui.onNodeWithText("已留存", substring = true).assertDoesNotExist()
            tap("概览")
            ui.onNodeWithText("解析成功").performScrollTo().assertHasNoClickAction()
            ui.onNodeWithText("HTTPS 解析范围").assertDoesNotExist()
            ui.onNodeWithText("透传此域名").assertDoesNotExist()
            ui.onNodeWithContentDescription("更多操作").performClick()
            ui.onNodeWithText("透传此域名").performScrollTo().performClick()
            waitText("透传此域名？")
            tap("取消")
            ui.runOnIdle { assertTrue(app.httpsPolicy.exclude.isEmpty()) }
            ui.onNodeWithContentDescription("更多操作").performClick()
            ui.onNodeWithText("透传此域名").performScrollTo().performClick()
            tap("加入透传")
            ui.waitUntil(3000) { app.httpsPolicy.exclude == listOf("api.example.test") }
            ui.onNodeWithText("解析成功").assertExists()
            ui.onNodeWithContentDescription("更多操作").performClick()
            ui.onNodeWithText("透传此域名").assertDoesNotExist()
            Espresso.pressBack()
        } finally {
            ui.runOnIdle { app.updateHttpsPolicy(policy) }
        }
    }

    private fun png(size: Int): ByteArray {
        val image = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val random = java.util.Random(1)
        val pixels = IntArray(size * size) { random.nextInt() or 0xff000000.toInt() }
        image.setPixels(pixels, 0, size, 0, 0, size, size)
        return ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    @Test
    fun imageResponseOpensInlineAndFullScreenAndKeepsWireBytes() {
        val record = row(4, "/icon", "")
        val png = png(24)
        val wire = transformBytes("gzip.encode", png)
        val m = record.getJSONObject("Response")
        m.put("Body", Base64.encodeToString(wire, Base64.NO_WRAP)).put("Size", wire.size)
        m.put("Headers", json("Content-Type" to JSONArray().put("application/octet-stream"),
            "Content-Encoding" to JSONArray().put("gzip")))
        seed(listOf(record))
        tap("/icon")
        waitText("PNG · 24 × 24", true)
        ui.onNodeWithText("图片").assertIsSelected()
        ui.onNodeWithContentDescription("图片预览 · PNG · 24 × 24").performScrollTo().performClick()
        waitText("双击或双指缩放")
        ui.onNodeWithText("图片").assertIsSelected()
        ui.onNodeWithContentDescription("在正文中查找").assertDoesNotExist()
        ui.onNodeWithContentDescription("复制正文").assertDoesNotExist()
        tap("十六进制")
        waitText("0000  1f 8b", true)
        tap("解压字节")
        waitText("0000  89 50 4e 47", true)
        tap("图片")
        waitText("双击或双指缩放")
        ui.onNodeWithContentDescription("发送正文到编解码").performClick()
        waitText("89 50 4e 47", true)
        Espresso.pressBack()
        Espresso.pressBack()
        waitText("请求详情")
        val original = Bridge.invoke("detail", "ID" to record.str("ID")).getJSONObject("Response")
        assertArrayEquals(wire, original.body())
    }

    @Test
    fun archivedImageUsesVerifiedTailWithoutExtendingTheRawPreview() {
        val data = png(160)
        val prefix = 64 * 1024
        assertTrue(data.size in (prefix + 1)..(2 * prefix))
        val record = row(4, "/photo", "").put("Size", data.size).put("Partial", true)
        val m = record.getJSONObject("Response")
        m.put("Body", Base64.encodeToString(data.copyOf(prefix), Base64.NO_WRAP))
            .put("Headers", json("Content-Type" to JSONArray().put("image/png")))
            .put("Partial", true).put("Size", data.size)
        seed(listOf(record), persist = true)
        // A single suffix block in the recording format, after the in-memory prefix.
        val tail = File(app.recordings.root, "$session/${record.str("ID")}.res")
        val bytes = data.copyOfRange(prefix, data.size)
        DataOutputStream(tail.outputStream()).use {
            it.writeInt(bytes.size)
            it.writeInt(CRC32().apply { update(bytes) }.value.toInt())
            it.write(bytes)
        }
        tap("/photo")
        waitText(archiveImageNotice)
        ui.onNodeWithContentDescription("图片预览 · PNG · 160 × 160").performScrollTo().performClick()
        waitText("双击或双指缩放")
        ui.onNodeWithText(archiveImageNotice).assertExists()
        tap("十六进制")
        waitText("0000  89 50 4e 47", true)
        ui.onNodeWithText("正文不完整", substring = true).assertExists()
        assertEquals(prefix, Bridge.invoke("detail", "ID" to record.str("ID")).getJSONObject("Response").body().size)
    }

    @Test
    @Suppress("DEPRECATION") // Exercise the WebP encoder available on API 29.
    fun imageTypesAreDetectedWithoutHeadersAndLargeImagesAreSampled() {
        val m = Json()
        val bitmap = Bitmap.createBitmap(3200, 32, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff55aa66.toInt())
        for (format in listOf(Bitmap.CompressFormat.JPEG, Bitmap.CompressFormat.WEBP)) {
            val output = ByteArrayOutputStream()
            assertTrue(bitmap.compress(format, 95, output))
            val image = requireNotNull(m.buildPreview(output.toByteArray()).image)
            assertTrue(image.description.contains("3200 × 32"))
            assertEquals(1600, image.bitmap.width)
            assertEquals(16, image.bitmap.height)
        }
        val gif = Base64.decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==", Base64.DEFAULT)
        assertEquals("GIF · 1 × 1", m.buildPreview(gif).image?.description)
    }

    @Test
    fun zipPreviewListsNamesWithoutExpandingFiles() {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use {
            it.putNextEntry(ZipEntry("文档/数据.txt"))
            it.write(ByteArray(1024 * 1024))
        }
        val m = msg("", "application/octet-stream")
        val bytes = buffer.toByteArray()
        assertEquals("ZIP · 1 项\n\"文档/数据.txt\"  1048576 B", m.buildPreview(bytes).formatted)
        assertNull(m.buildPreview(bytes.copyOf(32)).formatted)
    }

    @Test
    fun bodyModesStayAvailableAfterReturningToFormattedText() {
        seed()
        tap(pathA)
        waitText("格式化")
        ui.onNodeWithText("查看原始").assertDoesNotExist()
        ui.onNodeWithText("格式化").assertIsSelected()
        for (title in listOf("原始", "十六进制", "格式化", "原始")) {
            ui.onNodeWithText(title).performScrollTo().performClick().assertIsSelected()
            ui.onNodeWithText("十六进制").assertExists()
            ui.onNodeWithText("格式化").assertExists()
            ui.onNodeWithText("原始").assertExists()
        }
        ui.onNodeWithContentDescription("全屏").performScrollTo().performClick()
        ui.onNodeWithText("原始").assertIsSelected()
        tap("格式化")
        ui.onNodeWithText("十六进制").assertExists()
        ui.onNodeWithText("原始").assertExists()
    }

    @Test
    fun unreadableCompressedBodyOnlyShowsWireHex() {
        val row = row(4, "/invalid-gzip", "")
        val binary = byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0)
        val response = row.getJSONObject("Response")
        response.put("Body", Base64.encodeToString(binary, Base64.NO_WRAP)).put("Size", binary.size)
        response.getJSONObject("Headers").put("Content-Encoding", JSONArray().put("gzip"))
        seed(listOf(row))
        tap("/invalid-gzip")
        fun assertHexOnly() {
            waitText("0000  1f 8b 08 00", true)
            ui.onNodeWithText("查看原始").assertDoesNotExist()
            ui.onNodeWithText("格式化").assertDoesNotExist()
            ui.onNodeWithText("原始").assertDoesNotExist()
            ui.onNodeWithText(binaryHint).assertDoesNotExist()
        }
        assertHexOnly()
        ui.onNodeWithContentDescription("全屏").performScrollTo().performClick()
        assertHexOnly()
    }

    @Test
    fun bodyModesFollowTheAvailableRepresentations() {
        val textModes = listOf(BodyMode.RAW, BodyMode.HEX)
        for (value in listOf("plain text", "{invalid")) {
            val m = msg(value)
            assertEquals(textModes, m.buildPreview(m.body()).modes())
        }
        val data = byteArrayOf(1, 2, 3)
        val binary = msg("", "application/octet-stream")
        val onlyHex = listOf(BodyMode.HEX)
        assertEquals(onlyHex, binary.buildPreview(data).modes())
        val gzip = transformBytes("gzip.encode", data)
        binary.put("Body", Base64.encodeToString(gzip, Base64.NO_WRAP)).put("Size", gzip.size)
        binary.getJSONObject("Headers").put("Content-Encoding", JSONArray().put("gzip"))
        val preview = binary.buildPreview(gzip)
        assertEquals(onlyHex, preview.modes())
        assertEquals(onlyHex + BodyMode.DECODED_HEX, preview.modes(full = true))
    }

    @Test
    fun bodyPreviewHandlesTextTypesAndBrokenImages() {
        fun formatted(body: String, type: String): String? {
            val m = msg(body, type)
            return m.buildPreview(m.body()).formatted
        }
        assertEquals("正文 & 说明", formatted("<p>正文 &amp; 说明</p><script>test()</script>", "TEXT/HTML; charset=UTF-8"))
        val legacy = msg("", "text/html; charset=\"GBK\"")
        assertEquals("中文", legacy.buildPreview("<p>中文</p>".toByteArray(charset("GBK"))).formatted)
        assertEquals("<svg>\n  <path/>\n</svg>", formatted("<svg><path/></svg>", "image/svg+xml"))
        assertEquals("<bad>", formatted("<bad>", "text/xml"))
        assertEquals("\"a\" = \"1\"\n\"a\" = \"x y\"", formatted("a=1&a=x+y", FORM_TYPE))
        assertEquals("[\n  1\n]\n{}", formatted("[1]\n{}", "application/x-ndjson"))
        val bad = msg("", "image/png")
        val raw = png(16).copyOf(24)
        val broken = bad.buildPreview(raw)
        assertNull(broken.image)
        assertTrue(broken.imageIssue.isNotEmpty())
        val partial = bad.put("Partial", true).buildPreview(png(16))
        assertNull(partial.image)
        assertTrue(partial.imageIssue.contains("不完整"))
        val unknown = msg("", "application/octet-stream").buildPreview(byteArrayOf(0, -1, 1))
        assertNull(unknown.formatted)
        assertNull(unknown.image)
        assertTrue(unknown.imageIssue.isEmpty())
    }

    @Test
    fun singleTapExportsOriginalResponseAndRequestBytes() {
        seed(persist = true)
        tap(pathB)
        exportBodyAndCheck("""{"items":["oak","pine"]}""")
        tap("请求")
        exportBodyAndCheck("q=old+value&q=%2B&flag&empty=")
    }

    @Test
    fun partialResponseExplainsTheSavedLengthBeforeExport() {
        val path = "/partial-response"
        val record = row(4, path, "{}").put("Partial", true).put("Size", 128)
        record.getJSONObject("Response").put("Size", 128).put("Partial", true)
        seed(listOf(record), persist = true)
        tap(path)
        val length = "响应正文共 128 B，仅保存前 2 B"
        waitText(length)
        ui.onNodeWithText(length).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("预览 2 / 128 B", substring = true).assertExists()
        ui.onNodeWithText("正文不完整，已取得", substring = true).assertDoesNotExist()
        ui.onNodeWithText("已留存", substring = true).assertDoesNotExist()
        exportBodyAndCheck("{}")
    }

    private fun exportBodyAndCheck(expected: String) {
        val bytes = expected.toByteArray()
        val actual = captureDocument("application/octet-stream") { target ->
            tap("导出正文")
            ui.waitUntil(5000) { target.length() == bytes.size.toLong() }
        }
        assertArrayEquals(bytes, actual)
    }

    @Test
    fun searchAndInspectUseTheMatchingEditedVersion() {
        val path = "/versions?set=initial"
        val edited = row(4, path, "original response")
        val sent = edited.getJSONObject("Request").copy()
            .put("URL", "https://api.example.test/versions?set=updated")
        edited.put("Sent", sent)
            .put("Delivered", msg("delivered response", "text/plain").put("Code", 201))
            .put("State", "已修改").put("RequestAction", "修改放行").put("ResponseAction", "修改放行")
        seed(listOf(edited))
        val matches = TextQuery("updated", "request").search(session)
        sync { app.filter = RecordFilter(text = matches) }
        tap(path)
        waitText("updated")
        tap("检查参数")
        waitText("updated")
        Espresso.pressBack()
        tap("原始请求")
        waitText("initial")
        ui.onNodeWithContentDescription("返回").performClick()
        val response = TextQuery("delivered", "responseBody").search(session)
        sync { app.filter = RecordFilter(text = response) }
        tap(path)
        waitText("delivered response")
        ui.onNodeWithContentDescription("全屏").performScrollTo().performClick()
        waitText("交付响应正文")
        ui.onNodeWithContentDescription("在正文中查找").assertTextContains("delivered")
        Espresso.pressBack()
        tap("上游响应")
        waitText("original response")
        ui.onNodeWithText("delivered response").assertDoesNotExist()

        // An explicit passive evidence link must take precedence over both
        // the selected search version and the default modification summary.
        val evidence = PreviewRef(edited.str("ID"), initialTab = 2)
        for (keepSearch in listOf(true, false)) {
            ui.onNodeWithContentDescription("返回").performClick()
            sync {
                if (!keepSearch) app.filter = RecordFilter()
                app.previewInOrder(evidence, listOf(evidence))
            }
            waitText("original response")
            ui.onNodeWithText("响应").assertIsSelected()
            ui.onNodeWithText("delivered response").assertDoesNotExist()
        }
    }

    @Test
    fun annotationFilterArchiveAndExport() {
        seed(persist = true)
        ui.onNodeWithText(pathA).performTouchInput { longClick() }
        waitText("标记与备注")
        ui.onNodeWithContentDescription("蓝色").performClick()
        ui.onNodeWithContentDescription("填写备注").performTextReplacement("蓝色样本")
        Espresso.closeSoftKeyboard()
        tap("应用标记")
        waitText("蓝色样本")
        ui.onNodeWithContentDescription("筛选记录").performClick()
        tap("标记与备注")
        tap("蓝色")
        tap("查看 1 条匹配记录")
        waitText("蓝色")
        ui.onNodeWithText("1 条").assertExists()
        ui.onNodeWithText(pathB).assertDoesNotExist()
        ui.onNodeWithText("保存会话").assertDoesNotExist()
        ui.waitUntil(5000) { app.saved.any { it.session == session && it.annotations == 1 } }
        val saved = app.saved.first { it.session == session }
        assertTrue(Session(session, emptyList(), saved, false).annotated)
        val source = Bridge.bytes("archive", "Session" to session)
        val copy = exportCopy(source)
        assertEquals(1, copy.comments)
        assertTrue(String(copy.data).contains("蓝色样本"))
        assertTrue(String(copy.data).contains("private-cookie"))
        assertFalse(String(exportCopy(source, includeComments = false).data).contains("蓝色样本"))
        assertTrue(String(source).contains("private-cookie"))
        Bridge.invoke("delete", "Session" to session)
        sync { app.refresh(); app.loadSession(session) }
        assertEquals("蓝色样本", app.filteredRows.single().str("Comment"))
        val byNote = TextQuery("样本", "comment").search(session)
        sync { app.filter = app.filter.copy(text = byNote) }
        tap(pathA)
        waitText("蓝色样本")
        tap("蓝色样本")
        tap("清空")
        tap("应用标记")
        ui.waitUntil(5000) { app.filteredRows.isEmpty() && app.saved.any { it.session == session && it.annotations == 0 } }
        assertTrue(app.filter.text!!.hits.isEmpty())
        ui.onNodeWithContentDescription("返回").performClick()
        assertFalse(runBlocking { app.recordings.read("recordMatch", session, "Token" to "蓝色样本") }.getBoolean("Match"))
    }

    @Test
    fun savedPluginStatusOpensItsOwnPageWithoutAnAnalysisTab() {
        seed(listOf(row(4, "/status", "{}").put("Scan", "done")))
        tap("被动检查")
        waitText("有发现的请求")
        ui.onNodeWithText("检查详情").assertDoesNotExist()
        Espresso.pressBack()
        tap("分析")
        waitText("接口")
        ui.onNodeWithText("检查").assertDoesNotExist()
        ui.onNodeWithText("被动检查").assertDoesNotExist()
    }

    @Test
    fun siteMapKeepsPortsAndGroupsOnlyQueryVariants() {
        seed()
        val rows = app.viewedRows
        assertEquals(2, observedSites(rows, "", false).size)
        assertEquals(2, observedSites(rows, "/items", true).single().routes.single().records.size)
        assertEquals(listOf(pathA, pathB, pathC),
            RecordFilter(mime = "application/json", order = RowOrder.OLDEST).select(rows, 0).map { it.str("Path") })
        val site = SiteScope("https://api.example.test", "POST", "/items")
        assertTrue(site.matches(rows.last()))
        for (variant in listOf("/items/", "/items/sub", "/%69tems", "/items%2F"))
            assertFalse(site.matches(rows.last().copy().put("Path", variant)))
        tap("分析")
        ui.onNodeWithContentDescription("分析工具").performClick()
        tap("详细站点地图")
        waitText("2 个站点 · 2 个接口")
        tap("https://api.example.test")
        tap("/items")
        waitText("POST /items")
        ui.onNodeWithText("2 条").assertExists()
        ui.onNodeWithText(pathB).assertExists()
        ui.onNodeWithText(pathC).assertDoesNotExist()
        tap("异常")
        ui.onNodeWithText(pathB).assertExists()
        ui.onNodeWithText(pathA).assertDoesNotExist()
    }

    @Test
    fun inspectAndDecodeShowsCapturedCookiesAndReturnsToSource() {
        seed()
        tap(pathC)
        waitText("请求详情")
        tap("请求")
        tap("检查参数")
        waitText("参数检查器")
        waitText("old value")
        ui.onNodeWithText("+").assertExists()
        ui.onNodeWithText("显示 Cookie").assertDoesNotExist()
        tap("原始值")
        ui.onNodeWithText("old+value").assertExists()
        ui.onNodeWithText("eyJhIjoxfQ%3D%3D").assertExists()
        ui.onAllNodesWithContentDescription("转换参数值 1")[0].performClick()
        waitText("编解码")
        tap("URL")
        waitText("eyJhIjoxfQ==")
        tap("Base64")
        waitText("""{"a":1}""")
        tap("格式与摘要")
        tap("格式化 JSON")
        waitText("{\n  \"a\": 1\n}")
        tap("撤销")
        waitText("""{"a":1}""")
        Espresso.pressBack()
        waitText("参数检查器")
        ui.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("private-cookie"))
        ui.onNodeWithText("private-cookie").assertIsDisplayed()
        ui.onNodeWithText("遮盖 Cookie").assertDoesNotExist()
        Espresso.pressBack()
        waitText("请求详情")
        ui.onNodeWithText("请求").assertIsSelected()
        assertEquals(pathC, app.viewedRows.first().str("Path"))
    }

    @Test
    fun binaryResponseDiffKeepsSummaryAsText() {
        val a = row(4, "/small", "\u0000".repeat(219)).put("Duration", 26250)
        val b = row(5, "/large", "\u0001".repeat(2560)).put("Duration", 28870)
        seed(listOf(a, b))
        tap("分析")
        ui.onNodeWithContentDescription("分析工具").performClick()
        tap("记录对比")
        waitText("选择记录 A")
        tap("/small")
        waitText("选择记录 B")
        tap("/large")
        waitText("响应大小")
        ui.onNodeWithText("219 B").assertExists()
        ui.onNodeWithText(bytes(2560)).assertExists()
        ui.onNodeWithContentDescription("交换").performClick()
        waitText("响应大小")
        tap("原始字节")
        waitText("0x0000")
        ui.onNodeWithText("响应大小").assertDoesNotExist()
    }

    @Test
    fun compareIndependentRecordsAndSwitchBetweenRepresentations() {
        seed()
        tap("分析")
        ui.onNodeWithContentDescription("分析工具").performClick()
        tap("记录对比")
        waitText("选择记录 A")
        tap(pathA)
        waitText("选择记录 B")
        tap(pathB)
        waitText("items[1]")
        ui.onNodeWithText("只看差异").assertExists()
        tap("原始字节")
        waitText("字节不同", true)
        tap("请求")
        tap("请求参数")
        waitText("查询 · page")
        tap("请求头")
        waitText("0 个字段")
        ui.onNodeWithContentDescription("仅看差异").performClick()
        waitText("private-cookie", true)
        ui.onNodeWithText("••••••").assertDoesNotExist()
        ui.onNodeWithContentDescription("交换").performClick()
        ui.runOnIdle { assertEquals(3, app.viewedRows.size) }
        Espresso.pressBack()
        waitText("接口")
        Espresso.pressBack()
        waitText(pathA)
        ui.runOnIdle {
            assertEquals(WorkspaceTab.CAPTURE, app.tab)
            assertEquals(session, app.personalSession)
        }
    }

    @Test
    fun diffPreservesNonUniqueKeysNumbersLongTextAndRawBytes() {
        val a = msg("""{"a.b":1,"a":{"b":2},"id":99999999999999999999,"id":"four"}""")
        val b = msg("""{"a.b":1,"a":{"b":3},"id":99999999999999999998,"id":"five"}""")
        val json = SnapshotMessages().compare(a, b, ComparePart.BODY)
        assertEquals(listOf("a.b", "id", "id#2"), json.fields.filter { it.changed }.map { it.name })
        assertEquals("99999999999999999999", json.fields.first { it.name == "id" }.a)
        val long = "a".repeat(16384)
        assertTrue(SnapshotMessages().compare(msg(long), msg(long + "x"), ComparePart.BODY).fields.single().changed)
        val inserted = SnapshotMessages().compare(msg("a\nb\nc"), msg("a\nnew\nb\nc"), ComparePart.BODY)
        assertEquals("new", inserted.fields.single { it.changed }.b)
        val bytes = SnapshotMessages().compare(msg("\u0000a"), msg("\u0000bc"), ComparePart.BODY)
        assertEquals(2, bytes.byteChanges)
        val repeated = SnapshotMessages().compare(
            msg("q=a&q=x", FORM_TYPE), msg("q=a&q=y", FORM_TYPE), ComparePart.PARAMETERS
        )
        assertEquals("表单 · q #2", repeated.fields.single { it.changed }.name)
        fun withHeaders(value: String) = json(
            "Headers" to json("Cookie" to JSONArray().put("v=$value")),
            "Trailers" to json("Authorization" to JSONArray().put("Bearer $value")),
        )
        val fields = SnapshotMessages().compare(withHeaders("one"), withHeaders("two"), ComparePart.HEADERS)
        assertEquals(listOf("cookie", "尾部 · authorization"), fields.fields.filter { it.changed }.map { it.name })
        assertEquals("v=one", fields.fields.first().a)
        assertEquals("Bearer two", fields.fields.last().b)
        assertEquals("a+b", Parameter("a+b", false).decode("a+b"))
        assertEquals("a b", Parameter("a+b", true).decode("a+b"))
        assertEquals("city=a+b%2Bc", Parameter("city", true).replaceValue("a b+c"))
        assertEquals("/path?x=1#frag", "/path?a=z#frag".withQuery("x=1"))
        assertEquals("", "/path#frag?not-a-query".encodedQuery())
    }

    @Test
    fun compareStillFindsChangesBeyondStructuredDisplayLimits() {
        val prefix = "x=1&".repeat(2000)
        assertEquals(2001, prefix.parameterCount())
        assertEquals(0, "".parameterCount())
        assertEquals("00…", "00🍊".preview(3))
        val form = SnapshotMessages().compare(msg(prefix + "q=1", FORM_TYPE), msg(prefix + "q=2", FORM_TYPE), ComparePart.PARAMETERS)
        assertTrue(form.notices.single().contains("512"))
        assertTrue(form.fields.single { it.changed }.b!!.endsWith("q=2"))
        val before = "[" + "1,".repeat(600)
        val large = SnapshotMessages().compare(msg(before + "2]"), msg(before + "3]"), ComparePart.BODY)
        assertTrue(large.fields.single().changed)
        assertTrue(large.notices.single().contains("JSON"))
        assertEquals(2, SnapshotMessages().compare(msg("{}"), msg("""{"正文":{}}"""), ComparePart.BODY)
            .fields.count { it.changed })
        val encoded = "abc".repeat(2000).toByteArray()
        assertTrue(renderBody(encoded, 2, encoded.size).contains("1768  62 63"))
    }

    @Test
    fun decoderReturnsBinaryWithoutReplacingInvalidUtf8() {
        val raw = byteArrayOf(0, 0xff.toByte(), 0xe1.toByte(), 0x7a)
        val gzip = transformBytes("gzip.encode", raw)
        val transport = transformBytes("base64url.encode", gzip)
        val back = transformBytes("base64url.decode", transport)
        assertArrayEquals(raw, transformBytes("gzip.decode", back))
        assertEquals("00ffe17a", String(transformBytes("hex.encode", raw)))
        assertThrows(IllegalStateException::class.java) { transformBytes("url.decode", "%ZZ".toByteArray()) }
    }

    @Test
    fun bodySearchJumpsBetweenPagesAndPreservesText() {
        val long = "行\r\n".repeat(180) + "a".repeat(4095) + "🍊" + "\n".repeat(20)
        val pages = textPages(long)
        assertEquals(long, pages.joinToString("") { long.substring(it.start, it.end) })
        assertTrue(pages.none { long[it.start].isLowSurrogate() })
        assertEquals(listOf(0, 3), textMatches("AB-ab", "ab"))
        assertEquals(listOf(3), textMatches("AB-ab", "ab", caseSensitive = true))
        val body = (1..300).joinToString("\n") {
            if (it == 14 || it == 244) "find-me at $it" else "reference $it"
        }
        seed(listOf(row(4, "/long", body)))
        sync {
            app.filter = RecordFilter(text = TextQuery("find-me", "responseBody").search(session))
        }
        tap("/long")
        waitText("响应正文")
        ui.onNodeWithContentDescription("全屏").performScrollTo().performClick()
        waitText("1 / 2")
        ui.onNodeWithContentDescription("在正文中查找").assertTextContains("find-me")
        ui.onNodeWithText("find-me at 14", substring = true).assertExists()
        ui.onNodeWithContentDescription("下一处匹配").performClick()
        waitText("2 / 2")
        waitText("4 / 4")
        ui.onNodeWithText("find-me at 244", substring = true).assertExists()
        ui.onNodeWithContentDescription("发送正文到编解码").performClick()
        waitText("编解码")
        Espresso.pressBack()
        waitText("2 / 2")
        waitText("4 / 4")
        ui.onNodeWithContentDescription("上一处匹配").performClick()
        waitText("1 / 4")
        Espresso.pressBack()
        waitText("请求详情")
    }

    @Test
    fun searchCanFindCompactJsonInsideCompressedBytes() {
        val record = row(4, "/compressed", "")
        val encoded = transformBytes("gzip.encode", """{"n":2,"N":2}""".toByteArray())
        val response = record.getJSONObject("Response")
        response.put("Body", Base64.encodeToString(encoded, Base64.NO_WRAP)).put("Size", encoded.size)
        response.getJSONObject("Headers").put("Content-Encoding", JSONArray().put("gzip"))
        seed(listOf(record))
        val search = TextQuery("\"N\":2", "responseBody", caseSensitive = true).search(session)
        sync { app.filter = RecordFilter(text = search) }
        tap("/compressed")
        // The asynchronous decompression notice moves the full-screen control.
        waitText("已解压 gzip", substring = true)
        ui.onNodeWithContentDescription("全屏").performScrollTo().assertIsDisplayed().performClick()
        waitText("解压原文")
        waitText("1 / 1")
        ui.onNodeWithContentDescription("在正文中查找").assertTextContains("\"N\":2")
        ui.onNodeWithText("解压原文").assertIsSelected()
        ui.onNodeWithContentDescription("区分大小写").assertIsOn().performClick()
        waitText("1 / 2")
        tap("格式化")
        waitText("0 项")
        ui.onNodeWithText("格式化").assertIsSelected()
    }

    @Test
    fun editorTransfersOnlyLiveChangesAndSendsOnlyAfterConfirmation() {
        LocalOrigin().use { origin ->
            val host = "http://127.0.0.1:${origin.port}"
            val path = "/live?page=1"
            val record = row(4, path, """{"page":"1","items":["oak","lime"]}""")
                .put("Host", "127.0.0.1").put("IP", "127.0.0.1").put("Port", origin.port)
                .put("Protocol", "HTTP/1.1").put("Method", "GET")
                .put("Request", msg("").put("Method", "GET").put("URL", host + path))
            seed(listOf(record))
            tap(path)
            waitText("请求详情")
            tap("独立重放")
            ui.onNodeWithContentDescription("参数值").performTextReplacement("2")
            Espresso.closeSoftKeyboard()
            tap("发送到重发器")
            waitText("请求")
            ui.runOnIdle {
                val tab = app.repeater.active!!
                assertTrue(tab.hasUnsentEdits)
                assertEquals(host + path, tab.original.url)
                assertEquals("$host/live?page=2", tab.request.url)
                assertTrue(tab.runs.isEmpty())
            }
            tap("发送")
            tap("取消")
            assertTrue(origin.requests.isEmpty())
            tap("发送")
            tap("发送新请求")
            waitText("响应正文")
            ui.waitUntil(5_000) { app.repeater.active?.sending == false }
            assertEquals(listOf("/live?page=2"), origin.requests.toList())
            ui.runOnIdle {
                assertEquals(session, app.viewedSession)
                val item = app.repeater.entries().single()
                assertEquals(record.str("ID"), item.timeline!!.source)
                assertEquals(1, item.timeline.rows.size)
                assertEquals("/live?page=2", item.row!!.str("Path"))
            }
            ui.onNodeWithContentDescription("关闭标签").performClick()
            waitText("1 次发送")
            ui.onNodeWithText("/live?page=2").assertExists()
            ui.onNodeWithText(path).assertDoesNotExist()
        }
    }

    @Test
    fun tabLimitsPreserveOtherEntriesAndEvictionClearsExcerpts() {
        seed((4..13).map { row(it, "/test$it", "response excerpt") })
        val source = app.viewedRows.map { Bridge.invoke("detail", "ID" to it.str("ID")) }
        val hits = TextQuery("response excerpt", "responseBody").search(session)
        sync {
            app.filter = RecordFilter(text = hits)
            val last = source.last()
            val state = app.repeater
            for (x in source.dropLast(1)) assertTrue(state.open(x))
            assertFalse(state.open(last))
            assertEquals(REPEATER_LIMIT, state.visibleTabs.size)
            assertEquals(REPEATER_LIMIT, state.entries().size)
            state.visibleTabs.toList().forEach { state.close(it) }
            assertEquals(REPEATER_LIMIT, state.entries().size)
            assertTrue(state.entries().none { it.row!!.str("ID") == last.str("ID") })
            assertTrue(state.open(source.first()))
            Bridge.invoke("delete", "Session" to session)
            app.refresh()
            assertTrue(state.visibleTabs.isEmpty())
            assertTrue(state.entries().isEmpty())
            assertNull(app.filter.text)
        }
    }

    @Test
    fun standaloneFormChangesAreDiscardedOnResetAndExit() {
        seed()
        for ((path, value) in listOf(pathA to "new + first", pathB to "second")) {
            tap(path)
            waitText("请求详情")
            tap("独立重放")
            val entry = ui.onAllNodesWithContentDescription("表单值")[0]
            entry.performScrollTo().assertTextContains("old value").performTextReplacement(value)
            Espresso.closeSoftKeyboard()
            entry.assertTextContains(value)
            tap("重置")
            entry.assertTextContains("old value")
            entry.performTextReplacement(value)
            Espresso.closeSoftKeyboard()
            Espresso.pressBack()
            waitText("请求详情")
            tap("独立重放")
            entry.performScrollTo().assertTextContains("old value")
            Espresso.pressBack()
            waitText("请求详情")
            ui.onNodeWithContentDescription("返回").performClick()
        }
        ui.runOnIdle {
            app.book.select(session)
            assertTrue(app.repeater.entries().isEmpty())
            assertEquals(3, app.rows.count { it.str("Session") == session })
        }
        for (i in 1..2) assertEquals("q=old+value&q=%2B&flag&empty=",
            localDetail(rowId(i)).getJSONObject("Request").body().text())
    }
}

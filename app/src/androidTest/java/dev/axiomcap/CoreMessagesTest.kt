package dev.axiomcap

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoreMessagesTest {
    private var calls = 0
    private val core = SnapshotMessages { op, args ->
        Bridge.invoke(op, "Read" to args).also { calls++ }
    }

    private fun message(text: String, type: String = "application/json", gzip: Boolean = false): Json {
        val headers = json("Content-Type" to JSONArray().put(type))
        var body = text.toByteArray()
        if (gzip) {
            headers.put("Content-Encoding", JSONArray().put("gzip"))
            body = transformBytes("gzip.encode", body)
        }
        return json("Headers" to headers, "Size" to body.size, "Body" to Base64.encodeToString(body, Base64.NO_WRAP))
    }

    @Test fun oneCallForParametersCookiesAndBothJsonTabs() {
        val request = message("q=one+two&q=%2B&flag&empty=&q=%E4%B8%AD", FORM_TYPE, gzip = true)
            .put("URL", "https://example.test/path?q=one+two&q=%2B&flag&flag=&=x#ignored?x=1")
        request.getJSONObject("Headers").put("Cookie", JSONArray().put("id=1; other=%2B").put("v=a=b"))
        val response = message("\uFEFF" + """{"a.b":[1,true,null,{}],"a":{"b":"a/b"},"id":99999999999999999999,"id":"four"}""", gzip = true)
        response.getJSONObject("Headers").put("Set-Cookie", JSONArray().put("id=2; Path=/").put("q=a+b; HttpOnly"))
        val actual = core.inspect(request, response)
        assertEquals(1, calls)
        assertEquals(inspectParameters(request, response), actual.groups)
        assertEquals(listOf("查询参数", "表单参数", "Cookie", "Set-Cookie"), actual.groups.map { it.title })
        assertEquals(listOf("one+two", "+", "", "", "x"), actual.groups[0].values.map { it.value })
        assertEquals("one two", actual.groups[1].values.first().value)
        assertEquals("q=%2B", actual.groups[1].values[1].raw)
        assertTrue(actual.groups[0].values[2].flag)
        assertFalse(actual.groups[0].values[3].flag)
        assertEquals(response.inspectJson(), actual.documents[2])
        val both = core.inspect(response, response)
        assertEquals(2, calls)
        assertEquals(both.documents[1], both.documents[2])
        assertEquals("four", both.documents[1]?.fields?.single { it.path == "id#2" }?.value)
        val partial = core.inspect(response.copy().put("Partial", true), null)
        assertTrue(partial.documents.getValue(1).fields.isEmpty())
        assertTrue(partial.documents.getValue(1).notice.contains("不完整"))
        assertEquals(3, calls)
    }

    @Test fun summaryComparesBytesBeforeFormattingAndPreservesUnknownDurations() {
        val a = message("a".repeat(1024)).put("Code", 503)
        val b = message("a".repeat(1025)).put("Code", 200)
        val left = json("Duration" to 910)
        val right = json("Duration" to 254)
        assertEquals(bytes(1024), bytes(1025))
        val result = core.compare(a, b, ComparePart.BODY, left to right)
        assertEquals(1, calls)
        assertEquals(-656L, result.durationDeltaMs)
        assertTrue(result.summary.all { it.changed })
        assertEquals(FieldDiff("响应大小", "1024 B", "1025 B"), result.formattedSummary().last())
        assertEquals(FieldDiff("耗时", "910 ms", "254 ms"), result.formattedSummary()[1])
        right.put("TimingMissing", true)
        val missing = core.compare(a, b, ComparePart.BODY, left to right)
        assertEquals(2, calls)
        assertNull(missing.durationDeltaMs)
        assertNull(missing.summary[1].b)
    }

    @Test fun rejectedOrTimedOutMessagesDoNotBypassTheCore() {
        for (reason in listOf("invalid_argument", "timeout")) {
            var attempts = 0
            val failing = SnapshotMessages { _, _ -> attempts++; error(reason) }
            val request = message("a")
            val response = message("b")
            val compare = assertThrows(IllegalStateException::class.java) {
                failing.compare(request, response, ComparePart.BODY)
            }
            val inspect = assertThrows(IllegalStateException::class.java) {
                failing.inspect(request, response)
            }
            assertEquals(reason, compare.message)
            assertEquals(reason, inspect.message)
            assertTrue(compare.messageReadError().contains("报文"))
            assertEquals(2, attempts)
        }
    }

    @Test fun frozenComparisonsMatchTheAndroidBaselineInOneCall() {
        fun verify(a: Json?, b: Json?, part: ComparePart = ComparePart.BODY) {
            val before = calls
            val actual = core.compare(a, b, part)
            assertEquals(before + 1, calls)
            assertEquals(compareMessages(a, b, part), actual)
        }
        val repeated = """{"a.b":1,"a":{"b":2},"id":99999999999999999999,"id":"four","url":"a/b","e":{},"list":[false,null,[]]}"""
        verify(message(repeated, gzip = true), message(repeated.replace("four", "five").replace("9999,", "9998,")))
        verify(message("a\nb\nc"), message("a\ninserted\nb\nc"))
        verify(message("\u0000a"), message("\u0000bc"))
        verify(null, message("test"))
        verify(null, null)
        verify(message("").put("Size", 500), message(""))
        verify(message("").put("Partial", true), null, ComparePart.BYTES)
        verify(message(""), null, ComparePart.BYTES)
        verify(message("a".repeat(16384)), message("a".repeat(16384) + "x"))
        verify(message("{}".repeat(2)), message("{}"))
        verify(message("{}").put("Partial", true), message("{}"))
        val over = "[" + "1,".repeat(600)
        verify(message(over + "2]"), message(over + "3]"))
        for (count in listOf(1, 80, 500, 2000)) {
            val raw = "x=1&".repeat(count)
            verify(message(raw + "q=1", FORM_TYPE).put("URL", "/path?q=a+b&flag"),
                message(raw + "q=2", FORM_TYPE).put("URL", "/path?q=a+b&flag="), ComparePart.PARAMETERS)
        }
        fun headers(last: String) = json(
            "Headers" to json("X-Tag" to JSONArray().put("first").put("second"), "x-tag" to JSONArray().put(last)),
            "Trailers" to json("X-Tag" to JSONArray().put(last)))
        verify(headers("one"), headers("two"), ComparePart.HEADERS)
    }
}

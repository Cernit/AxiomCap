package dev.axiomcap

import org.junit.Assert.*
import org.junit.Test

class RepeaterRequestTest : LocalizedTest() {
    private val version = "HTTP/1.1"

    @Test fun decodedRequestPreservesTargetRepeatedFieldsAndBodyBytes() {
        val r = RepeaterRequest("POST", "https://[::1]:8080/a%2Fb?x=1&x=2&flag&empty=",
            "X-Demo: a:b\nX-Demo: c\nContent-Type: text/plain", " 字\r\n\r\n尾 \n")
        assertEquals(r, parseRepeaterRequest(r.raw(version), "https", version))
        val raw = "POST /test HTTP/1.1\r\nHost: localhost:8000\r\nContent-Length: 1\r\n" +
            "Connection: close\r\nTransfer-Encoding: chunked\r\nX-Test: 1\r\nX-Test: 2\r\n\r\n" + r.body
        assertEquals(RepeaterRequest("POST", "http://localhost:8000/test", "X-Test: 1\nX-Test: 2", r.body),
            parseRepeaterRequest(raw, "http", version))
    }

    @Test fun hostAndAbsoluteTargetMustAgree() {
        val r = RepeaterRequest("GET", "https://example.test/?q=%2B")
        assertEquals(r, parseRepeaterRequest("GET https://example.test/?q=%2B HTTP/2\n\n", "http", "HTTP/2"))
        assertEquals(r, parseRepeaterRequest("GET /?q=%2B HTTP/2\nhOsT: example.test\n\n", "https", "HTTP/2"))
        assertEquals("/?q=1", RepeaterRequest(url = "https://site.test?q=1").path)
        assertEquals("GET / HTTP/1.1\nHost: site.test\n\n", RepeaterRequest(url = "http://site.test",
            headers = "Host: ignored\ncontent-Length: 999").raw(version))
    }

    @Test fun incompleteOrAmbiguousRawInputCannotReplaceAnEdit() {
        for (text in listOf("GET / HTTP/1.1\nHost: a\n", "GET / HTTP/1.1\n\n",
            "POST / HTTP/1.1\nHost: a\nHost: b\n\n", "GET http://a/x HTTP/1.1\nHost: b\n\n",
            "GET / HTTP/1.1\nHost: a\nbad\n\n", "GET / HTTP/1.1\nHost: a\n value: b\n\n",
            "GET / HTTP/1.1\nHost: a/x\n\n", "GET / HTTP/1.1\nHost: a\rB: x\n\n",
            "GET /a#ignored HTTP/1.1\nHost: a\n\n", "GET http:///path HTTP/1.1\n\n",
            "GET http://user@example.test/ HTTP/1.1\n\n",
            RepeaterRequest(url = "http://example.test", headers = "Host").raw(version),
            "GET / HTTP/3\nHost: a\n\n", "GET / HTTP/1.1\nHost: a\n\n\u0000")) {
            assertThrows(IllegalArgumentException::class.java) { parseRepeaterRequest(text, "http", version) }
        }
    }

    @Test fun unchangedRawViewPreservesOriginalSpellingAndIncompleteChangesStayInTheirTab() {
        val source = RepeaterRequest(url = "http://127.0.0.1:8080?", headers = "X-Test: first\r\nX-Test: second\r\n")
        val tab = RepeaterTab(1, null, version, source, source)
        tab.select(RequestPart.RAW)
        assertEquals(source, tab.current())
        tab.select(RequestPart.HEADERS)
        assertEquals(source, tab.request)
        assertFalse(tab.hasUnsentEdits)
        tab.select(RequestPart.RAW)
        tab.editRaw("GET /unfinished")
        tab.select(RequestPart.BODY)
        assertEquals(RequestPart.RAW, tab.part)
        assertTrue(tab.issue.isNotEmpty())
        val other = tab.copyAs(2)
        assertTrue(other.hasUnsentEdits)
        assertEquals("GET /unfinished", other.raw)
        tab.reset()
        assertFalse(tab.hasUnsentEdits)
        assertEquals(source, tab.request)
        assertNull(tab.raw)
        assertEquals("GET /unfinished", other.raw)
        other.editRaw("GET /updated HTTP/1.1\nHost: 127.0.0.1:8080\n\n")
        other.select(RequestPart.PARAMETERS)
        assertEquals("http://127.0.0.1:8080/updated", other.request.url)
        assertEquals(source, tab.request)
    }

    @Test fun externalTabsAllowEditingOriginAndHeadersAndCopyWithoutHistory() {
        val source = RepeaterRequest("POST", "https://example.test/items", "Cookie: sid=1\nAuthorization: Bearer a", "old")
        val ref = RepeaterSource("session", "initial")
        val tab = RepeaterTab(1, ref, version, source, source, history = listOf("initial", "next"))
        val other = RepeaterRequest("PUT", "https://other.example.test:8443/items", "Cookie: sid=2", "new")
        tab.show(0)
        assertEquals("initial", tab.displayId)
        tab.edit(other)
        assertEquals(other, tab.current())
        assertEquals(1, tab.revision)
        assertTrue(tab.hasUnsentEdits)
        tab.select(RequestPart.RAW)
        assertEquals(RequestPart.RAW, tab.part)
        val copy = tab.copyAs(2)
        assertEquals(other, copy.current())
        assertTrue(copy.runs.isEmpty())
        assertEquals(ref, copy.source)
        assertTrue(copy.hasUnsentEdits)
        tab.reset()
        assertEquals(source, tab.current())
        assertFalse(tab.hasUnsentEdits)
    }

    @Test fun byteLimitRejectsOversizePastesWithoutLosingPreviousText() {
        val r = RepeaterRequest(url = "http://127.0.0.1/")
        val tab = RepeaterTab(1, null, version, r, r)
        val limit = 256 * 1024
        val body = "a".repeat(limit - r.method.length - r.url.length)
        tab.select(RequestPart.BODY)
        assertTrue(tab.acceptsCode(body))
        assertFalse(tab.acceptsCode(body + "a"))
        tab.edit(r.copy(body = body))
        assertEquals(body, tab.current().body)
        tab.edit(r.copy(body = body + "a"))
        assertTrue(tab.issue.contains("256 KiB"))
        assertEquals(body, tab.current().body)
        tab.select(RequestPart.RAW)
        assertEquals(RequestPart.BODY, tab.part)
        assertNull(tab.raw)
        tab.reset()
        tab.select(RequestPart.RAW)
        val text = "字".repeat(limit / 3) + "x"
        assertEquals(limit, text.toByteArray().size)
        assertTrue(tab.acceptsCode(text))
        assertFalse(tab.acceptsCode(text + "字"))
        tab.editRaw(text)
        val revision = tab.revision
        tab.editRaw(text + "字")
        assertEquals(text, tab.raw)
        assertEquals(revision, tab.revision)
        assertTrue(tab.issue.contains("256 KiB"))
    }
}

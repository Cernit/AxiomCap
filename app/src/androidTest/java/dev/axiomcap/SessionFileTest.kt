package dev.axiomcap

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

// Use the same preview, operation token and destination callback as the picker.
internal fun CapApp.exportFixture(request: Json): Pair<ByteArray, Json> {
    val report = Bridge.invoke("sessionExportPreview", "Path" to recordings.root, "Action" to "selection", "Read" to request)
    val target = File.createTempFile("copy", null, cacheDir)
    try {
        Bridge.exportDocument(report.getString("operationId"), Uri.fromFile(target), recordings.root, "selection", request)
        assertEquals(report.getLong("bytes"), target.length())
        return target.readBytes() to report
    } finally {
        target.delete()
    }
}

// Supply a local destination for the system picker and read what the app actually wrote.
internal fun captureDocument(mime: String, save: (File) -> Unit): ByteArray {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val target = File.createTempFile("export", null, instrumentation.targetContext.cacheDir)
    val filter = IntentFilter(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        addDataType(mime)
    }
    val result = Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(target)))
    val picker = instrumentation.addMonitor(filter, result, true)
    try {
        save(target)
        assertEquals(1, picker.hits)
        return target.readBytes()
    } finally {
        instrumentation.removeMonitor(picker)
        target.delete()
    }
}

internal class ExportedSession(val data: ByteArray, report: Json) {
    val count = report.getInt("Count")
    val partial = report.optInt("partial")
    val marks = report.getInt("Marks")
    val comments = report.getInt("Comments") + marks
}

// Exercise the same saved-session preview and digest-bound writer as the UI.
internal fun exportCopy(
    source: ByteArray, includeComments: Boolean = true,
    selectedIds: List<String>? = null, includeQuery: Boolean = true, includeBodies: Boolean = true,
): ExportedSession {
    val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp
    val archive = Json(String(source))
    // Synthetic rows may use short IDs or refer to a session still open in the UI.
    val session = fixtureId()
    val rows = archive.getJSONArray("Rows").objects()
    val ids = rows.associate { it.getString("ID") to fixtureId() }
    for (row in rows) {
        row.put("Session", session).put("ID", ids.getValue(row.str("ID")))
        ids[row.str("Parent")]?.let { row.put("Parent", it) }
    }
    app.openFixture(archive, persist = true)
    try {
        val request = json("sessionId" to session, "format" to "json", "wholeSource" to (selectedIds == null),
            "recordIds" to selectedIds?.let { JSONArray(it.map { id -> ids[id] ?: id }) },
            "includeQuery" to includeQuery, "includeBodies" to includeBodies, "includeComments" to includeComments)
        val (data, report) = app.exportFixture(request)
        return ExportedSession(data, report)
    } finally {
        deleteFixture(app.recordings.root, session)
    }
}

// The first response ends in "xyz" and is outside the restored working set.
// Keep both this fixture and the re-exported document off the JVM heap.
internal fun writeLargeSession(file: File): Int {
    val block = "YWJj".repeat(16384)
    val size = 520 * 3 * 16384 + 3
    file.bufferedWriter().use { out ->
        out.write("""{"Version":1,"Rows":[{"Session":"s","ID":"first","At":1,"Protocol":"HTTPS","State":"已完成","Response":{"Code":200,"Size":$size,"Body":"""")
        repeat(520) { out.write(block) }
        out.write("""eHl6"}}""")
        repeat(519) { i -> out.write(""",{"Session":"s","ID":"r$i","At":${i + 2},"Protocol":"TCP"}""") }
        out.write("]}")
    }
    return size
}

@RunWith(AndroidJUnit4::class)
class SessionFileTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp
    private val sessions = mutableSetOf<String>()

    @After fun clean() {
        sessions.forEach { deleteFixture(app.recordings.root, it) }
    }

    private fun read(data: ByteArray, suffix: String): Json {
        val file = File.createTempFile("axiom", suffix, app.cacheDir)
        try {
            file.writeBytes(data)
            val uri = Uri.fromFile(file)
            val preview = app.readSessionFile(SessionFormat.JSON, uri)
            assertEquals(data.size, preview.getInt("Bytes"))
            assertTrue(preview.str("Session").isEmpty())
            assertFalse(preview.has("Moments"))
            return app.readSessionFile(SessionFormat.JSON, uri, preview).also {
                sessions += it.getString("Session")
                assertEquals(preview.getInt("Count"), it.getInt("Count"))
            }
        } finally {
            file.delete()
        }
    }

    @Test fun exportRechecksBeforeOpeningTheDestinationAndNeverRewritesOnRetry() {
        val session = read(app.assets.open("samples/netlab.axcap").use { it.readBytes() }, ".axcap").str("Session")
        val root = app.recordings.root
        val rows = Bridge.invoke("archive", "Session" to session).getJSONArray("Rows").objects()
        val ids = listOf(rows[2].str("ID"), rows[1].str("ID"))
        val request = json("sessionId" to session, "format" to "json", "recordIds" to JSONArray(ids),
            "includeBodies" to true, "includeComments" to true)
        fun preview() = Bridge.invoke("sessionExportPreview", "Path" to root, "Action" to "selection", "Read" to request)
        val file = File.createTempFile("target", ".axcap", app.cacheDir)
        fun save(operation: String) = Bridge.exportDocument(operation, Uri.fromFile(file), root, "selection", request)
        try {
            file.writeText("preserve existing content")
            val stale = preview().getString("operationId")
            kotlinx.coroutines.runBlocking { annotateSelection(session, listOf(localDetail(ids[0])), "red", "updated") }
            assertEquals("revision_conflict", runCatching { save(stale) }.exceptionOrNull()?.message)
            assertEquals("preserve existing content", file.readText())
            assertEquals("failed", localOperation(stale).str("state"))
            val approval = preview()
            val operation = approval.getString("operationId")
            assertEquals(0, approval.optInt("Marks"))
            assertEquals("pending", localOperation(operation).str("state"))
            assertEquals("succeeded", save(operation).str("state"))
            val exported = Json(file.readText()).getJSONArray("Rows").objects()
            assertEquals(ids, exported.map { it.str("ID") })
            assertEquals("updated", exported.first().str("Comment"))
            file.writeText("written after export")
            assertEquals("succeeded", save(operation).str("state"))
            assertEquals("written after export", file.readText())
            assertEquals("succeeded", localOperation(operation).str("state"))
        } finally {
            file.delete()
        }
    }

    @Test fun savedJsonReopensAndStreamsTheConfirmedSession() {
        val sample = app.assets.open("samples/netlab.axcap").use { it.readBytes() }
        val session = read(sample, ".axcap").getString("Session")
        val root = app.recordings.root
        Bridge.invoke("delete", "Session" to session)
        val opened = Bridge.invoke("recordOpen", "Path" to root, "Session" to session)
        assertEquals(7, opened.getInt("Count"))
        assertEquals(listOf("查看库存", "订阅库存变化"), opened.moments().map { it.label })
        val (data, report) = app.exportFixture(json("sessionId" to session, "format" to "json", "wholeSource" to true,
            "includeComments" to true, "includeBodies" to true))
        assertEquals(2, report.getInt("Marks"))
        val restored = read(data, ".axcap")
        assertNotEquals(session, restored.str("Session"))
        assertEquals(7, restored.getInt("Count"))
        assertEquals(2, restored.getInt("Messages"))
        assertEquals(1, restored.getInt("Modified"))
        assertEquals(2, restored.getInt("MomentCount"))
        assertFalse(restored.getJSONObject("Export").has("MaskedHeaders"))
    }

    @Test fun oldJsonAndBothNativeExtensionsRoundTripWithoutLosingContent() {
        val sample = app.assets.open("samples/netlab.axcap").use { it.readBytes() }
        val first = read(sample, ".axcap")
        val source = Bridge.bytes("archive", "Session" to first.getString("Session"))
        val original = Json(String(source))
        assertFalse(original.has("Format"))
        val old = read(source, ".json")
        assertEquals(7, old.getInt("Count"))
        val ids = original.getJSONArray("Rows").objects().map { it.str("ID") }
        val copy = exportCopy(source)
        assertEquals(2, copy.marks)
        for (suffix in listOf(".axcap", ".json")) {
            val result = read(copy.data, suffix)
            val saved = Bridge.invoke("archive", "Session" to result.getString("Session"))
            val rows = saved.getJSONArray("Rows").objects()
            assertEquals(7, rows.size)
            assertTrue(rows.none { it.str("ID") in ids || it.optBoolean("CanReplay") || it.ticket() })
            assertEquals(0, result.getInt("Partial"))
            assertEquals(2, result.getInt("Messages"))
            assertEquals(first.moments().map { it.label }, saved.moments().map { it.label })
            assertEquals("A", rows.first().getJSONObject("DNS").str("Type"))
            assertTrue(rows[1].getJSONObject("Response").body().decodeToString().contains("\"stock\":12"))
            assertTrue(rows[1].getJSONObject("Delivered").body().decodeToString().contains("\"stock\":9"))
            assertEquals("purple", rows[1].str("Highlight"))
            assertTrue(rows[1].str("Comment").isNotEmpty())
            assertArrayEquals(original.getJSONArray("Rows").getJSONObject(3).getJSONObject("Request").body(),
                rows[3].getJSONObject("Request").body())
            assertEquals(2, rows.last().getJSONArray("Messages").length())
        }
        assertEquals(4, sessions.size)
    }

    @Test fun scopedCopiesPreserveHeadersAndOmitUncheckedContent() {
        val sample = app.assets.open("samples/netlab.axcap").use { it.readBytes() }
        val archive = Json(String(sample))
        val sourceRows = archive.getJSONArray("Rows").objects()
        sourceRows[1].getJSONObject("Request").getJSONObject("Headers")
            .put("Authorization", org.json.JSONArray().put("sample-credential"))
        val source = archive.toString().toByteArray()
        val copy = exportCopy(source, includeQuery = false, includeBodies = false, includeComments = false)
        val result = read(copy.data, ".axcap")
        assertTrue(result.optInt("Partial") > 0)
        assertFalse(result.getJSONObject("Export").optBoolean("IncludeBodies"))
        val restored = String(Bridge.bytes("archive", "Session" to result.getString("Session")))
        for (value in listOf("查看库存", "run=before", "192.0.2.42", "\"Messages\":", "改写前 Lime")) {
            assertFalse(value, restored.contains(value))
        }
        val row = Json(restored).getJSONArray("Rows").getJSONObject(1)
        assertEquals("sample-credential", row.getJSONObject("Request").getJSONObject("Headers").getJSONArray("Authorization").getString(0))
        assertTrue(row.getJSONObject("Delivered").optBoolean("Partial"))
        assertTrue(row.getJSONObject("Delivered").body().isEmpty())
        val scoped = exportCopy(source, selectedIds = listOf(sourceRows[1].str("ID")))
        val one = read(scoped.data, ".json")
        assertEquals(1, one.getInt("Count"))
        assertEquals(1, one.getInt("Comments"))
        assertTrue(one.moments().isEmpty())
    }

    @Test fun largeDocumentRoundTripsBeyondTheCacheAndBodyPreview() {
        val root = app.recordings.root
        val original = File.createTempFile("large", ".axcap", app.cacheDir)
        val copy = File.createTempFile("copy", ".axcap", app.cacheDir)
        try {
            val size = writeLargeSession(original)
            fun reopen(file: File): String {
                assertTrue(file.length() > (32L shl 20))
                val uri = Uri.fromFile(file)
                val preview = app.readSessionFile(SessionFormat.JSON, uri)
                assertEquals(520, preview.getInt("Count"))
                assertEquals(500, preview.getInt("Cached"))
                assertEquals(0, preview.getInt("Partial"))
                val id = app.readSessionFile(SessionFormat.JSON, uri, preview).getString("Session")
                sessions += id
                assertEquals(500, Bridge.invoke("archive", "Session" to id).getJSONArray("Rows").length())
                Bridge.invoke("delete", "Session" to id)
                assertEquals(520, Bridge.invoke("recordOpen", "Path" to root, "Session" to id).getInt("Count"))
                val page = Bridge.invoke("recordPage", "Path" to root, "Session" to id, "Rev" to 519)
                val first = page.getJSONArray("Rows").getJSONObject(0)
                val tail = Bridge.invoke("recordSlice", "Path" to root, "Session" to id, "ID" to first.str("ID"),
                    "Rev" to first.getLong("Offset"), "Action" to "res", "Offset" to size - 3)
                assertEquals(size, tail.getInt("Bytes"))
                assertEquals("eHl6", tail.getString("Data"))
                return id
            }
            val id = reopen(original)
            val request = json("sessionId" to id, "format" to "json", "wholeSource" to true, "includeBodies" to true)
            val report = Bridge.invoke("sessionExportPreview", "Path" to root, "Action" to "selection", "Read" to request)
            Bridge.exportDocument(report.getString("operationId"), Uri.fromFile(copy), root, "selection", request)
            assertEquals(report.getLong("bytes"), copy.length())
            assertNotEquals(id, reopen(copy))
        } finally {
            original.delete()
            copy.delete()
        }
    }

    @Test fun replacingPreviewedFileRequiresNewConfirmation() {
        val file = File.createTempFile("axiom", ".json", app.cacheDir)
        try {
            val uri = Uri.fromFile(file)
            file.writeBytes(app.assets.open("samples/netlab.axcap").use { it.readBytes() })
            val preview = app.readSessionFile(SessionFormat.JSON, uri)
            val rev = Bridge.invoke("snapshot", "Rev" to 0).getLong("Rev")
            file.appendText(" ")
            assertThrows(IllegalStateException::class.java) { app.readSessionFile(SessionFormat.JSON, uri, preview) }
            assertThrows(IllegalStateException::class.java) { app.readSessionFile(SessionFormat.HAR, uri) }
            file.writeBytes(app.assets.open("samples/shop.har").use { it.readBytes() })
            assertThrows(IllegalStateException::class.java) { app.readSessionFile(SessionFormat.JSON, uri) }
            assertEquals(rev, Bridge.invoke("snapshot", "Rev" to 0).getLong("Rev"))
        } finally {
            file.delete()
        }
    }
}

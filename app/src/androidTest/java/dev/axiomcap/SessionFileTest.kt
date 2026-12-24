package dev.axiomcap

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

// Legacy codec fixtures use the in-memory encoder directly.
internal fun sessionBytes(format: SessionFormat, args: Json): ByteArray {
    val bytes = Bridge.bytes("export" + format.name, "Session" to args.str("Session"),
        "Path" to args.str("Path"), format.name to args.getJSONObject(format.name))
    // Only errors are parsed on the Android heap. A successful response is
    // the exact byte sequence confirmed by the preview digest.
    if (String(bytes, 0, minOf(9, bytes.size)) == "{\"Error\":") error(Json(String(bytes)).str("Error"))
    check(bytes.isNotEmpty()) { "无法生成 ${format.name} 文件" }
    return bytes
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

// Tests own their fixtures. The production UI always supplies a reviewed operation.
internal fun CapApp.remove(id: String) = work {
    recordings.read("recordDelete", id)
    forgetSession(id)
}

internal class ExportedSession(val data: ByteArray, report: Json) {
    val count = report.getInt("Count")
    val partial = report.getInt("Partial")
    val marks = report.getInt("Marks")
    val comments = report.getInt("Comments") + marks
}

// Exercise the same saved-session preview and digest-bound writer as the UI.
internal fun exportCopy(
    source: ByteArray, includeComments: Boolean = true,
    selectedIds: List<String>? = null, includeQuery: Boolean = true, includeBodies: Boolean = true,
): ExportedSession {
    val session = Json(String(source)).getJSONArray("Rows").getJSONObject(0).getString("Session")
    val file = File.createTempFile("archive", ".json", InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
    try {
        file.writeBytes(source)
        val options = json("IDs" to selectedIds?.let { JSONArray(it) },
            "IncludeQuery" to includeQuery, "IncludeBodies" to includeBodies, "IncludeComments" to includeComments)
        val report = Bridge.invoke("previewJSON", "Session" to session, "Path" to file.path, "JSON" to options)
        val args = json("Session" to session, "Path" to file.path, "JSON" to options.put("Digest", report.getString("Digest")))
        val data = sessionBytes(SessionFormat.JSON, args)
        assertEquals(report.getInt("Bytes"), data.size)
        assertArrayEquals(source, file.readBytes())
        return ExportedSession(data, report)
    } finally {
        file.delete()
    }
}

@RunWith(AndroidJUnit4::class)
class SessionFileTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp
    private val sessions = mutableSetOf<String>()

    @After fun clean() {
        sessions.forEach { Bridge.invoke("recordDelete", "Session" to it, "Path" to app.recordings.root) }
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
        val options = json("IncludeComments" to true, "IncludeBodies" to true)
        val report = Bridge.invoke("previewJSON", "Session" to session, "Path" to root, "JSON" to options)
        assertEquals(2, report.getInt("Marks"))
        val file = File.createTempFile("history", ".axcap", app.cacheDir)
        try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_WRITE_ONLY).use {
                Bridge.invoke("exportJSON", "Session" to session, "Path" to root,
                    "JSON" to options.put("Digest", report.getString("Digest")), "FD" to it.detachFd())
            }
            assertEquals(report.getLong("Bytes"), file.length())
            val restored = read(file.readBytes(), ".axcap")
            assertNotEquals(session, restored.str("Session"))
            assertEquals(7, restored.getInt("Count"))
            assertEquals(2, restored.getInt("Messages"))
            assertEquals(1, restored.getInt("Modified"))
            assertEquals(2, restored.getInt("MomentCount"))
            assertFalse(restored.getJSONObject("Export").has("MaskedHeaders"))
        } finally {
            file.delete()
        }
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
        val copy = exportCopy(source, selectedIds = ids.reversed())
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

package dev.axiomcap

import android.os.StatFs
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

// Dedicated test store. No Activity, VPN, external traffic or changes to the
// installed app's actual recording directory and schema library are required.
@RunWith(AndroidJUnit4::class)
class CoreMutationsTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp
    private lateinit var root: File
    private lateinit var schemas: File
    private val sessions = mutableSetOf<String>()
    private val pc = RemoteComputer()
    private var port = 0
    private fun operation() = UUID.randomUUID().toString()
    private fun call(op: String, body: Json = json(), status: Int = 200) = pc.post(port, op, body, status)

    @Before fun start() {
        check(!app.running && Bridge.invoke("remoteStatus").getInt("port") == 0)
        root = File(app.cacheDir, operation()).apply { mkdir() }
        schemas = File(root, "types").apply { mkdir() }
        port = startTestRemote(app, root.path, schemas.path)
        pc.pair(port)
    }

    @After fun stop() {
        pc.revoke()
        if (port != 0) Bridge.invoke("remoteStop")
        if (::root.isInitialized) {
            sessions.forEach { deleteFixture(root.path, it) }
            root.deleteRecursively()
        }
    }

    private fun checkOperations(vararg actions: String) {
        val ops = call("capabilities").getJSONArray("operations").strings()
        assertTrue(ops.containsAll(actions.toList()))
        assertTrue("operations_get" in ops)
        assertTrue("capture_status" in ops)
    }

    private fun seed(): String {
        val data = app.assets.open("samples/shop.har").use { it.readBytes() }.pluginData()
        val session = importFixture(root.path, "har", data).getString("sessionId")
        sessions += session
        return session
    }

    private fun awaitResult(expected: String) =
        pc.await(port, "operations_get", json("operationId" to expected)) { it.str("state") !in setOf("preparing", "pending", "executing") }

    private fun stage(name: String, data: ByteArray): String {
        val upload = operation()
        var file = ""
        var offset = 0
        while (offset < data.size) {
            val chunk = data.copyOfRange(offset, minOf(data.size, offset + 2048))
            val r = call("files_stage", json("uploadId" to upload, "name" to name, "size" to data.size,
                "offset" to offset, "data" to chunk.pluginData()))
            file = r.getString("fileId")
            offset += chunk.size
            assertEquals(offset, r.getInt("next"))
        }
        return file
    }

    @Test fun annotationsAreAtomicAndFrozenAcrossJNIAndHTTP() {
        val session = seed()
        checkOperations("records_annotate")
        val query = json("source" to "workingSet", "sessionId" to session, "limit" to 2)
        val rows = call("records_list", query).getJSONArray("items").objects()
        val targets = rows.map { json("recordId" to it.getJSONObject("ref").str("recordId"), "revision" to it.str("revision")) }
        val frozen = targets.map { localDetail(it.str("recordId")) }
        val request = json("source" to "workingSet", "sessionId" to session, "instanceId" to rows.first().getJSONObject("ref").str("instanceId"),
            "targets" to JSONArray(targets), "operationId" to operation(), "highlight" to "purple")
        val one = request.copy().put("operationId", operation()).put("targets", JSONArray().put(targets.last()))
            .put("comment", "仅测试 🧪").put("highlight", "blue")
        assertEquals(1, call("records_annotate", one).getInt("changed"))
        assertEquals("revision_conflict", call("records_annotate", request, 409).str("error"))
        assertTrue(runCatching { runBlocking { annotateSelection(session, frozen, "red") } }.isFailure)
        assertEquals(frozen[0].str("Highlight"), localDetail(frozen[0].str("ID")).str("Highlight"))
        val latest = frozen.map { localDetail(it.str("ID")) }
        assertEquals(2, runBlocking { annotateSelection(session, latest, "purple") })
        assertEquals(1, call("records_annotate", one).getInt("changed"))
        val saved = call("records_get", json("source" to "closedHistory", "ref" to rows.last().getJSONObject("ref")))
        assertEquals("purple", saved.getJSONObject("annotation").str("highlight"))
        assertEquals("仅测试 🧪", saved.getJSONObject("annotation").str("comment"))
        assertFalse(Bridge.invoke("remoteStatus").toString().contains("仅测试"))
    }

    @Test fun fileExchangeAndDeleteRunWithoutFurtherPhoneInteraction() {
        val session = seed()
        checkOperations("session_export", "session_import", "session_delete")
        val ref = stage("shop.har", app.assets.open("samples/shop.har").use { it.readBytes() })
        val request = json("operationId" to operation(), "fileId" to ref)
        assertEquals("pending", call("session_import", request).str("state"))
        val imported = awaitResult(request.str("operationId")).getString("sessionId")
        sessions += imported
        assertEquals(imported, call("session_import", request).getString("sessionId"))
        call("records_list", json("sessionId" to imported, "source" to "workingSet"))
        val page = call("records_list", json("sessionId" to session, "source" to "closedHistory", "limit" to 1))
        val row = page.getJSONArray("items").getJSONObject(0).getJSONObject("ref")
        val target = json("instanceId" to row.str("instanceId"), "sessionId" to session, "operationId" to operation())
        val export = target.copy().put("version", page.str("version")).put("source", "closedHistory").put("format", "har")
            .put("recordIds", JSONArray().put(row.str("recordId")))
        assertEquals(1, call("session_export", export).getInt("count"))
        val file = awaitResult(export.str("operationId")).getString("fileId")
        val data = call("files_read", json("fileId" to file, "offset" to 0)).getString("data")
        assertEquals(1, Json(String(Base64.decode(data, Base64.DEFAULT))).getJSONObject("log").getJSONArray("entries").length())
        val deletion = target.copy().put("operationId", operation())
        val preview = Bridge.invoke("sessionDeletePreview", "Session" to session, "Path" to root.path)
        runBlocking { annotateSelection(session, listOf(localDetail(row.str("recordId"))), "blue", "已变更") }
        assertEquals("revision_conflict", runCatching {
            Bridge.invoke("sessionDelete", "Path" to root.path, "Session" to session, "Token" to preview.getString("operationId"))
        }.exceptionOrNull()?.message)
        deletion.put("operationId", operation())
        call("session_delete", deletion)
        assertEquals("succeeded", awaitResult(deletion.str("operationId")).str("state"))
        assertFalse(File(root, session).exists())
        assertTrue(File(root, imported).exists())
        assertEquals("succeeded", call("session_delete", deletion).str("state"))
    }

    @Test fun pairedUploadChecksTheDeclaredSizeBeforeWritingTheFirstByte() {
        val limit = 8L shl 30
        fun firstByte(name: String, size: Long, status: Int) = call("files_stage",
            json("uploadId" to operation(), "name" to name, "size" to size, "offset" to 0, "data" to "YQ=="), status)
        for ((name, maximum) in listOf("session.axcap" to limit, "session.json" to limit,
            "session.HAR" to (512L shl 20), "sample.http" to (1L shl 20))) {
            assertEquals("invalid_argument", firstByte(name, maximum + 1, 400).str("error"))
        }
        // Exercise 64-bit sizes without creating a multi-GiB fixture on the device.
        // Leave margin for the system to consume space while this test runs.
        val available = StatFs(root.path).availableBytes
        if (available < limit) {
            assertEquals("storage_low", firstByte("session.axcap", limit, 422).str("error"))
        }
        val size = minOf(limit, available - (256L shl 20))
        if (size > 0) {
            val receipt = firstByte("session.axcap", size, 200)
            assertEquals(size, receipt.getLong("size"))
            assertEquals(1L, receipt.getLong("next"))
            assertTrue(receipt.getLong("expiresMs") > System.currentTimeMillis() + 29 * 60_000L)
            if (size == limit) assertEquals("busy", firstByte("second.har", 1, 429).str("error"))
        }
    }

    @Test fun largePairedSessionRoundTripsBeyondTheWorkingSet() {
        val original = File(root, "test.axcap")
        val bodySize = writeLargeSession(original)
        fun run(action: String, args: Json): Json {
            val id = operation()
            call(action, args.put("operationId", id))
            val reply = awaitResult(id)
            assertEquals(reply.toString(), "succeeded", reply.str("state"))
            assertEquals(520, reply.getInt("count"))
            return reply
        }
        fun upload(size: Long, read: (Long) -> String): String {
            assertTrue(size > (32L shl 20))
            val id = operation()
            var offset = 0L
            var file = ""
            while (offset < size) {
                val data = read(offset)
                val reply = call("files_stage", json("uploadId" to id, "size" to size, "name" to "test.axcap",
                    "offset" to offset, "data" to data))
                val next = reply.getLong("next")
                assertTrue(next in (offset + 1)..size)
                offset = next
                file = reply.getString("fileId")
            }
            return file
        }
        fun load(file: String): String {
            val session = run("session_import", json("fileId" to file)).getString("sessionId")
            sessions += session
            assertEquals(500, Bridge.invoke("archive", "Session" to session).getJSONArray("Rows").length())
            val page = Bridge.invoke("recordPage", "Path" to root.path, "Session" to session, "Rev" to 519)
            val first = page.getJSONArray("Rows").getJSONObject(0)
            val tail = Bridge.invoke("recordSlice", "Path" to root.path, "Session" to session, "ID" to first.str("ID"),
                "Rev" to first.getLong("Offset"), "Action" to "res", "Offset" to bodySize - 3)
            assertEquals("eHl6", tail.getString("Data"))
            return session
        }
        val file = original.inputStream().use { input ->
            val chunk = ByteArray(192 * 1024)
            upload(original.length()) {
                val n = input.read(chunk)
                check(n > 0)
                Base64.encodeToString(chunk, 0, n, Base64.NO_WRAP)
            }
        }
        val session = load(file)
        val page = call("records_list", json("sessionId" to session, "source" to "closedHistory", "limit" to 1))
        val ref = page.getJSONArray("items").getJSONObject(0).getJSONObject("ref")
        val export = run("session_export", json("instanceId" to ref.str("instanceId"), "sessionId" to session,
            "version" to page.str("version"), "source" to "closedHistory", "format" to "json",
            "wholeSource" to true, "includeBodies" to true))
        val second = upload(export.getJSONObject("preview").getLong("bytes")) { offset ->
            call("files_read", json("fileId" to export.getString("fileId"), "offset" to offset)).getString("data")
        }
        assertNotEquals(session, load(second))
    }

    @Test fun schemaChangesRecheckTheCatalog() {
        checkOperations("schema_list", "schema_import", "schema_select", "schema_remove")
        val previous = call("schema_list").getString("revision")
        val id = stage("shop.proto", """syntax="proto3";message Shop { string name=1; }""".toByteArray())
        val request = json("operationId" to operation(), "fileIds" to JSONArray().put(id), "expectedRevision" to previous)
        call("schema_import", request)
        assertEquals("succeeded", awaitResult(request.getString("operationId")).str("state"))
        val catalog = call("schema_list")
        val active = catalog.getString("active")
        val select = json("expectedRevision" to previous, "operationId" to operation(), "groupId" to "")
        call("schema_select", select, 409)
        select.put("expectedRevision", catalog.str("revision")).put("operationId", operation())
        call("schema_select", select)
        val changed = awaitResult(select.str("operationId"))
        val remove = json("operationId" to operation(), "expectedRevision" to changed.getString("revision"), "groupId" to active)
        call("schema_remove", remove)
        assertEquals("succeeded", awaitResult(remove.str("operationId")).str("state"))
        assertEquals(0, call("schema_list").getJSONArray("groups").length())
    }

    @Test fun phonePreviewBindsTheEditAndSeparatesReceiptsFromTheWeb() {
        LocalOrigin().use { origin ->
            val raw = "GET /items?page=1 HTTP/1.1\r\nHost: 127.0.0.1:${origin.port}\r\n\r\n".toByteArray().pluginData()
            val preview = Bridge.invoke("sessionImportPreview", "Path" to root.path, "Action" to "http", "Data" to raw)
            val result = Bridge.invoke("sessionImport", "Path" to root.path, "Action" to "http", "Data" to raw,
                "Token" to preview.str("operationId"))
            sessions += result.getString("sessionId")
            val row = localDetail(result.getString("recordId"))
            checkOperations("records_replay")
            val url = "http://127.0.0.1:${origin.port}/items?page=2"
            val draft = buildEdit(row, true, json("Method" to "GET", "URL" to url,
                "Headers" to "Host: ignored.test\nx-note: first\nX-Note: second\nContent-Length: 99", "Body" to ""))
            assertEquals(1, draft.getJSONObject("Headers").length())
            assertEquals(2, draft.getJSONObject("Headers").getJSONArray("X-Note").length())
            val review = previewReplay(row, draft)
            val id = review.report.getString("operationId")
            assertEquals(url, review.report.getString("URL"))
            assertEquals("pending", localOperation(id).str("state"))
            assertEquals("not_found", call("operations_get", json("operationId" to id), 404).str("error"))
            val changed = review.copy(edit = draft.copy().put("URL", "$url&changed=1"))
            assertEquals("revision_conflict", runCatching { replayReference(row, changed) }.exceptionOrNull()?.message)
            val child = replayReference(row, review).getString("ID")
            runBlocking { withTimeout(5000) { while (localOperation(id).str("state") == "executing") delay(25) } }
            val receipt = localOperation(id)
            assertEquals("succeeded", receipt.str("state"))
            assertEquals(row.str("ID"), receipt.str("sourceRecordId"))
            assertEquals(child, receipt.str("recordId"))
            assertEquals(child, replayReference(row, review).getString("ID"))
            assertEquals(listOf("/items?page=2"), origin.requests.toList())
            val audit = Bridge.invoke("remoteStatus").getJSONArray("audit").objects().single { it.str("operationId") == id }
            assertEquals("android", audit.str("client"))
            assertFalse(audit.toString().contains("items"))
            assertFalse(receipt.toString().contains("X-Note"))
        }
    }

    @Test fun replayUsesOnlyTheRetainedLoopbackSource() {
        LocalOrigin().use { origin ->
            val raw = "GET /items?page=2 HTTP/1.1\r\nHost: 127.0.0.1:${origin.port}\r\n\r\n"
            val seeded = importFixture(root.path, "http", raw.toByteArray().pluginData())
            val session = seeded.getString("sessionId")
            sessions += session
            checkOperations("records_replay")
            val row = call("records_list", json("sessionId" to session, "source" to "workingSet")).getJSONArray("items").getJSONObject(0)
            val request = json("source" to "workingSet", "operationId" to operation(), "revision" to row.str("revision"),
                "ref" to row.getJSONObject("ref"), "variant" to "request")
            call("records_replay", request.copy().put("Original", seeded), 400)
            assertEquals("pending", call("records_replay", request).str("state"))
            val child = awaitResult(request.str("operationId")).getString("recordId")
            val key = json("operationId" to request.str("operationId"))
            runBlocking { withTimeout(5000) { while (call("operations_get", key).str("state") == "executing") delay(50) } }
            assertEquals("succeeded", call("operations_get", key).str("state"))
            assertEquals(child, call("records_replay", request).str("recordId"))
            assertEquals(listOf("/items?page=2"), origin.requests.toList())
            assertEquals(seeded.str("recordId"), localDetail(child).str("Parent"))
        }
    }
}

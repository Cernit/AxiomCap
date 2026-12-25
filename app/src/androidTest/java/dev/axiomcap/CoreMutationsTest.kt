package dev.axiomcap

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
    private var token = ""
    private var peer = ""
    private var port = 0
    private fun operation() = UUID.randomUUID().toString()
    private fun call(op: String, body: Json = json(), status: Int = 200) = post(port, op, body, token, status)

    @Before fun start() {
        check(!app.running && Bridge.invoke("remoteStatus").getInt("port") == 0)
        root = File(app.cacheDir, operation()).apply { mkdir() }
        schemas = File(root, "types").apply { mkdir() }
        port = Bridge.invoke("remoteStart", "Path" to root.path, "Out" to schemas.path).getInt("port")
        token = call("pair", json("client" to "web")).getString("token")
        peer = Bridge.invoke("remoteStatus").getJSONArray("peers").getJSONObject(0).getString("id")
    }

    @After fun stop() {
        if (port != 0) Bridge.invoke("remoteStop")
        if (::root.isInitialized) {
            sessions.forEach { Bridge.invoke("recordDelete", "Path" to root.path, "Session" to it) }
            root.deleteRecursively()
        }
    }

    private fun grant(vararg actions: String) {
        Bridge.invoke("remoteApprove", "ID" to peer, "IDs" to JSONArray(sessions),
            "Mutations" to JSONArray(actions.toList()),
            "DetailFields" to JSONArray(listOf("notes", "headers", "url", "bodies", "messages", "checks")))
        val ops = call("capabilities").getJSONArray("operations").strings()
        assertTrue(ops.containsAll(actions.toList()))
        assertTrue("operations_get" in ops)
        assertFalse("capture_status" in ops)
    }

    private fun seed(): String {
        val data = app.assets.open("samples/shop.har").use { it.readBytes() }.pluginData()
        val preview = Bridge.invoke("inspectHAR", "Data" to data)
        val opts = json("Digest" to preview.str("Digest"), "Evictions" to preview.optInt("Evictions"))
        val session = Bridge.invoke("importHAR", "Data" to data, "Path" to root.path, "HAR" to opts).getString("Session")
        sessions += session
        return session
    }

    private fun decide(expected: String, allow: Boolean = true): Json {
        runBlocking(Dispatchers.Main) { app.remote.refresh() }
        val current = app.remote.state.peers.single()
        assertEquals(peer, current.id)
        val review = checkNotNull(current.review)
        assertEquals(expected, review.str("operationId"))
        val confirmation = review.getString("confirmationId")
        val r = Bridge.invoke("mutationDecide", "ID" to peer, "Token" to confirmation, "Confirmed" to allow)
        assertEquals("confirmation_expired", runCatching {
            Bridge.invoke("mutationDecide", "ID" to peer, "Token" to confirmation, "Confirmed" to allow)
        }.exceptionOrNull()?.message)
        return r
    }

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
        grant("records_annotate")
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

    @Test fun fileExchangeAndDeleteAreBoundToPhoneConfirmation() {
        val session = seed()
        grant("session_export", "session_import", "session_delete")
        val ref = stage("shop.har", app.assets.open("samples/shop.har").use { it.readBytes() })
        val request = json("operationId" to operation(), "fileId" to ref)
        assertEquals("pending", call("session_import", request).str("state"))
        val imported = decide(request.str("operationId")).getString("sessionId")
        sessions += imported
        assertEquals(imported, call("session_import", request).getString("sessionId"))
        call("records_list", json("sessionId" to imported, "source" to "workingSet"), 404)
        val page = call("records_list", json("sessionId" to session, "source" to "closedHistory", "limit" to 1))
        val row = page.getJSONArray("items").getJSONObject(0).getJSONObject("ref")
        val target = json("instanceId" to row.str("instanceId"), "sessionId" to session, "operationId" to operation())
        val export = target.copy().put("version", page.str("version")).put("source", "closedHistory").put("format", "har")
            .put("recordIds", JSONArray().put(row.str("recordId")))
        assertEquals(1, call("session_export", export).getInt("count"))
        val file = decide(export.str("operationId")).getString("fileId")
        val data = call("files_read", json("fileId" to file, "offset" to 0)).getString("data")
        assertEquals(1, Json(String(Base64.decode(data, Base64.DEFAULT))).getJSONObject("log").getJSONArray("entries").length())
        val deletion = target.copy().put("operationId", operation())
        assertEquals("pending", call("session_delete", deletion).str("state"))
        val preview = Bridge.invoke("sessionDeletePreview", "Session" to session, "Path" to root.path)
        runBlocking { annotateSelection(session, listOf(localDetail(row.str("recordId"))), "blue", "已变更") }
        assertEquals("revision_conflict", decide(deletion.str("operationId")).str("error"))
        assertTrue(runCatching {
            Bridge.invoke("recordDelete", "Path" to root.path, "Session" to session, "ExpectedRevision" to preview.str("revision"))
        }.isFailure)
        deletion.put("operationId", operation())
        call("session_delete", deletion)
        assertEquals("succeeded", decide(deletion.str("operationId")).str("state"))
        assertFalse(File(root, session).exists())
        assertTrue(File(root, imported).exists())
        assertEquals("succeeded", call("session_delete", deletion).str("state"))
    }

    @Test fun schemaChangesRecheckTheCatalog() {
        grant("schema_list", "schema_import", "schema_select", "schema_remove")
        val previous = call("schema_list").getString("revision")
        val id = stage("shop.proto", """syntax="proto3";message Shop { string name=1; }""".toByteArray())
        val request = json("operationId" to operation(), "fileIds" to JSONArray().put(id), "expectedRevision" to previous)
        call("schema_import", request)
        assertEquals(previous, call("schema_list").str("revision"))
        assertEquals("succeeded", decide(request.getString("operationId")).str("state"))
        val catalog = call("schema_list")
        val active = catalog.getString("active")
        val select = json("expectedRevision" to previous, "operationId" to operation(), "groupId" to "")
        call("schema_select", select, 409)
        select.put("expectedRevision", catalog.str("revision")).put("operationId", operation())
        call("schema_select", select)
        val changed = decide(select.str("operationId"))
        val remove = json("operationId" to operation(), "expectedRevision" to changed.getString("revision"), "groupId" to active)
        call("schema_remove", remove)
        assertEquals("succeeded", decide(remove.str("operationId")).str("state"))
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
            grant("records_replay")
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
            assertTrue(origin.requests.isEmpty())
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
            val seeded = Bridge.invoke("import", "Data" to raw.toByteArray().pluginData(), "Action" to "http", "Path" to root.path)
            val session = seeded.getString("Session")
            sessions += session
            grant("records_replay")
            val row = call("records_list", json("sessionId" to session, "source" to "workingSet")).getJSONArray("items").getJSONObject(0)
            val request = json("source" to "workingSet", "operationId" to operation(), "revision" to row.str("revision"),
                "ref" to row.getJSONObject("ref"), "variant" to "request")
            call("records_replay", request.copy().put("Original", seeded), 400)
            assertEquals("pending", call("records_replay", request).str("state"))
            assertTrue(origin.requests.isEmpty())
            val child = decide(request.str("operationId")).getString("recordId")
            val key = json("operationId" to request.str("operationId"))
            runBlocking { withTimeout(5000) { while (call("operations_get", key).str("state") == "executing") delay(50) } }
            assertEquals("succeeded", call("operations_get", key).str("state"))
            assertEquals(child, call("records_replay", request).str("recordId"))
            assertEquals(listOf("/items?page=2"), origin.requests.toList())
            assertEquals(seeded.str("ID"), localDetail(child).str("Parent"))
        }
    }
}

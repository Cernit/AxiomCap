package dev.axiomcap

import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val theme = WorkspaceColors(false).scheme

internal fun localOperation(id: String) =
    Bridge.invoke("operations_get", "Read" to json("operationId" to id))

// Verify what was persisted independently of the live editor state.
private fun CapApp.storedExtensions() = workspace.readStored()
    .getJSONObject("Domains").getJSONObject("extensions").getJSONObject("config")

internal fun CapApp.readScripts() = storedExtensions().getJSONArray("scripts").objects().map(UserScript::from)

internal fun CapApp.readRewriteOrder() = storedExtensions().getJSONObject("rewriteOrder").rewriteOrder()

internal fun fixtureId() = UUID.randomUUID().toString().replace("-", "").take(24)

internal fun CapApp.openFixture(archive: Json, persist: Boolean = false) {
    val file = File.createTempFile("fixture", ".json", cacheDir)
    try {
        file.writeText(archive.toString())
        Bridge.invoke("open", "Path" to file.path, "Out" to if (persist) recordings.root else null)
    } finally {
        file.delete()
    }
}

// Tests that edit or delete a session use an independent, ordinary import.
internal fun CapApp.importShopFixture(): String {
    val data = assets.open("samples/shop.har").use { it.readBytes() }
    return importFixture(recordings.root, "har", data.pluginData()).getString("sessionId")
}

internal fun importFixture(root: String, format: String, data: String): Json {
    val args = arrayOf("Path" to root, "Action" to format, "Data" to data)
    val preview = Bridge.invoke("sessionImportPreview", *args)
    return Bridge.invoke("sessionImport", *args, "Token" to preview.getString("operationId"))
}

// A test may already have deleted the session or evicted all its unsaved rows.
internal fun deleteFixture(root: String, session: String) {
    val preview = try {
        Bridge.invoke("sessionDeletePreview", "Path" to root, "Session" to session)
    } catch (e: IllegalStateException) {
        if (e.message == "not_found") return
        throw e
    }
    Bridge.invoke("sessionDelete", "Path" to root, "Session" to session, "Token" to preview.getString("operationId"))
}

internal fun CapApp.remove(id: String) = work {
    withContext(Dispatchers.IO) { deleteFixture(recordings.root, id) }
    forgetSession(id)
}

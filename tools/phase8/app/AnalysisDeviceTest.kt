package dev.axiomcap

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Test
import org.junit.runner.RunWith

// Built only with tools/phase8/isolated.gradle. No grant endpoint or controller
// in the app. The desktop provides each code over the isolated APK's run-as.
@RunWith(AndroidJUnit4::class)
class AnalysisDeviceTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val app = instrument.targetContext.applicationContext as CapApp
    private val directory = File(app.cacheDir, "phase8")
    private val sessions = mutableListOf<String>()
    private val peers = mutableMapOf<String, String>()
    private val desktop = InstrumentationRegistry.getArguments().getString("desktop")
    private val installed = mutableListOf<PluginPackage>()
    private lateinit var inspector: PluginAction
    private lateinit var cartId: String

    private fun publish(name: String, data: Json) {
        val tmp = File(directory, "tmp")
        tmp.writeText(data.toString())
        check(tmp.renameTo(File(directory, name)))
    }

    private fun asset(name: String) = instrument.context.assets.open(name).use { it.readBytes().pluginData() }

    private suspend fun prepare(): Json {
        val preview = app.readSessionFile(SessionFormat.HAR, null)
        val shop = app.readSessionFile(SessionFormat.HAR, null, preview).getString("Session")
        sessions += shop
        if (desktop != null) {
            check(desktop == "adb" || desktop == "lan")
            val remote = app.remote
            withContext(Dispatchers.Main) {
                app.refresh()
                if (desktop == "lan") remote.startLan() else remote.start()
                withTimeout(8000) { while (remote.busy) delay(20) }
            }
            val failed = app.rows.single { it.str("Session") == shop && it.isFailure() }
            val state = remote.state
            check(state.port > 0 && (desktop == "lan") == state.lan.isNotEmpty()) { remote.issue }
            return json("shop" to shop, "record" to failed.str("ID"), "port" to state.port,
                "lan" to state.lan, "pin" to state.pin)
        }
        val examples = analysisExamples()
        val schema = json("Name" to "inventory.proto", "Data" to asset("inventory.proto"))
        Bridge.invoke("protoSchema", "Action" to "import", "Path" to directory.path, "Files" to JSONArray().put(schema))
        val rpc = Bridge.invoke("import", "Action" to "https", "Path" to app.recordings.root,
            "Data" to asset("netlab-grpc-web.http"))
        sessions += rpc.getString("Session")
        val row = Bridge.invoke("detail", "ID" to rpc.getString("ID"))
        val expected = examples.getJSONObject("proto")
        // Android's original detail -> frame picker -> explicit type path.
        val frames = Bridge.invoke("preview", "Edit" to row.getJSONObject("Response")).getJSONArray("Frames")
        check(frames.length() == 3 && !frames.getJSONObject(2).optBoolean("Protobuf"))
        for (i in 0..1) {
            val view = Bridge.invoke("protoDecode", "Data" to frames.getJSONObject(i).getString("Body"),
                "Path" to row.getJSONObject("Request").str("URL"), "Action" to "response",
                "ProtoType" to expected.getString("type"))
            check(view.str("Type") == expected.getString("type"))
            check(view.getJSONArray("Fields").getJSONObject(9).str("Value") == expected.getJSONArray("response").getString(i))
        }
        val remote = Bridge.invoke("remoteStart", "Path" to app.recordings.root, "Out" to directory.path)
        return json("shop" to shop, "rpc" to rpc.getString("Session"), "port" to remote.getInt("port"))
    }

    private fun approve(role: String, code: String, limited: Boolean) {
        check(role in setOf("web", "mcp") && code.matches(Regex("[0-9]{6}")) && role !in peers)
        val request = Bridge.invoke("remoteStatus").getJSONArray("peers").objects().single {
            it.getString("client") == role && it.str("code") == code && !it.has("analysisTools")
        }
        val tools = if (limited) listOf("bytes_transform", "scripts_check", "plugin_actions") else analysisToolLabels.keys
        val grants = if (limited) emptyList() else sessions
        val query = if (limited) emptyList() else listOf("targets", "headers")
        val fields = if (limited) emptyList() else listOf("url", "bodies", "headers", "tags", "checks")
        val id = request.getString("id")
        if (desktop != null) {
            Bridge.invoke("remoteApprove", "ID" to id, "IDs" to JSONArray(listOf(sessions.single())))
        } else {
            Bridge.invoke("remoteApprove", "ID" to id, "IDs" to JSONArray(grants), "QueryFields" to JSONArray(query),
                "DetailFields" to JSONArray(fields), "AnalysisTools" to JSONArray(tools))
        }
        peers[role] = id
    }

    private suspend fun install(): Json {
        check(installed.isEmpty())
        for (file in listOf("json-tools", "business", "session-report")) {
            val raw = app.assets.open("plugins/$file.axplugin").use { it.boundedBytes() }
            val pkg = inspectPlugin(raw).pkg
            pkg.call("install", "Data" to raw.pluginData())
            installed += pkg
            pkg.call("enable")
        }
        val actions = withContext(Dispatchers.Main) {
            app.plugins.refresh()
            app.plugins.actions
        }
        val cart = Bridge.invoke("records_list", "Path" to app.recordings.root,
            "Read" to json("sessionId" to sessions.first(), "source" to "workingSet"))
            .getJSONArray("items").objects().single { it.str("method") == "POST" }.getJSONObject("ref")
        fun action(kind: String) = actions.single { it.kind == kind }
        cartId = cart.getString("recordId")
        inspector = action("inspectors")
        return json(
            "cart" to cartId,
            "tool" to action("tools").run(values = analysisExamples().getJSONObject("params")).getJSONArray("Sections"),
            "codec" to action("encoders").run(data = """{"b":1,"a":2}""".toByteArray()).getString("Data"),
            "inspector" to inspector.run(session = sessions.first(), row = cartId)
                .getJSONArray("Sections"),
            "analyzer" to action("analyzers").run(session = sessions.first()).getJSONArray("Sections"),
            "exporter" to action("exporters").run(session = sessions.first()).getString("Text"),
        )
    }

    // Test a real package replacement. Reuse the bundled code and change
    // only the version and title in a private, in-memory copy.
    private fun updatedBusiness(): ByteArray {
        val buffer = ByteArrayOutputStream()
        ZipInputStream(app.assets.open("plugins/business.axplugin")).use { source ->
            ZipOutputStream(buffer).use { zip ->
                while (true) {
                    val entry = source.nextEntry ?: break
                    zip.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == "manifest.json") {
                        val manifest = Json(source.boundedBytes().decodeToString()).put("version", "2.0.0")
                        manifest.getJSONObject("contributes").getJSONArray("inspectors").getJSONObject(0)
                            .put("title", "更新后的业务详情")
                        zip.write(manifest.toString().toByteArray())
                    } else source.copyTo(zip)
                    zip.closeEntry()
                }
            }
        }
        return buffer.toByteArray()
    }

    private suspend fun changeBusiness(op: String) {
        val index = installed.indexOfFirst { it.id == "dev.axiomcap.business" }
        if (op == "update") {
            val bytes = updatedBusiness()
            inspectPlugin(bytes).pkg.call("install", "Data" to bytes.pluginData())
        } else installed[index].call(op)
        val current = withContext(Dispatchers.Main) {
            app.plugins.refresh()
            installed[index] = app.plugins.items.single { it.pkg.id == installed[index].id }.pkg
            app.plugins.actions.singleOrNull { it.kind == "inspectors" }
        }
        // Reuse the exact same valid sample across off/on, update and rollback.
        val stale = runCatching { inspector.run(session = sessions.first(), row = cartId) }
        check(stale.exceptionOrNull()?.message == "插件或会话已变更，请重试")
        if (op == "enable") {
            checkNotNull(current)
            check(inspector.key != current.key)
            check(current.run(session = sessions.first(), row = cartId).getJSONArray("Sections").length() > 0)
            inspector = current
        } else check(current == null)
    }

    @Test fun serve() = runBlocking {
        check(app.packageName == "dev.axiomcap.phase8")
        val run = checkNotNull(InstrumentationRegistry.getArguments().getString("run"))
        check(run.matches(Regex("[0-9a-f]{24}")))
        app.plugins.awaitReady()
        check(!app.running && app.plugins.items.isEmpty())
        check(Bridge.invoke("remoteStatus").getInt("port") == 0)
        directory.deleteRecursively()
        check(directory.mkdirs())
        try {
            publish("ready", prepare().put("run", run))
            withTimeout(240_000) {
                var seq = 1
                val command = File(directory, "command")
                while (true) {
                    if (!command.exists()) {
                        delay(75)
                        continue
                    }
                    val args = Json(command.readText())
                    check(command.delete())
                    check(args.getString("run") == run && args.getInt("seq") == seq)
                    val role = args.str("role")
                    if (desktop != null) check(args.str("op") in setOf("approve", "revoke", "stop"))
                    var result = json()
                    when (args.getString("op")) {
                        "approve" -> approve(role, args.getString("code"), args.optBoolean("limited"))
                        "install" -> result = install()
                        "disable", "enable", "update", "rollback" -> changeBusiness(args.getString("op"))
                        "revoke" -> Bridge.invoke("remoteRevoke", "ID" to checkNotNull(peers.remove(role)))
                        "stop" -> break
                        else -> error("Invalid test operation")
                    }
                    publish("reply-" + seq++, result)
                }
            }
        } finally {
            if (desktop != null) app.remote.stop()
            Bridge.invoke("remoteStop")
            installed.forEach { it.call("remove") }
            sessions.forEach { Bridge.invoke("recordDelete", "Path" to app.recordings.root, "Session" to it) }
            Bridge.invoke("protoSchema", "Path" to app.noBackupFilesDir.absolutePath, "Action" to "list")
            directory.deleteRecursively()
        }
    }
}

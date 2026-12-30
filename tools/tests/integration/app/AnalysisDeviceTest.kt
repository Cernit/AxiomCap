package dev.axiomcap

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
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

// Built only with tools/tests/integration/isolated.gradle. No grant endpoint or controller
// in the app. The desktop provides each code over the isolated APK's run-as.
@RunWith(AndroidJUnit4::class)
class AnalysisDeviceTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val app = instrument.targetContext.applicationContext as CapApp
    private val directory = File(app.cacheDir, "integration")
    private val sessions = mutableListOf<String>()
    private var computer: String? = null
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

    private var activity: ActivityScenario<MainActivity>? = null
    private var fixture: ServerSocket? = null
    private var original: Setup? = null

    // No VPN, managed observer, LAN listener or physical device traffic.
    // Only the isolated APK can publish the golden loopback exchange.
    private suspend fun prepareLive(): Json {
        activity = ActivityScenario.launch(MainActivity::class.java)
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        fixture = server
        ObserverFixture.publish(server, CountDownLatch(1))
        return withContext(Dispatchers.Main) {
            original = app.setup
            app.configure(Setup("ecapture", observerPort = server.localPort, autoObserver = false))
            check(app.setup.backend == "ecapture" && !app.setup.autoObserver && app.setup.observerPort == server.localPort)
            app.capture.start()
            withTimeout(10000) {
                while (!app.debug || app.busy || app.viewedRows.none { it.optInt("Code") == 200 }) delay(25)
            }
            sessions += app.session
            json("sessionId" to app.session, "port" to startTestRemote(app))
        }
    }

    private suspend fun closeLive() {
        withContext(Dispatchers.Main) {
            if (app.debug) app.stopCapture()
            withTimeout(8000) { while (app.busy || app.running) delay(25) }
            original?.let { app.configure(it) }
        }
        fixture?.close()
        activity?.close()
    }

    private suspend fun prepare(): Json {
        if (desktop == "live") return prepareLive()
        val shop = app.importShopFixture()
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
                "lan" to state.lan)
        }
        val examples = analysisExamples()
        val schema = json("Name" to "inventory.proto", "Data" to asset("inventory.proto"))
        val catalog = Bridge.invoke("protoSchema", "Path" to directory.path, "Action" to "list")
        val args = arrayOf("Action" to "import", "Path" to directory.path,
            "Files" to JSONArray().put(schema), "ExpectedRevision" to catalog.getString("Revision"))
        val review = Bridge.invoke("schemaChangePreview", *args)
        Bridge.invoke("schemaChange", *args, "Token" to review.getString("operationId"))
        val rpc = importFixture(app.recordings.root, "https", asset("netlab-grpc-web.http"))
        sessions += rpc.getString("sessionId")
        val row = Bridge.invoke("detail", "ID" to rpc.getString("recordId"))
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
        val port = startTestRemote(app, out = directory.path)
        return json("shop" to shop, "rpc" to rpc.getString("sessionId"), "port" to port)
    }

    private fun approve(code: String) {
        check(computer == null && code.matches(Regex("[0-9]{6}")))
        val request = Bridge.invoke("remoteStatus").getJSONArray("peers").objects().single { it.str("code") == code }
        val id = request.getString("id")
        Bridge.invoke("remoteApprove", "ID" to id)
        computer = id
    }

    private fun revoke() {
        Bridge.invoke("remoteRevoke", "ID" to checkNotNull(computer))
        computer = null
    }

    private suspend fun install(): Json {
        check(installed.isEmpty())
        val bundled = listOf("json-tools", "business").map { file ->
            app.assets.open("plugins/$file.axplugin").use { it.boundedBytes() }
        }
        for (raw in bundled + examplePluginBytes("session-report")) {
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
        check(app.packageName == "dev.axiomcap.integrationtest")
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
                    if (desktop != null) check(args.str("op") in setOf("approve", "revoke", "stop"))
                    var result = json()
                    when (args.getString("op")) {
                        "approve" -> approve(args.getString("code"))
                        "install" -> result = install()
                        "disable", "enable", "update", "rollback" -> changeBusiness(args.getString("op"))
                        "revoke" -> revoke()
                        "stop" -> break
                        else -> error("Invalid test operation")
                    }
                    publish("reply-" + seq++, result)
                }
            }
        } finally {
            if (computer != null) revoke()
            if (desktop == "live") closeLive()
            else if (desktop != null) withContext(Dispatchers.Main) { app.remote.stop() }
            Bridge.invoke("remoteStop")
            installed.forEach { it.call("remove") }
            sessions.forEach { deleteFixture(app.recordings.root, it) }
            Bridge.invoke("protoSchema", "Path" to app.noBackupFilesDir.absolutePath, "Action" to "list")
            directory.deleteRecursively()
        }
    }
}

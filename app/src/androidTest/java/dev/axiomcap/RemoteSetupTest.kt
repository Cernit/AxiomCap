package dev.axiomcap

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteSetupTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as CapApp

    private fun ByteArray.sha256() = MessageDigest.getInstance("SHA-256").digest(this)
        .joinToString("") { "%02x".format(it) }

    @Test fun environmentChecksAreOptionalAndReadOnlyOnExpand() {
        assumeTrue(!app.running && app.remote.state.port == 0)
        val standby = app.remote.standby.enabled
        val vpn = app.hasVpn
        val su = if (RootProxy.hasSuBinary()) "检测到 su" else "未检测到 su"
        ui.runOnUiThread {
            ui.activity.setContent {
                WorkspaceTheme(Appearance.LIGHT) { Scroll { StandbySettings(app) } }
            }
        }
        ui.onNodeWithText("本地 VPN 授权").assertDoesNotExist()
        ui.onNodeWithText("Root 检查").assertDoesNotExist()
        ui.onNodeWithText("环境检查").performScrollTo().performClick()
        ui.onNodeWithText("本地 VPN 授权").assertHasNoClickAction()
        val consent = when (InstrumentationRegistry.getArguments().getString("vpnConsent")) {
            "granted" -> hasText("已授权")
            "missing" -> hasText("未授权")
            else -> hasText("已授权") or hasText("未授权") or hasText("无法确认")
        }
        ui.waitUntil(5000) { ui.onAllNodes(consent).fetchSemanticsNodes().isNotEmpty() }
        ui.onNode(consent).assertHasNoClickAction()
        ui.onNodeWithText("Root 检查").assertHasNoClickAction()
        ui.waitUntil(5000) { ui.onAllNodesWithText(su).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("电池优化").assertExists()
        ui.onNodeWithText("环境检查").performScrollTo().performClick()
        ui.onNodeWithText("本地 VPN 授权").assertDoesNotExist()
        ui.onNodeWithText("Root 检查").assertDoesNotExist()
        assertFalse(app.running)
        assertEquals(0, app.remote.state.port)
        assertEquals(vpn, app.hasVpn)
        assertEquals(standby, app.remote.standby.enabled)
    }

    @Test fun bundledProgramsAndSkillsMatchManifest() {
        val assets = app.assets
        val manifest = Json(assets.open("ai/manifest.json").bufferedReader().use { it.readText() })
        val packages = manifest.getJSONObject("packages")
        val targets = setOf("darwin-arm64", "darwin-amd64", "windows-amd64", "linux-amd64", "linux-arm64")
        assertEquals(targets, packages.keys().asSequence().toSet())
        assertEquals(targets.size, assets.list("ai/downloads")!!.size)
        val guide = assets.open("ai/index.md").bufferedReader().use { it.readText() }
        fun read(file: Json): ByteArray {
            val bytes = assets.open("ai" + file.getString("path")).use { it.readBytes() }
            assertEquals(file.getInt("size"), bytes.size)
            assertEquals(file.getString("sha256"), bytes.sha256())
            return bytes
        }
        val skills = manifest.getJSONArray("skills").objects().associate {
            it.getString("path").removePrefix("/") to read(it).sha256()
        }
        assertTrue("skills/axiomcap/SKILL.md" in skills)
        for (target in targets) {
            assertTrue(target, "`$target`" in guide)
            val pkg = packages.getJSONObject(target)
            assertEquals("/downloads/axiomcap-mcp-$target.zip", pkg.getString("path"))
            val executable = if (target == "windows-amd64") "axiomcap-mcp.exe" else "axiomcap-mcp"
            assertEquals(executable, pkg.getString("executable"))
            val expected = (skills + (executable to pkg.getString("executableSha256"))).toMutableMap()
            ZipInputStream(read(pkg).inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory || entry.name == "LICENSE" || entry.name.startsWith("notices/")) continue
                    assertEquals(entry.name, expected.remove(entry.name), zip.readBytes().sha256())
                }
            }
            assertTrue(expected.keys.toString(), expected.isEmpty())
        }
    }

    @Test fun copyGuideAndManualCommandsStaySeparate() {
        val setup = RemoteSetup("http://192.168.1.9:42000/", "ab".repeat(32))
        val lan = RemoteState(port = 41000, lan = "192.168.1.9/24", setup = setup)
        val state = mutableStateOf(lan)
        var copied: String? = null
        ui.runOnUiThread {
            ui.activity.setContent {
                val clipboard = object : Clipboard by LocalClipboard.current {
                    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                        copied = clipEntry?.clipData?.getItemAt(0)?.text?.toString()
                    }
                }
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    WorkspaceTheme(Appearance.LIGHT) { Column { ConnectionInstructions(state.value) } }
                }
            }
        }
        val prompt = "请访问 http://192.168.1.9:42000/ 并按指引配对 AxiomCap"
        ui.onNodeWithText(prompt).assertIsDisplayed()
        ui.onNodeWithText("HTTPS（自签名证书）", substring = true).assertIsDisplayed()
        ui.onNodeWithText("复制给 AI").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(prompt, copied) }
        ui.onNodeWithText(setup.sha256).assertIsDisplayed()
        ui.onNodeWithContentDescription("复制引导页校验值").performClick()
        ui.runOnIdle { assertEquals(setup.sha256, copied) }
        ui.onNodeWithText("复制给 AI").performClick()
        ui.runOnIdle { assertEquals(prompt, copied) }
        ui.onNodeWithContentDescription("复制").performClick()
        ui.runOnIdle {
            assertEquals("axiomcap-mcp connect 192.168.1.9:41000", copied)
            state.value = lan.copy(setup = null)
        }
        ui.onNodeWithText("复制给 AI").assertDoesNotExist()
        ui.onNodeWithText("axiomcap-mcp connect 192.168.1.9:41000").assertExists()
        ui.runOnIdle { state.value = RemoteState(port = 9527) }
        ui.onNodeWithText("复制给 AI").assertDoesNotExist()
        ui.onNodeWithText("adb forward --no-rebind tcp:9527 tcp:9527").assertExists()
        ui.onNodeWithText("axiomcap-mcp connect 127.0.0.1").assertExists()

        val adb = RemoteState(port = 41001, setup = setup.copy(url = "http://127.0.0.1:42001/"))
        ui.runOnIdle { state.value = adb }
        val adbPrompt = "请访问 http://127.0.0.1:42001/ 并按指引连接 AxiomCap。在这台手机上可直接访问，在电脑上请先通过 ADB 转发端口。"
        ui.onNodeWithText(adbPrompt).assertIsDisplayed()
        ui.onNodeWithText("adb forward", substring = true).assertDoesNotExist()
        ui.onNodeWithText("41001", substring = true).assertDoesNotExist()
        ui.onNodeWithText("复制给 AI").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(adbPrompt, copied) }
        ui.onNodeWithContentDescription("复制引导页校验值").performClick()
        ui.runOnIdle { assertEquals(setup.sha256, copied) }
        ui.onNodeWithText("手动连接").performClick()
        ui.onNodeWithText("adb forward --no-rebind tcp:41001 tcp:41001").assertExists()
        ui.onNodeWithText("axiomcap-mcp connect 127.0.0.1:41001").assertExists()
        ui.onNodeWithText("手动连接").performClick()
        ui.onNodeWithText("41001", substring = true).assertDoesNotExist()
    }

    @Test fun adbGuideUsesActualPortsAndClosesWithRemote() {
        verifyGuide("127.0.0.1", lan = false)
    }

    // Explicit opt-in on an isolated LAN, as in RemoteLanTest.
    @Test fun guideUsesActualPortsAndClosesWithRemote() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("testLan") == "true")
        verifyGuide(checkNotNull(app.lanLink()).cidr.substringBefore('/'), lan = true)
    }

    private fun verifyGuide(host: String, lan: Boolean) {
        val remote = app.remote
        assertEquals(0, Bridge.invoke("remoteStatus").getInt("port"))
        // Reserve both defaults without accepting any connections.
        Socket().use { control ->
            Socket().use { download ->
                control.bind(InetSocketAddress(host, 9527))
                download.bind(InetSocketAddress(host, 9528))
                val address = try {
                    ui.runOnIdle { if (lan) remote.startLan() else remote.start() }
                    ui.waitUntil(8000) { !remote.busy }
                    val state = remote.state
                    assertEquals(lan, state.lan.isNotEmpty())
                    assertTrue(remote.issue, state.port > 0 && state.port != 9527)
                    val setup = checkNotNull(state.setup)
                    val uri = URI(setup.url)
                    assertEquals(host, uri.host)
                    assertNotEquals(9528, uri.port)
                    fun get(path: String) = Socket(host, uri.port).use { socket ->
                        socket.soTimeout = 5000
                        val request = "GET $path HTTP/1.1\r\nHost: ${uri.authority}\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().write(request.toByteArray())
                        val response = socket.getInputStream().bufferedReader().readText()
                        assertTrue(response.startsWith("HTTP/1.1 200 "))
                        response.substringAfter("\r\n\r\n")
                    }
                    val index = get("/")
                    assertEquals(setup.sha256, index.toByteArray().sha256())
                    assertTrue("axiomcap-mcp connect $host:${state.port}" in index)
                    if (!lan) assertTrue("forward --no-rebind tcp:${state.port} tcp:${state.port}" in index)
                    val manifest = get("/manifest.json")
                    assertTrue(manifest in index)
                    val skill = Json(manifest).getJSONArray("skills").objects().single { it.str("path").endsWith("/SKILL.md") }
                    assertEquals(skill.str("sha256"), get(skill.str("path")).toByteArray().sha256())
                    InetSocketAddress(host, uri.port)
                } finally {
                    ui.runOnIdle { remote.stop() }
                    ui.waitUntil(5000) { remote.state.port == 0 }
                }
                assertNull(remote.state.setup)
                Socket().use { socket -> assertTrue(runCatching { socket.connect(address, 1000) }.isFailure) }
            }
        }
    }
}

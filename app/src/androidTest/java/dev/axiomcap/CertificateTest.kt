package dev.axiomcap

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.time.ZoneOffset
import java.util.Base64
import java.util.zip.ZipInputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CertificateTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun moduleAndCrtReuseTheKeystoreCA() {
        val module = DebugCa.export { it.module(ui.activity) }
        val ca = DebugCa.load()!!
        val issued = ca.certificate.notBefore.toInstant().plusSeconds(3600).atZone(ZoneOffset.UTC)
        assertEquals(issued.year + 99, ca.certificate.notAfter.toInstant().atZone(ZoneOffset.UTC).year)
        val files = buildMap {
            ZipInputStream(module.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    assertNull(put(entry.name, zip.readBytes()))
                }
            }
        }
        // Checked independently with openssl x509 -subject_hash_old.
        val name = "ca/2a0e98f0.0"
        val expectedBase = setOf(
            "module.prop",
            name,
            "ca/ca_bundled.der",
            "post-fs-data.sh",
            "service.sh",
            "uninstall.sh",
        )
        assertTrue(files.keys.containsAll(expectedBase))
        val zygiskEntries = files.keys.filter { it.startsWith("zygisk/") && it.endsWith(".so") }.toSet()
        val lsplantEntries = files.keys.filter { it.startsWith("lib/") && it.endsWith("/liblsplant.so") }.toSet()
        assertTrue(zygiskEntries.contains("zygisk/arm64-v8a.so"))
        assertTrue(zygiskEntries.contains("zygisk/x86_64.so"))
        assertTrue(lsplantEntries.contains("lib/arm64-v8a/liblsplant.so"))
        assertTrue(lsplantEntries.contains("lib/x86_64/liblsplant.so"))
        assertEquals(expectedBase + zygiskEntries + lsplantEntries, files.keys)
        assertArrayEquals(ca.pem(), files.getValue(name))
        assertArrayEquals(ca.certificate.encoded, files.getValue("ca/ca_bundled.der"))
        assertArrayEquals(DebugCa.export { it.pem() }, files.getValue(name))
        assertFalse(files.values.any { String(it).contains("PRIVATE KEY") })
        val props = String(files.getValue("module.prop"), Charsets.UTF_8)
        val description = ui.activity.getString(R.string.ca_module_description)
        assertTrue(props.startsWith("id=axiomcap_ca\n"))
        assertTrue(props.contains("\nversion=${DebugCa.AXIOM_MODULE_VERSION}\n"))
        assertTrue(props.contains("\nversionCode=${DebugCa.AXIOM_MODULE_VERSION_CODE}\n"))
        assertTrue(props.contains("\ndescription=$description\n"))
        assertFalse(props.contains("Remove after testing"))
        assertFalse(props.contains('\r'))
        // Verify 16 KiB ELF64 PT_LOAD alignment on bundled 64-bit Zygisk and LGPL liblsplant .so payloads.
        for (abiSo in listOf(
            "zygisk/arm64-v8a.so",
            "zygisk/x86_64.so",
            "lib/arm64-v8a/liblsplant.so",
            "lib/x86_64/liblsplant.so",
        )) {
            assertElf64PageAligned16k(files.getValue(abiSo), abiSo)
        }
        ca.certificate.verify(ca.certificate.publicKey)
        assertEquals(0, ca.certificate.basicConstraints)
        assertNotEquals(CaLocation.UNKNOWN, ca.deviceLocation())
    }

    private fun assertElf64PageAligned16k(bytes: ByteArray, label: String) {
        assertTrue("$label too small", bytes.size >= 64)
        assertEquals(0x7f.toByte(), bytes[0])
        assertEquals('E'.code.toByte(), bytes[1])
        assertEquals('L'.code.toByte(), bytes[2])
        assertEquals('F'.code.toByte(), bytes[3])
        assertEquals("Expected ELFCLASS64 for $label", 2.toByte(), bytes[4])
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val phoff = buf.getLong(32).toInt()
        val phentsize = buf.getShort(54).toInt() and 0xFFFF
        val phnum = buf.getShort(56).toInt() and 0xFFFF
        var loadCount = 0
        for (i in 0 until phnum) {
            val off = phoff + i * phentsize
            val pType = buf.getInt(off)
            if (pType == 1) { // PT_LOAD
                val pAlign = buf.getLong(off + 48)
                assertTrue("$label PT_LOAD #$i align=$pAlign < 16384", pAlign >= 16384L)
                loadCount++
            }
        }
        assertTrue("$label had no PT_LOAD segments", loadCount > 0)
    }

    @Test
    fun failedExportKeepsCurrentCertificate() {
        val before = DebugCa.load()
        assertThrows(IOException::class.java) {
            DebugCa.export { throw IOException("write failed") }
        }
        assertEquals(before?.fingerprint, DebugCa.load()?.fingerprint)
    }

    @Test
    fun comparesTheWholeCertificateAcrossStoresAndHashCollisions() {
        val ca = DebugCa.export { it }
        // Reissue against the same public key without replacing the device's active CA.
        val key = Base64.getEncoder().encodeToString(ca.certificate.publicKey.encoded)
        val der = Base64.getDecoder().decode(Bridge.invoke("cert", "Data" to key).getString("DER"))
        val other = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
        val store = KeyStore.getInstance("BKS").apply { load(null) }
        assertEquals(CaLocation.UNKNOWN, ca.location(store))
        store.setCertificateEntry("system:${ca.subjectHash}.0", other)
        assertEquals(CaLocation.DIFFERENT, ca.location(store))
        store.setCertificateEntry("user:${ca.subjectHash}.0", ca.certificate)
        assertEquals(CaLocation.USER, ca.location(store))
        store.setCertificateEntry("system:${ca.subjectHash}.1", ca.certificate)
        assertEquals(CaLocation.BOTH, ca.location(store))
        store.deleteEntry("user:${ca.subjectHash}.0")
        assertEquals(CaLocation.SYSTEM, ca.location(store))
    }

    @Test
    fun onlyMatchingAndCurrentlyValidCertificatesEnableCapture() {
        val ca = DebugCa.export { it }
        for (location in CaLocation.entries) {
            val state = CertificateStatus(ca, location)
            val expected = location in setOf(CaLocation.SYSTEM, CaLocation.USER, CaLocation.BOTH)
            assertEquals(expected, state.usable())
            assertFalse(state.usable(ca.certificate.notBefore.time - 1))
            assertFalse(state.usable(ca.certificate.notAfter.time))
        }
        assertFalse(CertificateStatus(null, CaLocation.ABSENT).usable())
    }

    @Test
    fun httpsFollowsTheInstalledCertificateWithoutAnOptInSwitch() {
        val app = ui.activity.application as CapApp
        val previous = app.setup
        val ca = DebugCa.load()
        try {
            ui.runOnUiThread {
                app.configure(Setup(target = "dev.netlab"))
                ui.activity.setContent {
                    MaterialTheme(colorScheme = theme) { CertificateSheet(app) {} }
                }
            }
            ui.onNodeWithContentDescription("测试域名，留空关闭").assertDoesNotExist()
            ui.onNodeWithText("导出 Magisk / KernelSU 模块").assertIsEnabled()
            ui.onNodeWithText("导出抓包证书").assertIsEnabled()
            ui.onNodeWithText("重新检测").performClick()
            val location = ca?.deviceLocation() ?: CaLocation.ABSENT
            val status = if (location == CaLocation.ABSENT) "未安装抓包证书" else location.title
            ui.waitUntil(8000) { ui.onAllNodesWithText(status).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(ca?.fingerprint, DebugCa.load()?.fingerprint)
            ui.onNodeWithContentDescription("开启 HTTPS 调试").assertDoesNotExist()
            ui.onNodeWithText("仅保存").assertDoesNotExist()
            ui.onNodeWithContentDescription("关闭").performClick()
            val installed = ca?.let { CertificateStatus(it, it.deviceLocation()).usable() } == true
            assertEquals(installed, app.config("debug").getBoolean("HTTPS"))
            assertFalse(app.config("debug").has("TLSHost"))
            assertFalse(app.config("guard").getBoolean("HTTPS"))
            val hint = app.httpsHint()
            ui.runOnIdle { app.configure(Setup(https = !installed)) }
            assertEquals("", app.setup.target)
            assertEquals(installed, app.config("debug").getBoolean("HTTPS"))
            assertEquals(hint, app.httpsHint())
            assertFalse(app.config("guard").getBoolean("HTTPS"))
        } finally {
            ui.runOnIdle { app.configure(previous) }
        }
    }
}

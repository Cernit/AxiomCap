package dev.axiomcap

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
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
        assertEquals(setOf("module.prop", name, "post-fs-data.sh", "service.sh"), files.keys)
        assertArrayEquals(ca.pem(), files.getValue(name))
        assertArrayEquals(DebugCa.export { it.pem() }, files.getValue(name))
        assertFalse(files.values.any { String(it).contains("PRIVATE KEY") })
        val props = String(files.getValue("module.prop"), Charsets.UTF_8)
        val description = ui.activity.getString(R.string.ca_module_description)
        assertTrue(props.startsWith("id=axiomcap_ca\n"))
        assertTrue(props.contains("\ndescription=$description\n"))
        assertFalse(props.contains("Remove after testing"))
        assertFalse(props.contains('\r'))
        ca.certificate.verify(ca.certificate.publicKey)
        assertEquals(0, ca.certificate.basicConstraints)
        assertNotEquals(CaLocation.UNKNOWN, ca.deviceLocation())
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
                app.configure(Setup(target = "dev.axiomcap.probe"))
                ui.activity.setContent {
                    MaterialTheme(colorScheme = theme) { Configuration(app) {} }
                }
            }
            ui.onNodeWithText("抓包证书").performScrollTo().performClick()
            ui.onNodeWithContentDescription("测试域名，留空关闭").assertDoesNotExist()
            ui.onNodeWithText("导出 Magisk / KernelSU 模块").assertIsEnabled()
            ui.onNodeWithText("安装模块后，重启设备即可。").assertExists()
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

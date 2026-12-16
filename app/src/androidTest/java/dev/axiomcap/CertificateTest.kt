package dev.axiomcap

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.security.KeyStore
import java.security.cert.CertificateFactory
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
        val ca = DebugCa.load(generate = true)!!
        val files = buildMap {
            ZipInputStream(ca.module(ui.activity).inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    assertNull(put(entry.name, zip.readBytes()))
                }
            }
        }
        // Checked independently with openssl x509 -subject_hash_old.
        val name = "ca/2a0e98f0.0"
        assertEquals(setOf("module.prop", name, "post-fs-data.sh", "service.sh"), files.keys)
        assertArrayEquals(DebugCa.load()!!.pem(), files.getValue(name))
        assertArrayEquals(DebugCa.load(generate = true)!!.pem(), files.getValue(name))
        assertFalse(files.values.any { String(it).contains("PRIVATE KEY") })
        val props = String(files.getValue("module.prop"))
        assertTrue(props.startsWith("id=axiomcap_ca\n"))
        assertTrue(props.contains(ca.fingerprint))
        assertFalse(props.contains('\r'))
        ca.certificate.verify(ca.certificate.publicKey)
        assertEquals(0, ca.certificate.basicConstraints)
        assertNotEquals(CaLocation.UNKNOWN, ca.deviceLocation())
    }

    @Test
    fun comparesTheWholeCertificateAcrossStoresAndHashCollisions() {
        val ca = DebugCa.load(generate = true)!!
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
        val ca = DebugCa.load(generate = true)!!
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
            ui.runOnIdle { app.configure(Setup(https = true)) }
            assertFalse(app.setup.https)
        } finally {
            ui.runOnIdle { app.configure(previous) }
        }
    }
}

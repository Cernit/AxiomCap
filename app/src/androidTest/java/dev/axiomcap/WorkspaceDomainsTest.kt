package dev.axiomcap

import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceDomainsTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp

    @Test fun damagedLegacyFieldsAndPendingPluginPositions() {
        val prefs = app.getSharedPreferences("domainFixture", 0)
        val raw = json(
            "backend" to "invalid",
            "httpsPolicy" to """{"Bypass":false,"Only":["*.test"]}""",
            "rules" to """[{"ID":"bad","CaptureSession":"s","Action":"block"}]""",
            "scripts" to """[{"ID":"a","Name":"one","Action":"response","Source":"return","Enabled":true}]""",
            "rewriteOrder" to """{"response":["plugin:legacy.test","script:a"]}""",
            "scope" to """[{"Address":"legacy.test"}]""",
            "presets" to """[{"Name":"saved","Order":"SIZE","Scope":true,"Selected":"SECRET","Text":{"Term":"err","Field":"all","IDs":["SECRET"]}}]""",
            "sources" to """[{"url":"file:///local","key":"test"}]""",
        )
        val docs = prefs.readWorkspace(extra = raw).getJSONObject("Domains")
        fun config(domain: String) = docs.getJSONObject(domain).getJSONObject("config")
        assertEquals("vpn", config("backend").str("backend"))
        assertTrue(config("https").getJSONObject("httpsPolicy").getBoolean("Bypass"))
        assertEquals(0, config("rules").getJSONArray("rules").length())
        assertEquals(0, config("sources").getJSONArray("sources").length())
        assertFalse(docs.toString().contains("SECRET"))
        val analysis = config("analysis")
        assertFalse(analysis.has("scope"))
        val preset = analysis.getJSONArray("presets").getJSONObject(0)
        assertFalse(preset.has("Scope"))
        assertEquals(RowOrder.SIZE, FilterPreset.from(preset).criteria.order)
        assertEquals("err", FilterPreset.from(preset).search?.term)
        assertEquals(listOf("plugin:legacy.test", "script:a"),
            config("extensions").getJSONObject("rewriteOrder").rewriteOrder()[RewriteStage.RESPONSE])
    }

    @Test fun pairedDomainsReachTheSamePreferencesAndRuntime() {
        val host = app
        val store = host.workspace
        runBlocking { host.plugins.awaitReady() }
        check(!host.running && !host.busy && Bridge.invoke("remoteStatus").getInt("port") == 0)
        val domains = setOf("backend", "https", "rules", "analysis", "extensions", "sources", "display", "observer", "standby")
        val original = domains.associateWith { store.config(it).copy() }
        val target = store.saved
        val port = startTestRemote(host)
        val pc = RemoteComputer()
        fun call(op: String, body: Json, status: Int = 200) = pc.post(port, op, body, status)
        fun commit(domain: String, patch: Json, blocked: Boolean = false) {
            val selector = json("domain" to domain)
            val base = call("config_get", selector).getString("savedRevision")
            val request = json("domain" to domain, "expectedRevision" to base, "patch" to patch)
            val preview = call("config_preview", request).getJSONObject("change")
            val apply = json("expectedRevision" to base, "confirmationId" to preview.getString("confirmationId"))
            assertEquals("pending", call("config_apply", apply).getJSONObject("change").str("state"))
            val view = pc.await(port, "config_get", selector) {
                it.getJSONObject("change").str("state") !in setOf("pending", "saving")
            }
            if (blocked) {
                assertEquals("failed", view.getJSONObject("change").str("state"))
                assertEquals("needs_device_action", view.getJSONObject("change").str("blocker"))
                assertEquals(base, view.str("savedRevision"))
                assertEquals(base, store.readStored().getJSONObject("Domains").getJSONObject(domain).str("savedRevision"))
                return
            }
            assertEquals("saved", view.getJSONObject("change").str("state"))
            assertNotEquals(base, view.str("savedRevision"))
            val reload = store.readStored().getJSONObject("Domains").getJSONObject(domain)
            assertEquals(view.str("savedRevision"), reload.str("savedRevision"))
            assertEquals(view.getJSONObject("config").toString(), reload.getJSONObject("config").toString())
            assertEquals("revision_conflict", call("config_preview", request, 409).str("error"))
        }
        try {
            pc.pair(port)
            assertEquals(domains, call("capabilities", json()).getJSONArray("configDomains").strings())
            assertFalse(call("config_get", json()).getJSONObject("config").has("scripts"))
            val compact = !host.compactRows
            val rate = !host.showRate
            val theme = if (host.appearance == Appearance.DARK) Appearance.LIGHT else Appearance.DARK
            commit("display", json("appearance" to theme.name, "compactRows" to compact, "showRate" to rate))
            assertEquals(theme, host.appearance)
            assertEquals(compact, host.compactRows)
            assertEquals(rate, host.showRate)
            if (!Settings.canDrawOverlays(host) && !host.floatingControls) {
                commit("display", json("floatingControls" to true), blocked = true)
                assertFalse(host.floatingControls)
            }
            if (host.remote.standby.enabled) {
                commit("standby", json("standby" to false))
                assertFalse(host.remote.standby.enabled)
            }
            if (!host.remote.standby.notificationsAllowed()) {
                commit("standby", json("standby" to true), blocked = true)
                assertFalse(host.remote.standby.enabled)
            }
            val oldMode = host.setup.autoObserver
            val portValue = if (host.setup.observerPort == 19012) 19013 else 19012
            commit("observer", json("observerPort" to portValue))
            assertEquals(portValue, host.setup.observerPort)
            assertEquals(oldMode, host.setup.autoObserver)
            commit("observer", json("autoObserver" to !oldMode))
            assertEquals(!oldMode, host.setup.autoObserver)
            val backend = if (host.setup.backend == "vpn") "ecapture" else "vpn"
            commit("backend", json("backend" to backend))
            assertEquals(backend, host.setup.backend)
            if (backend != "vpn") commit("backend", json("backend" to "vpn"))
            commit("https", json("httpsPolicy" to HttpsPolicy(only = listOf("*.stage.test")).toJson()))
            assertEquals("*.stage.test", host.httpsPolicy.only.single())
            val rules = JSONArray("""[{"ID":"r2","Action":"response","Code":503,"Enabled":true}]""")
            commit("rules", json("rules" to rules))
            assertEquals("r2", host.config("debug").getJSONArray("Rules").objects().single().str("ID"))
            commit("analysis", json("presets" to JSONArray("""[{"Name":"查找","Order":"NEWEST","Text":{"Term":"orders","Field":"all"}}]""")))
            assertEquals("orders", host.analysisSettings.presets.single().search?.term)
            val a = UserScript(id = "first", name = "第一", source = "response.status = 202")
            val b = UserScript(id = "second", name = "第二", changes = listOf(Rewrite(RewriteKind.BODY, value = "sample"))).generated()
            commit("extensions", json("scripts" to JSONArray(listOf(a.toLocalJson(), b.toLocalJson()))))
            commit("extensions", json("scripts" to JSONArray(listOf(a.copy(enabled = true).toLocalJson(), b.toLocalJson())),
                "rewriteOrder" to json("request" to JSONArray(), "response" to JSONArray(listOf(b.extensionKey, a.extensionKey)))))
            assertEquals(listOf(b.extensionKey, a.extensionKey), host.readRewriteOrder()[RewriteStage.RESPONSE]?.take(2))
            assertEquals(b, host.readScripts().last())
            assertEquals("first", host.config("debug").getJSONArray("Scripts").objects().single().str("ID"))
            val allow = UserScript(id = "permit", name = "放行", response = false, source = "",
                host = "api.example.com", changes = listOf(Rewrite(RewriteKind.ALLOW)))
            commit("extensions", json("scripts" to JSONArray(listOf(allow.toLocalJson()))))
            assertEquals(allow, host.readScripts().single())
            assertEquals(0, host.config("debug").getJSONArray("Scripts").length())
            commit("extensions", json("scripts" to JSONArray(listOf(allow.copy(enabled = true).toLocalJson()))))
            assertEquals(allow.copy(enabled = true), host.readScripts().single())
            val runtime = host.config("debug")
            assertEquals("allow", runtime.getJSONArray("Scripts").objects().single().str("Action"))
            assertEquals("r2", runtime.getJSONArray("Rules").objects().single().str("ID"))
            assertEquals(target, store.saved)
            assertFalse(host.running)
        } finally {
            pc.revoke()
            Bridge.invoke("remoteStop")
            runBlocking(Dispatchers.Main) {
                original.forEach { (domain, config) ->
                    if (domain != "sources" && store.config(domain).toString() != config.toString())
                        assertTrue(store.saveDomain(domain, config))
                }
                host.remote.refresh()
            }
        }
    }
}

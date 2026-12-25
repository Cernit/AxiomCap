package dev.axiomcap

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
            "presets" to """[{"Name":"saved","Order":"SIZE","Selected":"SECRET","Text":{"Term":"err","Field":"all","IDs":["SECRET"]}}]""",
            "sources" to """[{"url":"file:///local","key":"test"}]""",
        )
        val docs = prefs.readWorkspace(extra = raw).getJSONObject("Domains")
        fun config(domain: String) = docs.getJSONObject(domain).getJSONObject("config")
        assertEquals("vpn", config("backend").str("backend"))
        assertTrue(config("https").getJSONObject("httpsPolicy").getBoolean("Bypass"))
        assertEquals(0, config("rules").getJSONArray("rules").length())
        assertEquals(0, config("sources").getJSONArray("sources").length())
        assertFalse(docs.toString().contains("SECRET"))
        assertEquals("err", FilterPreset.from(config("analysis").getJSONArray("presets").getJSONObject(0)).search?.term)
        assertEquals(listOf("plugin:legacy.test", "script:a"),
            config("extensions").getJSONObject("rewriteOrder").rewriteOrder()[RewriteStage.RESPONSE])
    }

    @Test fun approvedDomainsReachTheSamePreferencesAndRuntime() {
        val host = app
        val store = host.workspace
        runBlocking { host.plugins.awaitReady() }
        check(!host.running && !host.busy && Bridge.invoke("remoteStatus").getInt("port") == 0)
        val original = configLabels.keys.associateWith { store.config(it).copy() }
        val guard = host.guardTarget
        val target = store.saved
        val port = Bridge.invoke("remoteStart", "Path" to host.recordings.root).getInt("port")
        var token = ""
        fun call(op: String, body: Json, status: Int = 200) = post(port, op, body, token, status)
        fun commit(domain: String, patch: Json) {
            val selector = json("domain" to domain)
            val base = call("config_get", selector).getString("savedRevision")
            val request = json("domain" to domain, "expectedRevision" to base, "patch" to patch)
            val preview = call("config_preview", request).getJSONObject("change")
            val apply = json("expectedRevision" to base, "confirmationId" to preview.getString("confirmationId"))
            assertEquals("pending", call("config_apply", apply).getJSONObject("change").str("state"))
            assertEquals(base, store.revision(domain))
            runBlocking(Dispatchers.Main) {
                host.remote.refresh()
                val peer = host.remote.state.peers.single()
                store.decide(peer, requireNotNull(peer.change), true)
                withTimeout(5000) { while (store.saving) delay(20) }
            }
            val view = call("config_get", selector)
            assertEquals("saved", view.getJSONObject("change").str("state"))
            assertNotEquals(base, view.str("savedRevision"))
            val reload = store.readStored().getJSONObject("Domains").getJSONObject(domain)
            assertEquals(view.str("savedRevision"), reload.str("savedRevision"))
            assertEquals(view.getJSONObject("config").toString(), reload.getJSONObject("config").toString())
            assertEquals("revision_conflict", call("config_preview", request, 409).str("error"))
        }
        try {
            token = call("pair", json("client" to "web")).getString("token")
            val peer = Bridge.invoke("remoteStatus").getJSONArray("peers").getJSONObject(0)
            Bridge.invoke("remoteApprove", "ID" to peer.str("id"), "ConfigAccess" to "edit", "ConfigDomains" to JSONArray(configLabels.keys))
            assertEquals(configLabels.keys, call("capabilities", json()).getJSONArray("configDomains").strings())
            assertFalse(call("config_get", json()).getJSONObject("config").has("scripts"))
            val backend = if (host.setup.backend == "vpn") "ecapture" else "vpn"
            commit("backend", json("backend" to backend))
            assertEquals(backend, host.setup.backend)
            if (backend != "vpn") commit("backend", json("backend" to "vpn"))
            commit("https", json("httpsPolicy" to HttpsPolicy(only = listOf("*.stage.test")).toJson()))
            assertEquals("*.stage.test", host.httpsPolicy.only.single())
            val rules = JSONArray("""[{"ID":"r1","Action":"block","Host":"domain.test","Enabled":true},
                {"ID":"r2","Action":"response","Code":503,"Enabled":true}]""")
            commit("rules", json("rules" to rules))
            assertEquals("r1", host.config("guard").getJSONArray("Rules").objects().single().str("ID"))
            assertEquals("r2", host.config("debug").getJSONArray("Rules").objects().single().str("ID"))
            commit("analysis", json("scope" to JSONArray().put(ScopeRule("domain.test").toJson()),
                "presets" to JSONArray("""[{"Name":"查找","Order":"NEWEST","Text":{"Term":"orders","Field":"all"}}]""")))
            assertEquals("domain.test", host.analysisSettings.scope.rules.single().address)
            assertEquals("orders", host.analysisSettings.presets.single().search?.term)
            val a = UserScript(id = "first", name = "第一", source = "response.status = 202")
            val b = UserScript(id = "second", name = "第二", changes = listOf(Rewrite(RewriteKind.BODY, value = "sample"))).generated()
            commit("extensions", json("scripts" to JSONArray(listOf(a.toLocalJson(), b.toLocalJson()))))
            commit("extensions", json("scripts" to JSONArray(listOf(a.copy(enabled = true).toLocalJson(), b.toLocalJson())),
                "rewriteOrder" to json("request" to JSONArray(), "response" to JSONArray(listOf(b.extensionKey, a.extensionKey)))))
            assertEquals(listOf(b.extensionKey, a.extensionKey), host.readRewriteOrder()[RewriteStage.RESPONSE]?.take(2))
            assertEquals(b, host.readScripts().last())
            assertEquals("first", host.config("debug").getJSONArray("Scripts").objects().single().str("ID"))
            assertEquals(0, host.config("guard").getJSONArray("Scripts").length())
            assertEquals(target, store.saved)
            assertEquals(guard, host.guardTarget)
            assertFalse(host.running)
        } finally {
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

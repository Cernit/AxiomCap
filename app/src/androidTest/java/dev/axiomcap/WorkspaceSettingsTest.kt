package dev.axiomcap

import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceSettingsTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp

    @Test fun legacyImportAndFailedCommitPreserveScope() {
        val prefs = app.getSharedPreferences("workspaceFixture", 0)
        try {
            prefs.edit().clear().putString("target", "dev.old").putString("unrelated", "keep").commit()
            assertEquals("dev.old", prefs.readWorkspace().str("GuardTarget"))
            val before = prefs.all
            var failures = 1
            val failing = object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    val real = prefs.edit()
                    return object : SharedPreferences.Editor by real {
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                            real.putString(key, value)
                            return this
                        }
                        override fun commit(): Boolean {
                            val committed = real.commit()
                            return failures-- <= 0 && committed
                        }
                    }
                }
            }
            val proposed = SavedWorkspace(CaptureApps.All, listOf(AppGroup("测试", setOf("dev.test"))),
                RecordingOptions(32, 64), "ab".repeat(12))
            val patch = json("target" to proposed.apps.selection(), "groups" to proposed.groups.groupsJson(),
                "recording" to proposed.limits.limits())
            assertFalse(writeWorkspace(failing, proposed, patch))
            assertEquals(before, prefs.all)
            failures = 1
            assertFalse(writeDocument(failing, mapOf("extensionsRevision" to "cd".repeat(12),
                "scripts" to "[]", "rewriteOrder" to "{}")))
            assertEquals(before, prefs.all)
            failures = 2
            val error = runCatching { writeWorkspace(failing, proposed, patch) }.exceptionOrNull()
            assertTrue(error is IllegalStateException && error.message.orEmpty().contains("无法确认"))
            assertEquals(before, prefs.all)
            prefs.edit().putString("guardTarget", "dev.guard").putInt("captureApps", 42).commit()
            assertFalse(CaptureApps.read(prefs).ready)
            assertEquals("dev.guard", prefs.readWorkspace().str("GuardTarget"))
            assertTrue(writeWorkspace(prefs, proposed, patch))
            val reload = prefs.readWorkspace()
            assertEquals("dev.guard", reload.str("GuardTarget"))
            assertEquals(proposed, SavedWorkspace(reload.getJSONObject("Config"), reload.str("Revision")))
        } finally {
            prefs.edit().clear().commit()
        }
    }

    @Test fun webChangeAutoSavesAndSurvivesReload() {
        val host = app
        val original = host.workspace.saved
        val preferences = host.getSharedPreferences("workspace", 0)
        if (preferences.contains("workspaceRevision")) {
            assertEquals(preferences.getString("workspaceRevision", null), original.revision)
        }
        val guard = host.guardTarget
        val setup = host.setup
        check(!host.running && !host.busy && Bridge.invoke("remoteStatus").getInt("port") == 0)
        val port = startTestRemote(host)
        val pc = RemoteComputer()
        fun call(op: String, data: Json = json(), status: Int = 200) = pc.post(port, op, data, status)
        try {
            pc.pair(port)
            call("capture_status")
            val view = call("config_get")
            assertEquals(original.revision, view.str("savedRevision"))
            assertFalse(view.getJSONObject("config").has("guardTarget"))
            val groups = listOf(AppGroup("阶段 4 测试", setOf("dev.test.app"))) + original.groups
            val preview = json("expectedRevision" to original.revision, "patch" to json("groups" to groups.groupsJson()))
            val change = call("config_preview", preview).getJSONObject("change")
            val apply = json("expectedRevision" to original.revision, "confirmationId" to change.str("confirmationId"))
            assertEquals("pending", call("config_apply", apply).getJSONObject("change").str("state"))
            val saved = pc.await(port, "config_get", json()) { it.getJSONObject("change").str("state") == "saved" }
            assertEquals("saved", saved.getJSONObject("change").str("state"))
            assertEquals(groups, host.appGroups)
            val reload = host.getSharedPreferences("workspace", 0).readWorkspace()
            assertEquals(host.workspace.saved, SavedWorkspace(reload.getJSONObject("Config"), reload.str("Revision")))
            assertEquals(host.workspace.saved.revision, saved.str("savedRevision"))
            assertEquals("revision_conflict", call("config_preview", preview, 409).str("error"))
            assertEquals(guard, host.guardTarget)
            assertEquals(setup, host.setup)
            assertFalse(host.running)
        } finally {
            pc.revoke()
            Bridge.invoke("remoteStop")
            runBlocking(Dispatchers.Main) {
                if (host.appGroups != original.groups) host.saveAppGroups(original.groups)
                host.remote.refresh()
            }
            assertEquals(original.groups, host.appGroups)
        }
    }
}

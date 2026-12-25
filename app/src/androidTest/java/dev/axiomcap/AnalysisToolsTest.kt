package dev.axiomcap

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

internal fun analysisExamples() = InstrumentationRegistry.getInstrumentation().context.assets
    .open("analysis-tools.json").bufferedReader().use { Json(it.readText()) }

// Compare the actual Android editor and decoder commands with the public
// inputs. Both sides consume the byte-for-byte fixtures used on the desktop.
@RunWith(AndroidJUnit4::class)
class AnalysisToolsTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp
    private val examples = analysisExamples()
    private fun read(name: String, input: Json) =
        Bridge.invoke(name, "Path" to app.recordings.root, "Read" to input)

    @Test fun transformAndSmartStepsMatchAndroidDecoder() {
        val transform = examples.getJSONObject("transform")
        val input = Base64.decode(transform.str("data"), Base64.DEFAULT)
        val actual = transformBytes(transform.str("action"), input).pluginData()
        val result = read("bytes_transform", transform)
        assertEquals(examples.getJSONObject("transformed").toString(), result.toString())
        assertEquals(actual, result.getJSONArray("steps").getJSONObject(0).str("data"))

        val smart = examples.getJSONObject("smart")
        val android = Bridge.invoke("smartDecode", "Data" to smart.str("data"), "MaxSteps" to smart.getInt("maxSteps"))
            .getJSONArray("Steps").objects()
        val decoded = read("bytes_smart_decode", smart)
        assertEquals(examples.getJSONObject("decoded").toString(), decoded.toString())
        val steps = decoded.getJSONArray("steps").objects()
        assertEquals(android.map { it.str("Codec") + ".decode" }, steps.map { it.str("action") })
        assertEquals(android.map { it.str("Data") }, steps.map { it.str("data") })
    }

    @Test fun shopRuleAndScriptUseTheSameOriginalResponse() {
        val preview = app.readSessionFile(SessionFormat.HAR, null)
        val session = app.readSessionFile(SessionFormat.HAR, null, preview).getString("Session")
        try {
            val row = runBlocking(Dispatchers.Main) {
                app.refresh()
                app.rows.single { it.str("Session") == session && it.optInt("Code") == 503 }
            }
            val rule = examples.getJSONObject("rule")
            val sample = json("Host" to row.str("Host"), "Path" to row.str("Path"), "Method" to row.str("Method"),
                "Code" to row.optInt("Code"))
            val summary = read("workspaceRulePreview", json("Rule" to rule, "Samples" to JSONArray().put(sample)))
            assertEquals("match", summary.getJSONArray("results").getString(0))
            val script = examples.getJSONObject("script")
            val editor = script.copy().put("Action", script.getString("stage"))
            editor.remove("stage")
            Bridge.invoke("checkScript", "Script" to editor)
            val local = Bridge.invoke("testScript", "Script" to editor, "ID" to row.str("ID"))
            assertEquals(examples.str("log"), local.str("Log").trim())
            assertTrue(local.getBoolean("Matches") && local.getBoolean("Changed"))
            assertTrue(read("scripts_check", json("script" to script)).getBoolean("valid"))
            for (source in listOf("workingSet", "closedHistory")) {
                val page = read("records_list", json("sessionId" to session, "source" to source,
                    "filter" to json("upstreamCode" to 503)))
                val ref = page.getJSONArray("items").objects().single().getJSONObject("ref")
                val lookup = json("source" to source, "version" to page.getString("version"), "ref" to ref)
                assertEquals("match", read("rules_preview", lookup.copy().put("rule", rule)).str("result"))
                val tested = read("scripts_test", lookup.copy().put("script", script)).getJSONObject("preview")
                assertEquals(local.str("Log"), tested.str("log"))
                assertEquals(local.getJSONObject("Before").toString(), tested.getJSONObject("before").toString())
                assertEquals(local.getJSONObject("After").toString(), tested.getJSONObject("after").toString())
                assertEquals(202, tested.getJSONObject("after").getInt("status"))
                assertEquals(503, read("records_get", lookup).getInt("upstreamCode"))
            }
        } finally {
            Bridge.invoke("recordDelete", "Path" to app.recordings.root, "Session" to session)
            runBlocking(Dispatchers.Main) { app.refresh() }
        }
    }
}

package dev.axiomcap

import android.util.Base64
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkflowTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test
    fun labScreen() {
        val app = ui.activity.application as CapApp
        val original = app.setup
        try {
            ui.runOnIdle {
                app.configure(Setup("lab"))
                app.start("debug")
                app.tab = 0
            }
            ui.onNodeWithText("GET /ads").performClick()
            ui.waitUntil(5000) { app.receipt.startsWith("客户端收到") }
            ui.onNodeWithText("客户端收到", substring = true).assertIsDisplayed()
        } finally {
            ui.runOnIdle {
                app.stop()
                app.configure(original)
            }
        }
    }

    @Test
    fun observationCannotPauseOrRewrite() {
        val data =
            "GET /items?page=1 HTTP/1.1\r\nHost: api.test\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n[]"
        val observed =
            Bridge.invoke(
                "import",
                "Action" to "https",
                "Data" to Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP),
            )
        val row = Bridge.invoke("detail", "ID" to observed.str("ID"))
        assertFalse(row.ticket())
        assertTrue(row.optBoolean("CanReplay"))
        assertEquals("https://api.test/items?page=1", row.getJSONObject("Request").str("URL"))
        Bridge.invoke("delete", "Session" to observed.str("Session"))
    }

    @Test
    fun captureEditArchiveReplay() {
        val rule =
            json("Enabled" to true, "Action" to "response", "Path" to "/items", "ID" to "pause")
        val setup = json("Mode" to "debug", "Backend" to "lab", "Rules" to JSONArray().put(rule))
        fun stop() {
            Bridge.invoke("switch", "Config" to json("Mode" to "off"))
        }
        fun waitFor(predicate: (Json) -> Boolean): Json {
            repeat(100) {
                Bridge.invoke("snapshot")
                    .getJSONArray("Rows")
                    .objects()
                    .firstOrNull(predicate)
                    ?.let {
                        return it
                    }
                Thread.sleep(40)
            }
            error("record did not reach expected state")
        }
        val file = File.createTempFile("roundtrip", ".json", ui.activity.cacheDir)
        try {
            Bridge.invoke("switch", "Config" to setup)
            val call =
                CompletableFuture.supplyAsync { Bridge.invoke("sample", "Path" to "/items?page=1") }
            val row = waitFor { it.ticket() }
            assertFalse(call.isDone)
            val edited =
                json(
                    "Code" to 200,
                    "Body" to Base64.encodeToString("[]".toByteArray(), Base64.NO_WRAP),
                )
            Bridge.invoke(
                "resolve",
                "Action" to "修改放行",
                "Token" to row.str("Ticket"),
                "Edit" to edited,
            )
            assertTrue(call.get(5, TimeUnit.SECONDS).str("Result").endsWith("[]"))
            stop()
            val id = row.str("Session")
            file.writeBytes(Bridge.bytes("archive", "Session" to id))
            Bridge.invoke("delete", "Session" to id)
            Bridge.invoke("open", "Path" to file.path)
            val stored = Bridge.invoke("detail", "ID" to row.str("ID"))
            assertNotEquals(
                stored.getJSONObject("Delivered").str("Body"),
                stored.getJSONObject("Response").str("Body"),
            )
            val copy =
                stored
                    .getJSONObject("Request")
                    .copy()
                    .put("URL", "http://lab.axiom.test/items?page=2")
            val child = Bridge.invoke("replay", "Original" to stored, "Edit" to copy)
            val result = waitFor { it.str("ID") == child.str("ID") && it.str("State") == "已完成" }
            assertEquals(row.str("ID"), result.str("Parent"))
            val detail = Bridge.invoke("detail", "ID" to result.str("ID"))
            val body =
                String(Base64.decode(detail.getJSONObject("Response").str("Body"), Base64.DEFAULT))
            assertEquals("2", Json(body).str("page"))
        } finally {
            file.delete()
            stop()
        }
    }
}

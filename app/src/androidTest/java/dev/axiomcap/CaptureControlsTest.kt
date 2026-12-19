package dev.axiomcap

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureControlsTest {
    @Test
    fun simulatedExchangesKeepLabelsAndStayOutOfLatencyStatsWithoutThePlugin() {
        val actual = json("Code" to 200, "State" to "已完成", "Duration" to 20)
        val simulated = actual.copy().put("Duration", 4000).put("Simulation",
            json("DelayMs" to 375, "UpKiB" to 32, "DownKiB" to 128))
        assertEquals("375 ms · ↑ 32 KiB/s · ↓ 128 KiB/s", simulated.simulationLabel())
        val stats = Latencies(listOf(actual, simulated))
        assertEquals(1, stats.count)
        assertEquals(20L, stats.percentile(95))
        simulated.put("Simulation", json("DelayMs" to 15000, "Disconnect" to true))
        assertEquals("上游前中断 · 等待 15000 ms", simulated.simulationLabel())
    }

    @Test
    fun marksUseStartInclusiveEndExclusiveAndNeverLeakByDefault() {
        val marks = listOf(CaptureMoment("a", "start", 20), CaptureMoment("b", "end", 40))
        val rows = listOf(10L, 20L, 30L, 40L).map {
            json("ID" to "row-$it", "Session" to "markers", "Protocol" to "DNS", "At" to it)
        }
        val filter = RecordFilter(since = 20, until = 40)
        assertEquals(listOf(20L, 30L), filter.select(rows, 0).map { it.optLong("At") })
        assertEquals(marks[0], momentPositions(rows, marks, true)[1]?.single())
        assertEquals(marks[1], momentPositions(rows, marks, true)[3]?.single())
        assertEquals(marks[0], momentPositions(rows.reversed(), marks, false)[3]?.single())
        assertEquals(marks[1], momentPositions(rows.reversed(), marks, false)[1]?.single())
        val input = json("Version" to 1, "Rows" to JSONArray(rows), "Moments" to JSONArray(marks.map {
            json("ID" to it.id, "Label" to it.label, "At" to it.at)
        })).toString().toByteArray()
        for (mask in listOf(true, false)) {
            val copy = exportCopy(input, mask)
            assertEquals(2, copy.comments)
            assertFalse(Json(String(copy.data)).has("Moments"))
            assertEquals(marks, Json(String(exportCopy(input, mask, true).data)).moments())
        }
    }

    @Test
    fun damagedHttpsSettingsKeepTrafficEncrypted() {
        val policy = HttpsPolicy(only = listOf("*.example.test"), exclude = listOf("private.example.test"))
        assertEquals(policy, HttpsPolicy.read(policy.toJson().toString()))
        assertEquals(HttpsPolicy(), HttpsPolicy.read(null))
        for (raw in listOf("?", "{}", policy.copy(exclude = listOf("https://wrong.test")).toJson().toString())) {
            assertTrue(HttpsPolicy.read(raw).bypass)
        }
    }

    @Test
    fun tileTicketsAreSingleUseAndRejectExternalIntents() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp
        val valid = TileLaunch.create(app)
        assertNull(TileLaunch.consume(Intent()))
        assertNull(TileLaunch.consume(Intent().putExtra("captureTicket", "forged")))
        assertEquals(if (app.debug) "off" else "debug", TileLaunch.consume(valid))
        assertNull(TileLaunch.consume(valid))
    }
}

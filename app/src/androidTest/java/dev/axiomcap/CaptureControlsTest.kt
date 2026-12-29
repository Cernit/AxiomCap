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
    fun committedPacketsRequireSameBackendAndSingleTarget() {
        fun config() = json("Mode" to "debug", "Backend" to "vpn", "Target" to "dev.netlab", "Recording" to json())
        val launch = json("Backend" to "vpn", "Target" to "dev.netlab", "ServerFirstPort" to 9000)
        for (c in listOf(config().put("Target", ""), config().put("Target", "dev.other"),
            config().put("Backend", "tproxy"), config().put("Backend", "ecapture"),
            config().put("Apps", json()))) {
            assertTrue(runCatching { c.applyPacketOptions(launch) }.isFailure)
            assertFalse(c.getJSONObject("Recording").has("Packets"))
        }
        val c = config()
        val recording = c.getJSONObject("Recording")
        c.applyPacketOptions(launch)
        assertTrue(recording.getBoolean("Packets"))
        assertEquals(9000, recording.getInt("ServerFirstPort"))
        c.applyPacketOptions(json("Target" to "dev.netlab", "Backend" to "vpn"))
        assertTrue(recording.getBoolean("Packets"))
        assertFalse(recording.has("ServerFirstPort"))
        c.applyPacketOptions(launch)
        c.applyPacketOptions(null)
        assertFalse(recording.has("Packets"))
        assertFalse(recording.has("ServerFirstPort"))
        for (p in listOf(-1, 53, 65536)) {
            assertNull(p.toString().validServerFirstPort())
            assertTrue(runCatching { c.applyPacketOptions(launch.copy().put("ServerFirstPort", p)) }.isFailure)
        }
        val root = config().put("Backend", "tproxy")
        val rootLaunch = launch.copy().put("Backend", "tproxy")
        root.applyPacketOptions(rootLaunch)
        assertTrue(root.getJSONObject("Recording").getBoolean("Packets"))
        assertEquals(9000, root.getJSONObject("Recording").getInt("ServerFirstPort"))
        assertTrue(runCatching { c.applyPacketOptions(rootLaunch) }.isFailure)
        assertTrue(runCatching { root.applyPacketOptions(launch) }.isFailure)
        assertFalse(root.getJSONObject("Recording").has("Packets"))
        assertEquals("dev.netlab", Setup("tproxy", target = "dev.netlab").packetApp)
        assertEquals("", Setup("ecapture", target = "dev.netlab").packetApp)
    }

    @Test
    fun packetStatusKeepsLocalLossSeparateFromOrdinaryRecords() {
        val m = json("ID" to "test", "Count" to 3)
        assertNull(m.asRecordingStatus()!!.packets)
        m.put("Packets", json("Count" to 200000, "Flows" to 3, "QueueDrops" to 5,
            "FlowDrops" to 1, "StorageDrops" to 2, "Invalid" to 1))
        val status = m.asRecordingStatus()!!
        assertEquals(3, status.count)
        assertEquals(200000L, status.packets!!.count)
        assertEquals(9L, status.packets!!.missed)
        assertEquals("本机漏记 9 个包", status.warning)
        assertNull(status.payloadCount)
        m.put("Payloads", json("Count" to 181L, "QueueDrops" to 1, "StorageDrops" to 2))
        val contents = m.asRecordingStatus()!!
        assertEquals(181L, contents.payloadCount)
        val mixed = "本机会话漏记 3 段连接内容（录制队列满 1 段，未能存盘 2 段）"
        assertEquals(mixed, contents.payloadWarning)
        assertEquals("$mixed · 本机漏记 9 个包", contents.warning)
        m.put("Payloads", json("QueueDrops" to 495))
        assertEquals("本机会话漏记 495 段连接内容（录制队列已满）", m.asRecordingStatus()!!.payloadWarning)
        m.put("Payloads", json("StorageDrops" to 2, "Issue" to "连接内容已达存储上限"))
        assertEquals("本机会话漏记 2 段连接内容 · 连接内容已达存储上限", m.asRecordingStatus()!!.payloadWarning)
        m.put("Payloads", json("StorageDrops" to 1))
        assertEquals("本机会话漏记 1 段连接内容（达到存储上限或写入失败）", m.asRecordingStatus()!!.payloadWarning)
        m.put("Payloads", json("Issue" to "连接内容写入失败"))
        assertEquals("连接内容写入失败", m.asRecordingStatus()!!.payloadWarning)
        m.put("Payloads", json("Count" to 17))
        assertEquals("", m.asRecordingStatus()!!.payloadWarning)
        assertEquals("记录中断", json("Gap" to true, "Interval" to 7).packetInterval())
    }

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
    fun marksUseStartInclusiveEndExclusiveAndExportWithComments() {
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
        val copy = exportCopy(input)
        assertEquals(2, copy.comments)
        assertEquals(marks, Json(String(copy.data)).moments())
        assertFalse(Json(String(exportCopy(input, includeComments = false).data)).has("Moments"))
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

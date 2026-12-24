package dev.netlab

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Test

// Use the real NetLab sender under its own UID. One scheduled GET per slot.
// Disable retries so missing or duplicate deliveries cannot be hidden.
class TrafficTest {
    @Test fun send() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "dev.netlab.phase7")
        val args = InstrumentationRegistry.getArguments()
        val run = args.getString("run")!!
        require(run.matches(Regex("[0-9a-f]{12}")))
        val base = Target.lan(args.getString("host")!!).base
        val count = args.getString("count")!!.toInt()
        val interval = args.getString("interval")!!.toLong()
        require(count in 1..10000 && interval in 10..10000)
        // Each request closes its connection. Retain the local TCP port so
        // a later connect timeout can be checked for source port reuse.
        val ports = object : EventListener() {
            @Volatile var current = 0
            override fun connectionAcquired(call: Call, connection: Connection) {
                current = connection.socket().localPort
            }
        }
        val transport = Transport(OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false)
            .eventListener(ports).build())
        val output = File(app.cacheDir, run)
        val start = SystemClock.elapsedRealtime()
        output.bufferedWriter().use { out ->
            repeat(count) { i ->
                val path = "/phase7/$run/$i"
                val request = Request.Builder().url(base + path).header("Connection", "close").build()
                delay(start + i * interval - SystemClock.elapsedRealtime())
                val offset = SystemClock.elapsedRealtime() - start
                ports.current = 0
                val result = transport.send(HttpSample("Phase 7", request, waitForBreakpoints = count == 1), run)
                out.write(JSONObject().put("path", path).put("id", result.id).put("ms", result.elapsedMs)
                    .put("port", ports.current)
                    .put("offset", offset).put("code", result.response?.code).put("error", result.error ?: result.difference).toString())
                out.newLine()
                out.flush()
            }
            delay(start + count * interval - SystemClock.elapsedRealtime())
        }
    }
}

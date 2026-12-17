package dev.axiomcap.probe

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Separate UID for the emulator acceptance test. Never packaged inside AxiomCap. */
class Probe : Activity() {
    private val requests = Executors.newFixedThreadPool(4)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (
            Build.VERSION.SDK_INT >= 37 &&
                checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) !=
                    PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_LOCAL_NETWORK), 1)
        }
        val panel =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 180, 48, 32)
            }
        val result =
            TextView(this).apply {
                textSize = 17f
                setTextIsSelectable(true)
            }
        panel.addView(
            TextView(this).apply {
                setText(R.string.app_name)
                textSize = 28f
            }
        )
        panel.addView(TextView(this).apply { setText(R.string.endpoint) })
        for (path in listOf("/items?page=1", "/ads", "/feed", "/large")) {
            panel.addView(
                Button(this).apply {
                    text = getString(R.string.get_path, path)
                    setOnClickListener {
                        result.append("\n$path …\n")
                        requests.execute {
                            val response =
                                runCatching {
                                        val c =
                                            URL("http://10.0.2.2:8888$path").openConnection()
                                                as HttpURLConnection
                                        try {
                                            c.connectTimeout = 8000
                                            c.readTimeout = 135000
                                            c.setRequestProperty("Connection", "close")
                                            val code = c.responseCode
                                            val body =
                                                if (code >= 400) c.errorStream else c.inputStream
                                            "$code · " +
                                                body?.bufferedReader()?.use { input ->
                                                    // Drain the whole response so the capture can finish,
                                                    // without laying out a multi-MiB line in TextView.
                                                    val preview = StringBuilder()
                                                    val buf = CharArray(4096)
                                                    var chars = 0L
                                                    while (true) {
                                                        val n = input.read(buf)
                                                        if (n < 0) break
                                                        if (preview.length < 256)
                                                            preview.append(buf, 0, minOf(n, 256 - preview.length))
                                                        chars += n
                                                    }
                                                    preview.toString() + if (chars > 256) "… ($chars chars)" else ""
                                                }
                                        } finally {
                                            c.disconnect()
                                        }
                                    }
                                    .getOrElse { it.message ?: "Connection failed" }
                            runOnUiThread { result.append("$response\n") }
                        }
                    }
                }
            )
        }
        panel.addView(result)
        setContentView(panel)
    }

    override fun onDestroy() {
        requests.shutdownNow()
        super.onDestroy()
    }
}

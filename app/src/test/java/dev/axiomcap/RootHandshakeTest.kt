package dev.axiomcap

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

// A process with scripted streams exercises the production handshake. No
// shell, Root manager, Android permission or network access is involved.
class RootHandshakeTest : LocalizedTest() {
    private class Reply(stdout: String, stderr: String, val brokenPipe: Boolean = false) : Process() {
        private val out = stdout.byteInputStream()
        private val err = stderr.byteInputStream()
        private val sink = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (brokenPipe) throw IOException("broken pipe")
                super.write(b, off, len)
            }
        }
        override fun getOutputStream() = sink
        override fun getInputStream() = out
        override fun getErrorStream() = err
        override fun isAlive() = false
        override fun exitValue() = 1
        override fun waitFor() = 1
        override fun waitFor(timeout: Long, unit: TimeUnit) = true
        override fun destroy() = Unit
    }

    private fun failure(stdout: String, stderr: String = "", brokenPipe: Boolean = false) =
        runCatching { RootProxy.start(Reply(stdout, stderr, brokenPipe), "test").close() }.exceptionOrNull()
            ?: error("unexpected success")

    @Test fun acceptsReadyRegardlessOfAdvisories() {
        RootProxy.start(Reply("READY\n", "warning\n"), "test").close()
    }

    @Test fun explicitDenialIsRecognizedBeforeTheHandshake() {
        assertTrue(failure("ERR ROOT_REQUIRED\n") is RootAccessDenied)
        assertTrue(failure("su: request rejected\n") is RootAccessDenied)
        assertTrue(failure("", "su: Permission denied\n", brokenPipe = true) is RootAccessDenied)
        assertTrue(failure("", "access denied\n") is RootAccessDenied)
    }

    @Test fun operationalFaultsAreNotPermissionDenials() {
        assertFalse(failure("") is RootAccessDenied)
        assertFalse(failure("", "su: internal error\n", brokenPipe = true) is RootAccessDenied)
        assertFalse(failure("ERR 无法确认当前用户\n") is RootAccessDenied)
        assertFalse(failure("ERR 无可用的 Root 转发路径\n", "permission denied\n") is RootAccessDenied)
        assertFalse(failure("", "cannot open path: Permission denied\n") is RootAccessDenied)
    }

    @Test fun lazyTunFallbackResetsAndRePreparesBeforeCommit() {
        val toScript = PipedOutputStream()
        val scriptIn = PipedInputStream(toScript)
        val fromScript = PipedOutputStream()
        val scriptOut = PipedInputStream(fromScript)
        val captured = mutableListOf<String>()
        val responder = Thread {
            scriptIn.bufferedReader().use { r ->
                fromScript.bufferedWriter().use { w ->
                    w.write("READY\n")
                    w.flush()
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.startsWith("#")) continue
                        captured += line
                        when {
                            line.startsWith("SETUP ") && line.contains(" 0 default ") -> w.write("OK redirect direct direct direct\n")
                            line.startsWith("SETUP ") && line.contains(" 1 default ") -> w.write("OK redirect tun tun tun\n")
                            line == "RESET" || line == "COMMIT" -> w.write("OK\n")
                            line == "STOP" -> {
                                w.write("OK\n")
                                w.flush()
                                break
                            }
                        }
                        w.flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val fakeProcess = object : Process() {
            @Volatile var alive = true
            override fun getOutputStream() = toScript
            override fun getInputStream() = scriptOut
            override fun getErrorStream() = ByteArrayOutputStream().toByteArray().inputStream()
            override fun isAlive() = alive
            override fun exitValue() = 0
            override fun waitFor() = 0
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                alive = false
                return true
            }
            override fun destroy() { alive = false }
        }

        val proxy = RootProxy.start(fakeProcess, "# test")
        try {
            val first = proxy.prepareSetup(10100, AppMode.INCLUDE, setOf(10200), 38001, 0, tunReady = false)
            assertFalse(first.complete)
            assertNull(proxy.coverage)
            proxy.resetPrepared()
            val second = proxy.prepareSetup(10100, AppMode.INCLUDE, setOf(10200), 38001, 0, tunReady = true)
            assertTrue(second.complete)
            proxy.commitSetup(second)
            assertEquals(second, proxy.coverage)
        } finally {
            proxy.close()
        }
        responder.join(2_000)

        assertEquals(
            listOf(
                "SETUP 10100 include:10200 38001 0 0 default none",
                "RESET",
                "SETUP 10100 include:10200 38001 0 1 default none",
                "COMMIT",
                "STOP",
            ),
            captured,
        )
    }
}

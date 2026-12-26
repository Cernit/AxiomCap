package dev.axiomcap

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

// A process with scripted streams exercises the production handshake. No
// shell, Root manager, Android permission or network access is involved.
class RootHandshakeTest {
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
}

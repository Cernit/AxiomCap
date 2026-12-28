package dev.axiomcap

import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LocalProxyTest {
    @Test
    fun parsesLoopbackHostsAndRejectsExternalOrInvalidTargets() {
        assertEquals(
            listOf(LocalProxyEndpoint(4, "127.0.0.1", 7890)),
            parseLoopbackProxyHostPort("127.0.0.1", 7890),
        )
        assertEquals(
            listOf(LocalProxyEndpoint(4, "127.0.0.2", 10809)),
            parseLoopbackProxyHostPort("127.0.0.2", 10809),
        )
        assertEquals(
            listOf(
                LocalProxyEndpoint(4, "127.0.0.1", 7890),
                LocalProxyEndpoint(6, "::1", 7890),
            ),
            parseLoopbackProxyHostPort("localhost", 7890),
        )
        assertEquals(
            listOf(
                LocalProxyEndpoint(4, "127.0.0.1", 7890),
                LocalProxyEndpoint(6, "::1", 7890),
            ),
            parseLoopbackProxyHostPort("LOCALHOST.", 7890),
        )
        assertEquals(
            listOf(LocalProxyEndpoint(6, "::1", 7890)),
            parseLoopbackProxyHostPort("::1", 7890),
        )
        assertEquals(
            listOf(LocalProxyEndpoint(6, "::1", 7890)),
            parseLoopbackProxyHostPort("[::1]", 7890),
        )
        assertEquals(
            listOf(LocalProxyEndpoint(6, "::1", 7890)),
            parseLoopbackProxyHostPort("0:0:0:0:0:0:0:1", 7890),
        )
        assertEquals(
            listOf(LocalProxyEndpoint(4, "127.0.0.1", 7890)),
            parseLoopbackProxyHostPort("::ffff:127.0.0.1", 7890),
        )
        assertEquals(
            listOf(LocalProxyEndpoint(4, "127.0.0.1", 7890)),
            parseLoopbackProxyHostPort("[::ffff:127.0.0.1]", 7890),
        )

        // Non-loopback or malformed entries must not enter the loopback allowlist.
        assertTrue(parseLoopbackProxyHostPort("192.168.1.5", 7890).isEmpty())
        assertTrue(parseLoopbackProxyHostPort("10.0.0.1", 8080).isEmpty())
        assertTrue(parseLoopbackProxyHostPort("proxy.example.com", 7890).isEmpty())
        assertTrue(parseLoopbackProxyHostPort("fe80::1", 7890).isEmpty())
        assertTrue(parseLoopbackProxyHostPort("127.0.0.1", 0).isEmpty())
        assertTrue(parseLoopbackProxyHostPort("127.0.0.1", -1).isEmpty())
        assertTrue(parseLoopbackProxyHostPort("127.0.0.1", 65536).isEmpty())
        assertTrue(parseLoopbackProxyHostPort("127.0.0.256", 7890).isEmpty())
        assertTrue(parseLoopbackProxyHostPort("", 7890).isEmpty())
        assertTrue(parseLoopbackProxyHostPort(null, 7890).isEmpty())
    }

    @Test
    fun normalizesDeduplicatesCapsAndFormatsWireProtocol() {
        val raw = listOf(
            LocalProxyEndpoint(6, "::1", 7890),
            LocalProxyEndpoint(4, "127.0.0.1", 7890),
            LocalProxyEndpoint(4, "127.0.0.1", 7890),
            LocalProxyEndpoint(4, "192.168.1.1", 7890),
            LocalProxyEndpoint(4, "127.0.0.1", 1080),
        )
        val normalized = normalizeLocalProxies(raw)
        assertEquals(
            listOf(
                LocalProxyEndpoint(4, "127.0.0.1", 1080),
                LocalProxyEndpoint(4, "127.0.0.1", 7890),
                LocalProxyEndpoint(6, "::1", 7890),
            ),
            normalized,
        )
        assertEquals("4@127.0.0.1@1080,4@127.0.0.1@7890,6@::1@7890", formatLocalProxiesWire(normalized))
        assertEquals("none", formatLocalProxiesWire(emptyList()))
        assertEquals("[::1]:7890", LocalProxyEndpoint(6, "::1", 7890).authority)
        assertEquals("127.0.0.1:7890", LocalProxyEndpoint(4, "127.0.0.1", 7890).authority)

        val many = (1..30).map { LocalProxyEndpoint(4, "127.0.0.1", 7000 + it) }
        assertEquals(MAX_LOCAL_PROXIES, normalizeLocalProxies(many).size)
    }

    @Test
    fun rootProxyWireProtocolSendsSetupAndDynamicProxyUpdates() {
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
                        captured += line
                        when {
                            line.startsWith("SETUP ") -> w.write("OK redirect redirect direct direct\n")
                            line == "COMMIT" -> w.write("OK\n")
                            line.startsWith("PROXIES ") -> w.write("OK\n")
                            line == "STOP" -> {
                                w.write("OK\n")
                                w.flush()
                                break
                            }
                            else -> continue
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
            val initial = listOf(LocalProxyEndpoint(4, "127.0.0.1", 7890))
            proxy.setup(10100, AppMode.INCLUDE, setOf(10200), 38001, 38002, false, localProxies = initial)
            assertTrue(proxy.updateLocalProxies(listOf(LocalProxyEndpoint(4, "127.0.0.1", 7891), LocalProxyEndpoint(6, "::1", 7891))))
            assertTrue(proxy.updateLocalProxies(emptyList()))
        } finally {
            proxy.close()
        }
        responder.join(2_000)

        assertTrue(captured.contains("SETUP 10100 include:10200 38001 38002 0 default 4@127.0.0.1@7890"))
        assertTrue(captured.contains("COMMIT"))
        assertTrue(captured.contains("PROXIES 4@127.0.0.1@7891,6@::1@7891"))
        assertTrue(captured.contains("PROXIES none"))
        assertTrue(captured.contains("STOP"))
    }
}

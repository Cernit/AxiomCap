package dev.axiomcap

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteLanTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CapApp

    private suspend fun awaitRemote() {
        withTimeout(8000) {
            while (app.remote.busy) delay(20)
            app.remote.refresh()
        }
    }

    @Test fun deniedPermissionKeepsBothListenersClosed() = runBlocking(Dispatchers.Main) {
        assumeTrue(Build.VERSION.SDK_INT >= 37 && !app.lanAllowed())
        assertEquals(0, Bridge.invoke("remoteStatus").getInt("port"))
        app.remote.startLan()
        awaitRemote()
        assertEquals(0, app.remote.state.port)
        assertTrue(app.remote.issue.contains("局域网"))
    }

    @Test fun closeWhileWaitingForNetworkStaysClosed() = runBlocking<Unit>(Dispatchers.Main) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("testLan") == "true")
        val remote = app.remote
        assertEquals(0, Bridge.invoke("remoteStatus").getInt("port"))
        try {
            remote.startLan()
            awaitRemote()
            assertTrue(remote.issue, remote.state.port > 0)
            // The interface stays usable, so an uncancelled rebind would
            // immediately succeed at the next retry.
            remote.networkLost(remote.state.window)
            withTimeout(5000) { while (remote.state.port != 0) delay(20) }
            assertTrue(remote.reconnecting)
            remote.stop()
            delay(2000)
            awaitRemote()
            assertEquals(0, remote.state.port)
            assertFalse(remote.reconnecting)
            assertFalse(remote.standby.active)
        } finally {
            remote.stop()
            withTimeout(5000) { while (remote.state.port != 0) delay(20) }
        }
    }

    // Explicit opt-in for a test device on a trusted Wi-Fi or Ethernet link.
    @Test fun lanReusesIdentityAndRejectsStaleClose() = runBlocking<Unit>(Dispatchers.Main) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("testLan") == "true")
        val link = checkNotNull(app.lanLink())
        assertEquals(0, Bridge.invoke("remoteStatus").getInt("port"))
        val remote = app.remote
        val pc = RemoteComputer(link.cidr.substringBefore('/'))
        try {
            remote.startLan()
            awaitRemote()
            val first = remote.state
            assertEquals(remote.issue, link.cidr, first.lan)
            withContext(Dispatchers.IO) {
                pc.pair(first.port)
                pc.post(first.port, "capabilities")
            }
            remote.stop()
            withTimeout(5000) { while (remote.state.port != 0) delay(20) }
            remote.startLan()
            awaitRemote()
            val second = remote.state
            assertNotEquals(first.window, second.window)
            remote.stop(first.window)
            awaitRemote()
            assertEquals(second.window, remote.state.window)
            withContext(Dispatchers.IO) {
                pc.post(second.port, "capabilities")
                pc.post(second.port, "unpair")
                pc.post(second.port, "capabilities", status = 401)
            }
        } finally {
            pc.revoke()
            remote.stop()
            withTimeout(5000) { while (remote.state.port != 0) delay(20) }
        }
    }
}

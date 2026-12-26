package dev.axiomcap

import android.content.Context
import android.content.ContextWrapper
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionSamplesTest {
    // Exercise first launch, migration and deletion without touching the real history.
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "samples-${fixtureId()}"
    private val dir = File(app.cacheDir, name).apply { mkdirs() }
    private val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val context = object : ContextWrapper(app) {
        override fun getNoBackupFilesDir() = dir
        override fun getSharedPreferences(name: String, mode: Int) = prefs
    }

    @After fun clean() {
        app.deleteSharedPreferences(name)
        dir.deleteRecursively()
    }

    @Test fun deletionSurvivesRestartAndRestoreOnlyReplacesMissingSamples() = runBlocking {
        val store = RecordingStore(context)
        assertTrue(store.installSamples(store.list(), emptySet()))
        val originals = store.list().associate { it.sample to it.session }
        assertEquals(SessionSample.entries.toSet(), originals.keys)
        val deleted = originals.getValue(SessionSample.NETLAB)
        deleteFixture(store.root, deleted)

        val restarted = RecordingStore(context)
        val remaining = restarted.list()
        assertFalse(restarted.installSamples(remaining, emptySet()))
        assertEquals(originals - SessionSample.NETLAB, remaining.associate { it.sample to it.session })
        assertTrue(restarted.installSamples(remaining, SessionSample.entries.toSet()))
        val restored = restarted.list()
        assertEquals(3, restored.size)
        assertTrue(restored.containsAll(remaining))
        assertNotEquals(deleted, restored.single { it.sample == SessionSample.NETLAB }.session)
        assertFalse(restarted.installSamples(restored, SessionSample.entries.toSet()))
    }

    @Test fun upgradeKeepsMarkedArchivesAndIgnoresUserCopiesEvenAfterAnInterruptedInstall() = runBlocking {
        val store = RecordingStore(context)
        val data = context.assets.open("samples/shop.har").use { it.readBytes() }.pluginData()
        val legacy = importFixture(store.root, "har", data).getString("sessionId")
        val copy = importFixture(store.root, "har", data).getString("sessionId")
        try {
            prefs.edit { putString("sample.$legacy", "shop.har") }
            // Simulate a restart between publishing the archive and saving the installation flag.
            Bridge.invoke("recordSample", "Path" to store.root, "Action" to "json", "ID" to "shop-actions.axcap",
                "Data" to context.assets.open("samples/shop-actions.axcap").use { it.readBytes() }.pluginData())
            val before = store.list()
            assertTrue(store.installSamples(before, emptySet()))
            val after = store.list()
            assertTrue(after.containsAll(before))
            assertEquals(4, after.size)
            assertEquals(legacy, after.single { it.sample == SessionSample.STOCK }.session)
            assertNull(after.single { it.session == copy }.sample)
            assertEquals(3, after.mapNotNull { it.sample }.distinct().size)
            assertFalse(store.installSamples(after, emptySet()))
        } finally {
            deleteFixture(store.root, legacy)
            deleteFixture(store.root, copy)
        }
    }
}

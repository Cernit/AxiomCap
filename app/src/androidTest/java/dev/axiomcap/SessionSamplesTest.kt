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

    @Test fun listingHistoryDoesNotSeedOrRestoreSamples() = runBlocking {
        val store = RecordingStore(context)
        assertTrue(store.list().isEmpty())
        assertTrue(RecordingStore(context).list().isEmpty())
        assertTrue(File(store.root).listFiles().isNullOrEmpty())
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun oldPreferenceHidesOnlyUntouchedExamplesAndNeverAnOrdinaryCopy() = runBlocking {
        val store = RecordingStore(context)
        val data = context.assets.open("samples/shop.har").use { it.readBytes() }.pluginData()
        val legacy = importFixture(store.root, "har", data).getString("sessionId")
        val copy = importFixture(store.root, "har", data).getString("sessionId")
        try {
            prefs.edit { putString("sample.$legacy", "shop.har") }
            assertEquals(listOf(copy), store.list().map { it.session })
            assertTrue(File(store.root, legacy).isDirectory)
            val row = Bridge.invoke("snapshot", "Action" to "query").getJSONArray("Rows").objects()
                .first { it.str("Session") == legacy }
            annotateSelection(legacy, listOf(row), "blue", "个人备注")
            assertEquals(setOf(legacy, copy), RecordingStore(context).list().map { it.session }.toSet())
        } finally {
            deleteFixture(store.root, legacy)
            deleteFixture(store.root, copy)
        }
    }
}

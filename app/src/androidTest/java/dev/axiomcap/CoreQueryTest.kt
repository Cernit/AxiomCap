package dev.axiomcap

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoreQueryTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as CapApp
    private val sessions = mutableSetOf<String>()
    private val root = app.recordings.root
    private val reader = app.recordings.core
    private val baseline = instrumentation.context.assets.open("query-baseline.json").bufferedReader().use { Json(it.readText()) }
    private val now = baseline.getLong("nowMs")
    private var calls = 0
    private val selector = SnapshotSelector {
        calls++
        Bridge.invoke("snapshot_select", "Read" to it)
    }

    @After fun clean() {
        sessions.forEach { Bridge.invoke("recordDelete", "Path" to root, "Session" to it) }
        runBlocking(Dispatchers.Main) { app.refresh() }
    }

    private fun shop(): String {
        val preview = app.readSessionFile(SessionFormat.HAR, null)
        return app.readSessionFile(SessionFormat.HAR, null, preview).getString("Session").also { sessions += it }
    }

    private fun id() = UUID.randomUUID().toString().replace("-", "").take(24)

    private fun load(rows: List<Json>): String {
        val session = id()
        sessions += session
        val file = File.createTempFile("query", ".json", app.cacheDir)
        try {
            rows.forEach { it.put("ID", id()).put("Session", session) }
            file.writeText(json("Version" to 1, "Rows" to JSONArray(rows)).toString())
            Bridge.invoke("open", "Path" to file.path, "Out" to root)
        } finally {
            file.delete()
        }
        return session
    }

    private fun refresh(session: String) = runBlocking(Dispatchers.Main) {
        app.refresh()
        app.rows.filter { it.str("Session") == session }
    }

    private fun revision() = Bridge.invoke("snapshot").getLong("Rev")

    private fun List<Json>.ids() = map { it.getString("ID") }

    // Force the old predicates to calculate their own classifications.
    private fun List<Json>.reference() = map { row -> row.copy().apply {
        for (field in listOf("IsHTTP", "IsFailure", "EncryptedConnection", "ProtocolTags")) remove(field)
    } }

    private suspend fun paged(
        session: String, source: CoreReader.Source, criteria: RecordFilter, category: Int = 0,
        scope: TargetScope = TargetScope(), text: TextQuery? = null, inline: Boolean = false,
    ): List<String> {
        val ids = mutableListOf<String>()
        var cursor: String? = null
        var version: String? = null
        do {
            val page = reader.records(session, source, criteria, category, scope, now, text, inline, 2, cursor)
            if (version != null) assertEquals(version, page.version)
            version = page.version
            ids += page.items.map { it.ref.recordId }
            cursor = page.nextCursor
            if (cursor == null) {
                assertTrue(page.scanComplete)
                assertEquals(ids.size, page.matched)
            }
        } while (cursor != null)
        return ids
    }

    @Test fun sharedShopQueriesAgreeOnSnapshotWorkingSetAndHistory() = runBlocking {
        val session = shop()
        val rows = refresh(session)
        val old = rows.reference()
        val rev = revision()
        val byOrdinal = rows.asReversed().ids()
        val targets = TargetScope(listOf(
            ScopeRule("shop.example.test/v2/cart", excluded = true),
            ScopeRule("https://example.test/v2", subdomains = true),
        ))
        for (sample in baseline.getJSONArray("shop").objects()) {
            val name = sample.getString("name")
            val expected = sample.getJSONArray("ids").let { ids -> List(ids.length()) { byOrdinal[ids.getInt(it) - 1] } }
            val category = when (name) { "failures" -> 3; "combined" -> 1; else -> 0 }
            val scope = if (name == "scope") targets else TargetScope()
            val inline = name == "inline"
            val text = when (name) {
                "text" -> TextQuery("Lime", "responseBody", caseSensitive = true)
                "negative" -> TextQuery("lime|orange", "responseBody", regex = true, negative = true)
                else -> null
            }
            val criteria = when (name) {
                "newest", "failures" -> RecordFilter()
                "oldest" -> RecordFilter(order = RowOrder.OLDEST)
                "duration" -> RecordFilter(order = RowOrder.DURATION)
                "size" -> RecordFilter(order = RowOrder.SIZE)
                "combined" -> RecordFilter(methods = setOf("GET"), protocols = setOf("HTTP/2", "TLS"),
                    status = 2, withResponse = true, withParameters = true, hideStatic = true,
                    minMillis = 164, minBytes = 55, mime = "application/json", order = RowOrder.DURATION)
                "markers" -> RecordFilter(since = 1797466326235, until = 1797466327530)
                "relative" -> RecordFilter(minutes = 5, until = 1797466327530)
                "annotation" -> RecordFilter(annotation = "note", query = "库存")
                "scope", "emptyScope" -> RecordFilter(inScope = true)
                "site" -> RecordFilter(query = "page=2", site = SiteScope("https://shop.example.test", "GET", "/v2/items"))
                "exactHost" -> RecordFilter(host = "SHOP.EXAMPLE.TEST", exactHost = true, methods = setOf("POST"))
                "ip" -> RecordFilter(host = "2.11")
                "inline" -> RecordFilter(query = "try again", status = 5)
                "text" -> RecordFilter(methods = setOf("GET"))
                "negative" -> RecordFilter(hideStatic = true)
                else -> error(name)
            }
            val fixed = criteria.copy(text = text?.search(session))
            val hits = if (inline) TextQuery(criteria.query).search(session).ids else emptySet()
            assertEquals("$name Kotlin", expected, fixed.select(old, category, scope.matcher(), hits, nowMs = now).ids())
            val selected = selector.select(rev, session, rows, fixed, category, scope, now, hits)
            assertEquals("$name snapshot", expected, selected.ids())
            assertTrue(selected.all { it in rows })
            for (source in CoreReader.Source.entries) {
                assertEquals("$name $source", expected, paged(session, source, criteria, category, scope, text, inline))
            }
        }
        assertEquals(baseline.getJSONArray("shop").length(), calls)
    }

    @Test fun protocolScopeAndTimeTiesUseTheSameOrder() = runBlocking<Unit> {
        fun request(origin: String, path: String, at: Long, size: Int) =
            json("At" to at, "Path" to path, "Size" to size, "Code" to 200, "Protocol" to "HTTPS/3",
                "Duration" to 70, "Method" to "GET", "Application" to "DoH",
                "Request" to json("URL" to origin + path, "Method" to "GET"))
        val data = listOf(
            request("https://api.example.test", "/v1/orders", 20, 12),
            request("https://api.example.test", "/v1%2Fnew", 40, 14),
            request("https://api.example.test", "/v1/new?x", 20, 12),
            request("https://xn--fsqu00a.test", "/%E5%95%86%E5%93%81/1", 30, 10),
            request("http://[::1]:8080", "/orders", 20, 12),
            json("At" to 40, "Protocol" to "QUIC", "State" to "连接失败"),
            request("https://ab--gateway.example.test", "/v1/items", 35, 11),
        )
        val session = load(data)
        val rows = refresh(session)
        val old = rows.reference()
        val rev = revision()
        assertEquals(data.asReversed().sortedByDescending { it.getLong("At") }.ids(), rows.ids())
        val scope = TargetScope(listOf(
            ScopeRule("https://Example.test/v1", subdomains = true), ScopeRule("api.example.test/v1/orders", excluded = true),
            ScopeRule("api.example.test/v1/new", excluded = true, enabled = false), ScopeRule("例子.test/商品"),
            ScopeRule("http://[::1]:8080/orders", exact = true),
        ))
        val expected = listOf(data[6], data[3], data[4], data[2]).ids()
        assertEquals(expected, rows.filter(scope.matcher()).ids())
        val specific = TargetScope().updated(-1, ScopeRule("ab--gateway.example.test"))
        assertEquals(listOf(data[6].getString("ID")),
            selector.select(rev, session, rows, RecordFilter(inScope = true), 0, specific, now).ids())
        for (row in rows) {
            val original = old.single { it.str("ID") == row.str("ID") }
            assertEquals(original.protocolTags(), row.protocolTags())
            assertEquals(original.http(), row.http())
            assertEquals(original.encryptedConnection(), row.encryptedConnection())
            assertEquals(original.isFailure(), row.isFailure())
        }
        val cases = RowOrder.entries.map { RecordFilter(inScope = true, protocols = setOf("DNS"), order = it) } +
            listOf(RecordFilter(content = 3, protocols = setOf("QUIC")), RecordFilter(since = 20, until = 40),
                RecordFilter(query = "HTTP/3"), RecordFilter(query = stamp(40, "MM-dd HH:mm:ss")))
        for (criteria in cases) {
            val wanted = criteria.select(old, 0, scope.matcher(), nowMs = now).ids()
            assertEquals(wanted, selector.select(rev, session, rows, criteria, 0, scope, now).ids())
            for (source in CoreReader.Source.entries) assertEquals(wanted, paged(session, source, criteria, scope = scope))
        }
        assertThrows(IllegalStateException::class.java) {
            scope.updated(-1, ScopeRule("https://example.test:443/v1", subdomains = true))
        }
    }

    @Test fun fixedSearchTagsAndPausedViewNeverWiden() {
        val session = shop()
        val rows = refresh(session)
        val rev = revision()
        val label = TagKey("plugin", "库存")
        val indexed = mapOf(rows[0] to RowTags(listOf(PluginTag(label, "red", "来源"))),
            rows[1] to RowTags(emptyList(), failed = true), rows[2] to RowTags(emptyList()))
        fun selected(f: RecordFilter, source: List<Json> = rows, inline: Set<String> = emptySet()) =
            selector.select(rev, session, source, f, 0, TargetScope(), now, inline, indexed, subset = true)
        assertEquals(listOf(rows[2]), selected(RecordFilter(tags = TagFilter(tagged = false))))
        assertEquals(listOf(rows[0]), selected(RecordFilter(tags = TagFilter(setOf(label)))))
        assertEquals(listOf(rows[0]), selected(RecordFilter(query = "来源")))
        val search = TextQuery("Lime", "responseBody").search(session)
        val fixed = RecordFilter(text = search, query = "no keyword match")
        assertTrue(selected(fixed, inline = setOf(rows[3].str("ID"))).isEmpty())
        assertEquals(listOf(rows[0]), selected(fixed, rows.take(1), search.ids))
        assertTrue(selected(fixed.copy(text = search.retained(emptySet())), inline = search.ids).isEmpty())
        assertTrue(selected(RecordFilter(), emptyList()).isEmpty())
        assertEquals(rows, selected(fixed.copy(paused = true).effective))
        val preset = FilterPreset("标签", 1, RecordFilter(inScope = true, minutes = 5, since = 20, until = 40,
            tags = TagFilter(setOf(label))), search.query)
        val saved = preset.toJson()
        assertFalse(saved.has("Since") || saved.has("Until") || saved.toString().contains(session))
        val restored = FilterPreset.from(saved)
        assertEquals(preset.criteria.copy(since = 0, until = 0), restored.criteria)
        assertEquals(search.query, restored.search)
        val other = shop()
        val next = refresh(other)
        val applied = runBlocking(Dispatchers.Main) {
            val previous = app.filterSession
            try {
                app.filterSession = other
                restored.applyTo(app)
            } finally {
                app.filterSession = previous
            }
        }
        val current = checkNotNull(applied.text).ids
        assertTrue(current.isNotEmpty() && current.all { it in next.ids() && it !in search.ids })
        assertEquals("revision_conflict", runCatching { selected(fixed) }.exceptionOrNull()?.message)
    }

    @Test fun legacyScopeStillIntersectsOtherFiltersAndKeepsOrdering() {
        val session = shop()
        val rows = refresh(session)
        val rule = ScopeRule("shop.example.test/v2/items")
        val scope = TargetScope(listOf(rule, rule))
        val filter = RecordFilter(inScope = true, status = 2, order = RowOrder.DURATION)
        val expected = filter.select(rows.reference(), 1, scope.matcher()).ids()
        assertTrue(expected.size > 1)
        runBlocking(Dispatchers.Main) {
            val previous = app.filterSession
            try {
                app.filterSession = session
                assertEquals(expected, app.selectRows(rows, filter, 1, scope).ids())
                assertTrue(app.selectRows(rows, filter.copy(status = 4), 1, scope).isEmpty())
            } finally {
                app.filterSession = previous
            }
        }
    }

    @Test fun concurrentRefreshUsesOnlyTheDisplayedRows() {
        val first = shop()
        val rows = refresh(first)
        val previous = revision()
        val frozen = rows.asReversed().drop(1)
        val criteria = RecordFilter(query = "page=2")
        val expected = criteria.select(frozen.reference(), 0).ids()
        assertEquals(2, expected.size)
        val original = app.analysis(frozen)
        // Publish a newer native view while the main thread is still
        // displaying the prior revision. Both sessions have the same URLs.
        val next = shop()
        Bridge.invoke("snapshot", "Rev" to previous, "Action" to "query")
        assertEquals("revision_conflict", runCatching {
            selector.select(previous, first, rows, criteria, 0, TargetScope(), now)
        }.exceptionOrNull()?.message)
        assertEquals(legacyAnalysis(frozen, true), original.summary(waterfall = true))
        assertEquals(legacyDiagnosis(frozen), original.diagnosis())
        assertEquals(observedSites(frozen, "", true), original.sites(errorsFirst = true))
        runBlocking(Dispatchers.Main) {
            assertEquals(expected, app.selectRows(frozen, criteria, preserveOrder = true).ids())
            app.refresh()
            val current = app.rows.filter { it.str("Session") == next }
            val matches = app.selectRows(current, criteria, preserveOrder = true)
            assertEquals(2, matches.size)
            assertTrue(matches.all { it.str("Session") == next })
        }
    }

    @Test fun expiredAnalysisIsDistinctFromAnEmptySelection() {
        val expired = SnapshotAnalysis(1, listOf(json("Session" to "s", "ID" to "a"))) { error("revision_conflict") }
        assertNull(expired.summary())
        assertNull(expired.diagnosis())
        assertNull(expired.sites())
        val empty = SnapshotAnalysis(1, emptyList()) { error("unexpected call") }
        assertEquals(0, empty.summary()!!.failures)
        assertTrue(empty.diagnosis()!!.isEmpty())
        assertTrue(empty.sites()!!.isEmpty())
    }

    @Test fun oneBatchAtOneEightyAndFiveHundredRows() {
        for (count in listOf(1, 80, 500)) {
            val session = load(List(count) { i ->
                json("At" to i + 1, "Code" to if (i % 3 == 0) 503 else 200, "Method" to "GET",
                    "Duration" to i % 7, "State" to "已完成", "Path" to "/records?i=$i",
                    "Request" to json("Method" to "GET", "URL" to "https://example.test/records?i=$i"))
            })
            val rows = refresh(session)
            val rev = revision()
            val before = calls
            val result = selector.select(rev, session, rows, RecordFilter(), 3, TargetScope(), now)
            assertEquals(count, rows.size)
            assertEquals(1, calls - before)
            assertEquals(RecordFilter().select(rows.reference(), 3).ids(), result.ids())
            var batches = 0
            val summary = SnapshotAnalysis(rev, rows) {
                batches++
                Bridge.invoke("snapshot_analyze", "Read" to it)
            }.summary()!!
            assertEquals(1, batches)
            assertEquals(count, summary.latency.count)
            assertEquals(result.size, summary.failures)
            assertEquals(legacyAnalysis(rows, false), summary)
        }
    }
}

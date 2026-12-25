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
class CoreReadTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as CapApp
    private val reader = app.recordings.core
    private val baseline = instrumentation.context.assets.open("read-baseline.json").bufferedReader().use { Json(it.readText()) }
    private val sessions = mutableSetOf<String>()

    @After fun clean() {
        sessions.forEach { Bridge.invoke("recordDelete", "Path" to app.recordings.root, "Session" to it) }
        runBlocking(Dispatchers.Main) { app.refresh() }
    }

    private fun shop(): String {
        val preview = app.readSessionFile(SessionFormat.HAR, null)
        return app.readSessionFile(SessionFormat.HAR, null, preview).getString("Session").also { sessions += it }
    }

    private fun id() = UUID.randomUUID().toString().replace("-", "").take(24)

    private fun load(rows: List<Json>, persist: Boolean = true): String {
        val session = id()
        sessions += session
        val file = File.createTempFile("baseline", ".json", app.cacheDir)
        try {
            rows.forEachIndexed { i, row -> row.put("ID", id()).put("Session", session).put("At", i + 1) }
            file.writeText(json("Version" to 1, "Rows" to JSONArray(rows)).toString())
            Bridge.invoke("open", "Path" to file.path, "Out" to if (persist) app.recordings.root else null)
        } finally {
            file.delete()
        }
        return session
    }

    private fun refresh(session: String) = runBlocking(Dispatchers.Main) {
        app.refresh()
        app.rows.filter { it.str("Session") == session }
    }

    private fun Json.ordinals(key: String) = getJSONArray(key).let { a -> List(a.length()) { a.getInt(it) } }

    @Test fun extensionPagesWithoutAnActivity() = runBlocking {
        val issue = json("plugin" to "test.checks", "version" to "1", "name" to "样例", "id" to "rule",
            "severity" to "high", "title" to "静态提示", "location" to "request.url")
        val rows = listOf("done", "failed", "", "done").mapIndexed { i, state ->
            json("Protocol" to "MQTT/5", "Host" to "sample.example", "Scan" to state,
                "Findings" to if (i == 0) JSONArray().put(issue) else null,
                "MessageCount" to 7, "Messages" to JSONArray().put(json(
                    "At" to 100 + i, "Kind" to "PUBLISH", "Topic" to "events/$i", "Size" to 4,
                    "Body" to "ping".toByteArray().pluginData())))
        }
        val session = load(rows)
        val loaded = refresh(session)
        val local = MessageFilter(term = "PING", protocol = 2)
        val originals = local.query(session, loaded.map { it.str("ID") }, 0).getJSONArray("Items").objects()
        assertEquals(4, originals.size)
        val android = CheckSummary(loaded, app.analysis(loaded).checks())
        assertEquals(1, android.unscanned)
        assertEquals(1, android.failed)
        assertEquals(1, android.groups.single().records.size)
        val before = Bridge.invoke("snapshot").getLong("Rev")
        for (source in CoreReader.Source.entries) {
            val version = reader.records(session, source).version
            val q = CoreReader.ExtensionRequest(session, source, version, limit = 2)
            val checks = reader.checks(q).report!!
            assertEquals(1, checks.clean)
            assertEquals(1, checks.failed)
            assertEquals(1, checks.unscanned)
            assertEquals(1, checks.findings)
            assertEquals(android.groups.single().records.single().str("ID"), checks.groups.single().examples.refs.single().recordId)
            val page = reader.messages(q, local)
            assertTrue(page.incomplete)
            assertEquals(28, page.report!!.total)
            assertEquals(4, page.report!!.retained)
            val tail = reader.messages(q.copy(cursor = page.nextCursor!!), local)
            assertNull(tail.nextCursor)
            val items = page.report!!.items + tail.report!!.items
            assertEquals(originals.map { it.str("ID") }, items.map { it.ref.recordId })
            assertTrue(items.all { it.index == 7 && it.preview == "ping" })
            val tags = reader.tags(q).report!!
            assertEquals(4, tags.untagged.count + tags.tagged.count + tags.unscanned.count +
                tags.failed.refs.count { it !in tags.tagged.refs })
        }
        assertEquals(before, Bridge.invoke("snapshot").getLong("Rev"))
    }

    @Test fun shopOrderAndRequestRelationships() {
        val want = baseline.getJSONObject("shop")
        val samples = want.getJSONArray("rows").objects()
        val rows = refresh(shop())
        val start = want.getLong("startMs")
        val byTime = samples.mapIndexed { i, row -> start + row.getLong("offsetMs") to i + 1 }.toMap()
        val ids = rows.associate { it.getString("ID") to byTime.getValue(it.getLong("At")) }
        assertEquals(samples.size, ids.size)
        fun ordinals(items: List<Json>) = items.map { ids.getValue(it.getString("ID")) }
        assertEquals(want.ordinals("newestFirst"), ordinals(rows))
        rows.forEach { row ->
            val sample = samples[ids.getValue(row.getString("ID")) - 1]
            assertEquals(sample.getString("method"), row.str("Method"))
            assertEquals(sample.getInt("code"), row.getInt("Code"))
            assertEquals(sample.getLong("durationMs"), row.getLong("Duration"))
        }
        val failures = RecordFilter().select(rows, 3)
        assertEquals(want.ordinals("failures"), ordinals(failures))
        val timeline = RequestTimeline(rows)
        assertEquals(failures.size, timeline.failures)
        assertEquals(want.getLong("p50Ms"), timeline.latency.percentile(50))
        assertEquals(want.getLong("p95Ms"), timeline.latency.percentile(95))
        val sites = observedSites(rows, "", false)
        assertEquals(want.getInt("origins"), sites.size)
        assertEquals(want.getInt("routes"), sites.sumOf { it.routes.size })
        val failed = failures.single()
        val related = relatedRequests(failed, rows)
        assertEquals(want.ordinals("sameRoute"), ordinals(related))
        val later = related.filter { it.str("Path") == failed.str("Path") && it.getLong("At") > failed.getLong("At") }
        assertEquals(want.ordinals("laterSameTarget"), ordinals(later))
    }

    @Test fun shopAnalysisUsesTheFullQueryAndSessionRelations() = runBlocking {
        val session = shop()
        val rows = refresh(session)
        val want = baseline.getJSONObject("shop")
        val failed = rows.single(Json::isFailure)
        val ref = CoreReader.Ref(reader.capabilities().instanceId, session, failed.getString("ID"))
        val snapshot = app.analysis(rows)
        assertEquals(legacyAnalysis(rows, false), snapshot.summary())
        assertEquals(legacyAnalysis(rows, true), snapshot.summary(waterfall = true))
        assertEquals(observedSites(rows, "", true), snapshot.sites(errorsFirst = true))
        assertEquals(observedSites(rows, "GET /V2", false), snapshot.sites("GET /V2"))
        assertEquals(legacyDiagnosis(rows), snapshot.diagnosis())
        val related = snapshot.relations(failed)
        assertEquals(relatedRequests(failed, rows), related.sameRoute)
        assertEquals(254L, related.laterSameTarget.single().getLong("Duration"))
        val ordinal = rows.asReversed().mapIndexed { i, x -> x.str("ID") to i + 1 }.toMap()
        for (source in CoreReader.Source.entries) {
            val page = reader.records(session, source, limit = 1)
            assertNotNull(page.nextCursor)
            val result = reader.analyze(session, source, ref = ref, version = page.version, limit = 3)
            val report = checkNotNull(result.report)
            assertTrue(result.scanComplete && !result.incomplete && result.nextCursor == null)
            assertEquals(page.version, result.version)
            assertEquals(rows.size, result.matched)
            assertEquals(want.getInt("origins"), report.origins)
            assertEquals(want.getInt("routes"), report.routes)
            assertEquals(want.getLong("p50Ms"), report.latency.p50)
            assertEquals(want.getLong("p95Ms"), report.latency.p95)
            assertEquals(ref to 910L, report.ranked.first())
            assertEquals(1, report.failures)
            assertEquals(listOf(ref), report.diagnosis.getValue("failure").refs)
            val links = checkNotNull(report.relations)
            assertEquals(want.ordinals("sameRoute"), links.sameRoute.refs.map { ordinal.getValue(it.recordId) })
            val later = links.laterSameTarget.refs.single()
            assertEquals(200, reader.record(later, source, page.version).summary.upstreamCode)
            val narrowed = reader.analyze(session, source, text = TextQuery("try again", "responseBody"), ref = ref)
            assertEquals(1, narrowed.matched)
            assertEquals(3, narrowed.report?.relations?.sameRoute?.count)
        }
    }

    @Test fun upstreamFailureDeliveryAndFastHistoryFilterDiffer() {
        val cases = baseline.getJSONArray("statuses").objects()
        val session = load(cases.map { it.getJSONObject("row") })
        val rows = refresh(session).asReversed()
        val errors = runBlocking { app.recordings.read("recordPage", session, "Action" to "errors") }
            .getJSONArray("Rows").objects().map { it.getString("ID") }
        assertEquals(cases.size, rows.size)
        rows.zip(cases).forEach { (row, case) ->
            assertEquals(case.getBoolean("isFailure"), row.isFailure())
            val clientCode = case.getInt("clientCode")
            assertEquals(clientCode, row.clientCode())
            assertTrue(RecordFilter(status = clientCode / 100).matches(row, 0))
            assertEquals(case.getBoolean("indexErrors"), row.getString("ID") in errors)
        }
        runBlocking {
            for (source in CoreReader.Source.entries) {
                val page = reader.records(session, source)
                assertEquals(rows.map { it.getString("ID") }, page.items.map { it.ref.recordId }.reversed())
                page.items.asReversed().zip(rows).forEach { (item, row) ->
                    assertEquals(row.optInt("Code").takeIf { it > 0 }, item.upstreamCode)
                    assertEquals(row.clientCode(), item.clientCode)
                    assertEquals(row.isFailure(), item.isFailure)
                    assertEquals(row.str("GRPCStatus").toIntOrNull(), item.grpcStatus)
                }
                val failures = reader.records(session, source, CoreReader.Filter(isFailure = true))
                assertEquals(RecordFilter().select(rows.asReversed(), 3).map { it.str("ID") },
                    failures.items.map { it.ref.recordId })
                val normal = reader.records(session, source, CoreReader.Filter(isFailure = false))
                assertEquals(rows[0].str("ID"), normal.items.single().ref.recordId)
                val rpc = reader.records(session, source, CoreReader.Filter(grpcStatus = 7))
                assertEquals(rows[2].str("ID"), rpc.items.single().ref.recordId)
                assertTrue(reader.records(session, source, CoreReader.Filter(grpcStatus = 0)).items.isEmpty())
                val changed = reader.records(session, source, CoreReader.Filter(upstreamCode = 503, clientCode = 200))
                assertEquals(rows[1].str("ID"), changed.items.single().ref.recordId)
            }
        }
    }

    @Test fun readSameShopRecordByReferenceInBothSources() = runBlocking {
        val session = shop()
        val rows = refresh(session)
        val caps = reader.capabilities()
        assertEquals(setOf("capabilities", "capture_status", "sessions_list", "records_list", "records_get",
            "records_analyze", "records_inspect", "records_compare", "records_messages", "records_checks", "records_tags",
            "records_annotate", "operations_get", "bytes_transform", "bytes_smart_decode", "protobuf_types",
            "records_protobuf", "rules_preview", "scripts_check", "scripts_test", "plugin_actions"),
            caps.operations - setOf("plugin_tool", "plugin_transform", "plugin_inspect", "plugin_session"))
        assertEquals(setOf("url", "headers", "bodies", "messages", "checks", "tags", "notes"), caps.detailFields)
        assertEquals(CoreReader.Source.entries.map { it.wire }.toSet(), caps.sources)
        assertEquals(baseline.getInt("workingSetLimit"), caps.workingSetRowLimit)
        assertEquals(16 * 1024 * 1024, caps.workingSetWeightBytes)
        val before = reader.captureStatus()
        val descriptor = reader.sessions().items.single { it.sessionId == session }
        assertEquals(rows.size, descriptor.workingSetCount)
        assertEquals(rows.size, descriptor.historyCount)
        assertEquals("closed", descriptor.historyStatus)
        val expected = RecordFilter().select(rows, 3).single()
        val ref = CoreReader.Ref(caps.instanceId, session, expected.getString("ID"))
        for (source in CoreReader.Source.entries) {
            val page = reader.records(session, source, CoreReader.Filter(upstreamCode = 503))
            assertEquals(rows.size, page.total)
            assertTrue(page.scanComplete)
            assertFalse(page.incomplete)
            assertNull(page.nextCursor)
            val item = page.items.single()
            assertEquals(ref, item.ref)
            assertEquals(expected.getString("Method"), item.method)
            assertEquals(expected.getLong("Duration"), item.durationMs)
            val detail = reader.record(ref, page.source, page.version)
            assertEquals(source, detail.source)
            assertEquals(item, detail.summary)
            assertTrue(detail.hasRequest && detail.hasResponse)
            assertFalse(detail.hasSent || detail.hasDelivered || detail.simulated)
            assertEquals("not_found", runCatching {
                reader.record(ref.copy(instanceId = id()), source)
            }.exceptionOrNull()?.message)
        }
        assertEquals(before, reader.captureStatus())
    }

    @Test fun compareLaterShopTargetAcrossBothSources() = runBlocking {
        val session = shop()
        val want = baseline.getJSONObject("shop").getJSONObject("comparison")
        val expected = want.getJSONArray("responseFields").objects().map {
            FieldDiff(it.getString("name"), if (it.isNull("a")) null else it.getString("a"),
                if (it.isNull("b")) null else it.getString("b"))
        }
        val response = CoreReader.Direction.RESPONSE
        for (source in CoreReader.Source.entries) {
            val list = reader.records(session, source, CoreReader.Filter(upstreamCode = 503))
            val left = list.items.single().ref
            val links = checkNotNull(reader.analyze(session, source, ref = left, version = list.version).report?.relations)
            assertEquals(3, links.sameRoute.count)
            val right = links.laterSameTarget.refs.single()
            val detail = reader.inspect(left, source, list.version, response, CoreReader.Part.BODY)
            assertEquals("Response", detail.record.message)
            assertEquals("try again", detail.fields.single().value)
            val request = reader.inspect(right, source, list.version, CoreReader.Direction.REQUEST, CoreReader.Part.QUERY)
            assertEquals("page=2", request.fields.last().raw)
            var cursor: String? = null
            val fields = mutableListOf<FieldDiff>()
            do {
                val diff = reader.compare(left, right, source, list.version, response, CoreReader.Part.BODY,
                    onlyChanged = true, limit = 2, cursor = cursor)
                assertEquals(503, diff.left.code)
                assertEquals(200, diff.right.code)
                assertEquals(910L, diff.left.summary.durationMs)
                assertEquals(254L, diff.right.summary.durationMs)
                assertEquals(want.getLong("durationDeltaMs"), diff.durationDeltaMs)
                assertEquals("json", diff.page.kind)
                assertEquals(expected.size, diff.changed)
                assertFalse(diff.page.incomplete || diff.page.truncated)
                fields += diff.differences.fields
                cursor = diff.page.nextCursor
            } while (cursor != null)
            assertEquals(expected, fields)
            val bytes = reader.compare(left, right, source, list.version, response, CoreReader.Part.BYTES)
            assertEquals(want.getInt("byteChanges"), bytes.differences.byteChanges)
            val a = localDetail(left.recordId)
            val b = localDetail(right.recordId)
            assertEquals(expected, SnapshotMessages().compare(a.viewedMessage(true, false), b.viewedMessage(true, false),
                ComparePart.BODY).fields)
            assertEquals("not_found", runCatching {
                reader.compare(left, right.copy(sessionId = id()), source, list.version, response, CoreReader.Part.BODY)
            }.exceptionOrNull()?.message)
            assertEquals("revision_conflict", runCatching {
                reader.inspect(left, source, "stale", response, CoreReader.Part.HEADERS)
            }.exceptionOrNull()?.message)
        }
    }

    @Test fun detailVersionsAndInlineQuerySurviveEviction() = runBlocking {
        fun request(query: String) = json("Method" to "GET", "URL" to "https://example.test/items?$query")
        val original = request("q=a+b&q=%2B&flag&flag=&=0&x=中&" + "p=1&".repeat(600))
        val row = json("Method" to "GET", "Request" to original, "Sent" to request("q=new"),
            "State" to "已修改", "Code" to 503, "DeliveredCode" to 200,
            "Response" to json("Code" to 503), "Delivered" to json("Code" to 200))
        val blocked = json("Method" to "GET", "Request" to original, "State" to "已阻断",
            "DeliveredCode" to 403, "Delivered" to json("Code" to 403))
        val session = load(listOf(row, blocked))
        val id = row.getString("ID")
        val detail = localDetail(id)
        val local = localDetail(blocked.getString("ID"))
        assertSame(local.getJSONObject("Delivered"), local.viewedMessage(true, false))
        assertSame(local.getJSONObject("Request"), local.viewedMessage(false, true))
        val history = app.recordings.read("recordDetail", session, "ID" to id, "Rev" to -1, "Action" to "view")
            .getJSONObject("Row")
        for (x in listOf(detail, history)) {
            assertTrue(x.has("Versions") && x.has("RequestQuery") && x.has("SentQuery"))
            for (response in listOf(false, true)) for (edited in listOf(false, true)) {
                assertSame(x.comparisonMessage(response, edited), x.viewedMessage(response, edited))
            }
            val preview = x.queryPreview(x.getJSONObject("Request"))
            assertEquals(607, preview.count)
            assertEquals(listOf("a+b", "+", "", "", "0", "中"), preview.fields.map { it.value })
            assertTrue(preview.fields[2].flag)
            assertFalse(preview.fields[3].flag)
            assertEquals("new", x.queryPreview(x.getJSONObject("Sent")).fields.single().value)
        }
        load(List(baseline.getInt("workingSetLimit")) { json("Method" to "GET", "Code" to 200) }, persist = false)
        assertTrue(runCatching { localDetail(id) }.isFailure)
        val diff = SnapshotMessages().compare(detail.viewedMessage(false, false), detail.viewedMessage(false, true),
            ComparePart.PARAMETERS)
        assertEquals("\"new\"", diff.fields.single { it.name == "查询 · q" }.b)
        assertTrue(diff.notices.any { "512" in it })
    }

    @Test fun cursorCannotMixFiltersOrRevisions() = runBlocking {
        val session = shop()
        for (source in CoreReader.Source.entries) {
            assertEquals("invalid_argument", runCatching {
                reader.records(session, source, CoreReader.Filter(upstreamCode = 0))
            }.exceptionOrNull()?.message)
            val first = reader.records(session, source, limit = 2)
            val next = checkNotNull(first.nextCursor)
            val second = reader.records(session, source, limit = 2, cursor = next)
            assertEquals(first.version, second.version)
            assertEquals(4, (first.items + second.items).map { it.ref }.distinct().size)
            assertEquals("cursor_expired", runCatching {
                reader.records(session, source, CoreReader.Filter(clientCode = 200), limit = 2, cursor = next)
            }.exceptionOrNull()?.message)
            val ref = first.items.first().ref
            Bridge.invoke("annotate", "Session" to session, "ID" to ref.recordId, "Comment" to source.wire)
            assertEquals("cursor_expired", runCatching {
                reader.records(session, source, limit = 2, cursor = next)
            }.exceptionOrNull()?.message)
            assertEquals("revision_conflict", runCatching {
                reader.record(ref, source, first.version)
            }.exceptionOrNull()?.message)
        }
    }

    @Test fun historyPagingLeavesTheFullWorkingSetAndSelectionAlone() {
        val history = shop()
        val size = baseline.getInt("workingSetLimit")
        val samples = baseline.getJSONObject("shop").getJSONArray("rows").objects()
        val live = load(List(size) { i ->
            val sample = samples[i % samples.size]
            json("State" to "已完成", "Code" to sample.getInt("code"), "Duration" to sample.getLong("durationMs"))
        }, persist = false)
        val rows = refresh(live)
        assertEquals(size, rows.size)
        val before = Bridge.invoke("snapshot")
        val previous = app.filterSession to app.selected
        try {
            instrumentation.runOnMainSync {
                app.filterSession = live
                app.selected = rows.first().getString("ID")
            }
            val page = runBlocking { app.recordings.read("recordPage", history) }
            assertEquals(baseline.getJSONObject("shop").getJSONArray("rows").length(), page.getInt("Count"))
            runBlocking {
                val expected = RecordFilter().select(rows, 3).map { it.getString("ID") }
                val criteria = CoreReader.Filter(isFailure = true)
                val first = reader.records(live, CoreReader.Source.WORKING_SET, criteria)
                assertEquals(expected.size, first.matched)
                val second = reader.records(live, CoreReader.Source.WORKING_SET, criteria, cursor = checkNotNull(first.nextCursor))
                assertNull(second.nextCursor)
                assertEquals(expected, (first.items + second.items).map { it.ref.recordId })
                val source = CoreReader.Source.CLOSED_HISTORY
                val failures = reader.records(history, source, CoreReader.Filter(upstreamCode = 503))
                val ref = failures.items.single().ref
                assertEquals(503, reader.record(ref, source, failures.version).summary.upstreamCode)
                val links = checkNotNull(reader.analyze(history, source, ref = ref).report?.relations)
                val later = links.laterSameTarget.refs.single()
                assertEquals(-656L, reader.compare(ref, later, source, failures.version,
                    CoreReader.Direction.RESPONSE, CoreReader.Part.BODY).durationDeltaMs)
                assertEquals("not_found", runCatching {
                    reader.record(ref, CoreReader.Source.WORKING_SET)
                }.exceptionOrNull()?.message)
            }
            val after = Bridge.invoke("snapshot")
            assertEquals(before.getLong("Rev"), after.getLong("Rev"))
            assertEquals(before.getInt("Dropped"), after.getInt("Dropped"))
            assertEquals(before.getJSONArray("Order").toString(), after.getJSONArray("Order").toString())
            assertEquals(live, app.viewedSession)
            assertEquals(rows.first().getString("ID"), app.selected)
        } finally {
            instrumentation.runOnMainSync {
                app.filterSession = previous.first
                app.selected = previous.second
            }
        }
    }
}

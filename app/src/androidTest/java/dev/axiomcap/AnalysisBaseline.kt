package dev.axiomcap

// Independent pre-migration expectations for same-input instrumentation tests.
internal fun Json.measuredResponse() =
    hasTiming() && !has("Simulation") && optInt("Code") >= 200 &&
        str("State") in listOf("已完成", "已修改") && !ticket() &&
        optLong("Duration", -1) >= 0

internal class Latencies(rows: List<Json>) {
    private val sorted = rows.filter { it.measuredResponse() }.map { it.optLong("Duration") }.sorted()

    val count = sorted.size
    // Nearest rank, including zero-millisecond responses and repeated values.
    fun percentile(p: Int): Long? = sorted.getOrNull((count * p + 99) / 100 - 1)
}

internal class RequestTimeline(source: List<Json>) {
    val rows = source.filter { it.str("Origin").isNotEmpty() && it.str("Method").isNotEmpty() }
        .sortedBy { it.optLong("At") }
    val latency = Latencies(rows)
    val failures = rows.count(Json::isFailure)
    val start = rows.firstOrNull()?.optLong("At") ?: 0L
    val span = rows.maxOfOrNull { it.optLong("At") - start + it.elapsedMillis() } ?: 0L
    val longest = latency.percentile(100) ?: 0L
    val routes = observedSites(rows, "", false).flatMap { it.routes }.map { it to Latencies(it.records) }
        .sortedWith(compareByDescending<Pair<Route, Latencies>> { it.second.percentile(95) }
            .thenByDescending { it.first.records.size })
}

internal fun observedSites(rows: List<Json>, query: String, errorsFirst: Boolean): List<Site> {
    val term = query.trim()
    return rows.asSequence()
        .filter { it.str("Origin").isNotEmpty() && it.str("Method").isNotEmpty() }
        .groupBy { SiteScope(it.str("Origin"), it.str("Method"), it.str("Path").substringBefore('?')) }
        .filterKeys { term.isEmpty() || it.origin.contains(term, true) || it.label.contains(term, true) }
        .map { (scope, records) ->
            Route(scope, records, records.count { it.isFailure() }, records.maxOf { it.optLong("Duration") },
                records.map { it.clientCode() }.filter { it > 0 }.distinct().sorted())
        }
        .groupBy { it.scope.origin }
        .map { (origin, routes) ->
            Site(
                origin,
                routes.sortedWith(
                    compareByDescending<Route> { if (errorsFirst) it.failures else 0 }
                        .thenByDescending { it.records.size }
                        .thenBy { it.scope.path }
                        .thenBy { it.scope.method }
                ),
                routes.sumOf { it.records.size }, routes.sumOf { it.failures },
            )
        }
        .sortedWith(
            compareByDescending<Site> { if (errorsFirst) it.failures else 0 }
                .thenByDescending { it.count }
                .thenBy { it.origin }
        )
}

internal fun legacyDiagnosis(source: List<Json>): Map<String, List<Json>> {
    val rows = source.filter { it.str("Parent").isEmpty() }
    val parsed = rows.filter { it.http() }
    val tls = rows.filter { it.str("TLSReason").isNotEmpty() }
    return mapOf(
        "captured" to rows, "parsed" to parsed, "tls" to tls,
        "https" to parsed.filter { it.str("Protocol").startsWith("HTTPS/") },
        "http" to parsed.filter { it.str("Protocol").startsWith("HTTP/") },
        "failure" to rows.filter { it.isFailure() && it.str("TLSReason") != "handshake" },
        "unknownApp" to rows.filter { it.str("App").isEmpty() },
        "partial" to rows.filter { it.optBoolean("Partial") },
        "skipped" to rows.filter { r -> r.str("Note").contains("跳过") ||
            r.optJSONArray("ScriptRuns")?.objects()?.any { it.str("Result").contains("跳过") } == true },
    ).filterValues { it.isNotEmpty() } + tls.groupBy {
        it.str("TLSReason").takeIf { key -> key in setOf("handshake", "ca", "owner", "sni", "alpn",
            "scope", "excluded", "bypass", "auto_bypass", "target", "readonly") } ?: "otherTLS"
    }
}

private fun Percentiles(old: Latencies) =
    Percentiles(old.count, old.percentile(50), old.percentile(95), old.percentile(100))

internal fun legacyAnalysis(rows: List<Json>, waterfall: Boolean): RowAnalysis {
    val timeline = if (waterfall) RequestTimeline(rows) else null
    val http = timeline?.rows ?: rows.filter { it.http() }.sortedBy { it.optLong("At") }
    val ranked = (timeline?.rows ?: rows.filter { it.http() }).filter { it.measuredResponse() }
        .sortedByDescending { it.optLong("Duration") }
    val start = http.firstOrNull()?.optLong("At") ?: 0L
    val source = timeline?.rows ?: rows
    return RowAnalysis(http, ranked, source.count(Json::isFailure), source.sumOf { it.optInt("MessageCount") },
        source.sumOf { it.optJSONArray("Findings")?.length() ?: 0 }, start,
        http.maxOfOrNull { it.optLong("At") - start + it.elapsedMillis() } ?: 0L,
        Percentiles(timeline?.latency ?: Latencies(ranked)),
        timeline?.routes.orEmpty().map { it.first to Percentiles(it.second) })
}

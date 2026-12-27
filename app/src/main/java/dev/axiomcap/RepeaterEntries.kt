package dev.axiomcap

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray

// A source can be opened again after an earlier tab has already sent it.
// Match that tab's own timeline, never another one with the same parent.
internal data class RepeaterLink(val id: String, val group: String)

internal class RepeaterSources(private val app: CapApp) {
    private val prefs by lazy { app.getSharedPreferences("repeater_sources", Context.MODE_PRIVATE) }
    private val opened = mutableMapOf<String, List<RepeaterLink>>()

    fun links(workspace: String): List<RepeaterLink> = opened.getOrPut(workspace) {
        if (workspace.isEmpty()) return@getOrPut emptyList()
        val stored = prefs.getString(workspace, null) ?: return@getOrPut emptyList()
        try {
            JSONArray(stored).objects().map { RepeaterLink(it.getString("id"), it.getString("group")) }
        } catch (_: org.json.JSONException) {
            emptyList()
        }
    }

    // Persist only the two IDs needed to reopen an original or its sent versions.
    // A repeated selection of the same unsent record leaves one entry on close.
    fun add(workspace: String, link: RepeaterLink) {
        val selected = listOf(link) + links(workspace).filterNot { it.id == link.id }
        val next = if (workspace.isEmpty()) selected.take(500) else selected
        opened[workspace] = next
        if (workspace.isNotEmpty() && app.storedStatus(workspace) != null) {
            val records = JSONArray(next.map { json("id" to it.id, "group" to it.group) })
            prefs.edit { putString(workspace, records.toString()) }
        }
    }

    fun forget(session: String) {
        opened.remove(session)
        prefs.edit { remove(session) }
    }
}

internal data class RepeaterEntry(
    val row: Json?,
    val tab: RepeaterTab? = null,
    val timeline: RepeaterTimeline? = null,
) {
    val key = when {
        tab != null -> "tab-${tab.number}"
        timeline != null -> "timeline-${timeline.session}-${timeline.group}"
        else -> "source-${requireNotNull(row).str("ID")}"
    }
}

// Live tabs and recorded sends for the same group share a single list item.
// Independently sent copies have separate timelines.
internal fun repeaterEntries(
    rows: List<Json>, workspace: String, tabs: List<RepeaterTab>, links: List<RepeaterLink>,
): List<RepeaterEntry> {
    val byId = rows.asSequence().filter { it.repeaterWorkspace() == workspace }.associateBy { it.str("ID") }
    val timelines = repeaterTimelines(rows, workspace).associateByTo(linkedMapOf()) { it.session to it.group }
    val visible = mutableSetOf<RepeaterLink>()
    return buildList {
        for (tab in tabs) {
            val source = tab.source
            val timeline = source?.let { timelines.remove(it.session to tab.group) }
            if (source != null) visible.add(RepeaterLink(source.id, tab.group))
            if (timeline != null) visible.add(RepeaterLink(timeline.source, timeline.group))
            add(RepeaterEntry(timeline?.latest ?: source?.let { byId[it.id] }, tab, timeline))
        }
        for (link in links) {
            if (link in visible) continue
            val row = byId[link.id] ?: continue
            if (!row.repeaterCandidate()) continue
            val timeline = timelines.remove(row.str("Session") to link.group)
            add(RepeaterEntry(timeline?.latest ?: row, timeline = timeline))
        }
        for (timeline in timelines.values) {
            add(RepeaterEntry(timeline.latest, timeline = timeline))
        }
    }
}

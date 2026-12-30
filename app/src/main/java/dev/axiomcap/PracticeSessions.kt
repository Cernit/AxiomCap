package dev.axiomcap

import android.util.Base64
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

internal enum class SessionSample(val asset: String, val format: SessionFormat, private val titleRes: Int) {
    SHOP("shop-actions.axcap", SessionFormat.JSON, R.string.store_practice),
    STOCK("shop.har", SessionFormat.HAR, R.string.inventory_and_retries),
    NETLAB("netlab.axcap", SessionFormat.JSON, R.string.protocols_and_edits);

    val title get() = uiText(titleRes)
}

// The temporary snapshot has its own revision, IDs, markers and list filters.
// None of it is merged into CapApp.rows, saved history or the live capture.
internal class PracticeSessions private constructor(app: CapApp, opened: Json) {
    private val token = opened.getString("Practice")
    private val sources = opened.getJSONArray("Sources").objects()
    private val markers: Map<String, List<CaptureMoment>> = sources.associate { it.getString("Session") to it.moments() }
    private val ids = opened.getJSONArray("Order").strings() + markers.keys
    private var snapshot by mutableStateOf(readSnapshot(opened))
    val revision get() = snapshot.first
    val rows get() = snapshot.second
    val sessions: List<Session> by derivedStateOf {
        val groups = rows.groupBy { it.str("Session") }
        sources.mapIndexed { index, source ->
            val id = source.getString("Session")
            Session(id, groups.getValue(id), null, false, practice = SessionSample.entries[index])
        }
    }
    var sample by mutableStateOf(SessionSample.SHOP)
        private set
    val current: Session get() = sessions[sample.ordinal]
    val moments: List<CaptureMoment> get() = markers.getValue(current.id)
    val lists = RecordListState(app)
    val settings = AnalysisSettings(app, temporary = true)
    val tags by derivedStateOf {
        val enabled = app.plugins.personalTags
        PluginTagIndex(app, enabled.actions, enabled.version, token)
    }
    var tab by mutableStateOf(AnalysisTab.SITES)
    var question by mutableStateOf<PracticeQuestion?>(null)

    fun select(next: SessionSample) {
        if (sample == next) return
        sample = next
        tab = AnalysisTab.SITES
        question = null
    }

    fun tokenFor(id: String) = token.takeIf { id in ids }

    private fun readSnapshot(data: Json): Pair<Long, List<Json>> {
        val byId = data.getJSONArray("Rows").objects().associateBy { it.getString("ID") }
        val order = data.getJSONArray("Order")
        return data.getLong("Rev") to List(order.length()) { byId.getValue(order.getString(it)) }
    }

    suspend fun refresh() {
        val next = withContext(Dispatchers.Default) {
            readSnapshot(Bridge.invoke("snapshot", "Practice" to token, "Action" to "query"))
        }
        if (next.first > revision) {
            snapshot = next
            tags.retain(rows)
        }
    }

    fun close() {
        tags.cancel()
        Bridge.invoke("practiceClose", "Practice" to token)
    }

    companion object {
        // A rotation or a fast exit can cancel the host while JNI is parsing.
        // Finish the handoff or release the result before another visit starts.
        private val opening = Mutex()

        suspend fun load(nav: WorkspaceNavigator) = opening.withLock {
            val app = nav.app
            if (!nav.practicing || app.practice != null) return@withLock
            var pendingToken: String? = null
            try {
                val visit = withContext(Dispatchers.IO) {
                    val files = JSONArray()
                    for (sample in SessionSample.entries) {
                        val data = app.assets.open("samples/${sample.asset}").use { it.readBytes() }
                        files.put(json("Format" to sample.format.name.lowercase(),
                            "Data" to Base64.encodeToString(data, Base64.NO_WRAP)))
                    }
                    val opened = Bridge.invoke("practiceOpen", "Read" to json("Files" to files))
                    pendingToken = opened.getString("Practice")
                    PracticeSessions(app, opened)
                }
                if (nav.practicing) {
                    app.practice = visit
                    pendingToken = null
                }
            } finally {
                pendingToken?.let { Bridge.invoke("practiceClose", "Practice" to it) }
            }
        }
    }
}

internal fun CapApp.leavePractice() {
    val old = practice ?: return
    if (old.tokenFor(selected) != null) selected = ""
    practice = null
    old.close()
}

@Composable
internal fun CapApp.analysisSessions() = practice?.sessions ?: sessions()

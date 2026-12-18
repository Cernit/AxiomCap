package dev.netlab

import android.app.Application
import androidx.compose.runtime.*
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

class LabModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("targets", 0)
    private val transport = Transport()
    private var job: Job? = null

    private fun savedTarget(): Target {
        prefs.getString("lanHost", null)?.let { return Target.lan(it) }
        val base = prefs.getString("base", null) ?: Target.Public.base
        val socket = prefs.getString("ws", null) ?: Target.Public.socket
        // Older versions accepted user information and fragments in WS URLs.
        val target = Target(base, socket.takeIf { runCatching { socketRequest(it) }.isSuccess }.orEmpty())
        return target.copy(echo = prefs.getBoolean("echo", target.echo))
    }

    var target by mutableStateOf(savedTarget())
        private set
    private val Target.example get() = Draft(url = base + "/get")
    var draft by mutableStateOf(target.example)
    val hasCustomDraft get() = draft != target.example
    var waitForBreakpoints by mutableStateOf(false)
    val history = mutableStateListOf<Record>()
    var latest by mutableStateOf<Record?>(null)
        private set
    var running by mutableStateOf<String?>(null)
        private set
    var summary by mutableStateOf<String?>(null)
        private set

    fun changeTarget(value: Target) {
        if (value == target) return
        value.validate()
        prefs.edit {
            putString("base", value.base)
            putString("ws", value.socket)
            putBoolean("echo", value.echo)
            putString("lanHost", value.lanHost)
        }
        // Only move the untouched example. Never forward custom headers or a body to a new host.
        if (!hasCustomDraft) draft = value.example
        target = value
        latest = null
        waitForBreakpoints = false
        summary = null
    }

    fun send(requests: List<Sample>) {
        if (running != null || requests.isEmpty()) return
        summary = null
        val batchId = if (requests.size > 1) UUID.randomUUID().toString().take(8) else null
        val wait = waitForBreakpoints
        job = viewModelScope.launch {
            var replies = 0
            var changes = 0
            try {
                requests.forEachIndexed { index, sample ->
                    running = "${index + 1}/${requests.size}   ${sample.title}"
                    val request = if (wait && sample is HttpSample && !sample.socket) sample.copy(waitForBreakpoints = true) else sample
                    val record = transport.send(request, batchId)
                    if (record.response != null) replies++
                    if (record.difference != null) changes++
                    history.add(0, record)
                    latest = record
                    if (history.size > 60) history.removeAt(history.lastIndex)
                }
                if (batchId != null) summary = "收到 $replies/${requests.size} 个响应" +
                    if (changes == 0) "" else " · $changes 项变化"
            } finally {
                running = null
            }
        }
    }

    fun stop() {
        summary = "已停止发送"
        job?.cancel()
    }

    fun clear() {
        history.clear()
        latest = null
        summary = null
    }
}

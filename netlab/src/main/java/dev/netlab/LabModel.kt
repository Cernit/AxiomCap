package dev.netlab

import android.app.Application
import androidx.compose.runtime.*
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class LabModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("targets", 0)
    private val transport = Transport()
    private var job: Job? = null

    var target by mutableStateOf(Target(
        prefs.getString("base", null) ?: Target.Public.base,
        prefs.getString("ws", null) ?: Target.Public.socket
    ))
        private set
    var draft by mutableStateOf(Draft(url = target.base + "/get"))
    val history = mutableStateListOf<Record>()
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
        }
        // Only move the untouched example. Never forward custom headers or a body to a new host.
        if (draft == Draft(url = target.base + "/get")) draft = Draft(url = value.base + "/get")
        target = value
        summary = null
    }

    fun send(requests: List<Sample>) {
        if (running != null) return
        summary = null
        job = viewModelScope.launch {
            var replies = 0
            try {
                requests.forEachIndexed { index, sample ->
                    running = "${index + 1}/${requests.size}   ${sample.title}"
                    val record = transport.send(sample)
                    if (record.response != null) replies++
                    history.add(0, record)
                    if (history.size > 60) history.removeAt(history.lastIndex)
                }
                if (requests.size > 1) summary = "已收到 $replies/${requests.size} 个响应"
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
        summary = null
    }
}

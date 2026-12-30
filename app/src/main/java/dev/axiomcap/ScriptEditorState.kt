package dev.axiomcap

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusManager
import java.util.UUID
import kotlinx.coroutines.*

// Both editors keep the revision from when the draft was opened. A concurrent
// workspace edit must not be overwritten, even after activity recreation.
@Composable
internal fun rememberScriptEditor(app: CapApp, initial: UserScript, focus: FocusManager): ScriptEditorState {
    val revision = rememberSaveable(initial.id) { app.workspace.revision("extensions") }
    val scope = rememberCoroutineScope()
    // A sample can disappear during a trial. Its changing defaults must not
    // reset the open draft's error or allow another job while it is busy.
    return remember(app, initial.id, focus) { ScriptEditorState(app, initial, revision, scope, focus) }
}

internal class ScriptEditorState(
    private val app: CapApp,
    private val initial: UserScript,
    private val revision: String,
    private val scope: CoroutineScope,
    private val focus: FocusManager,
) {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf("")

    fun operate(job: suspend () -> Unit) {
        if (busy) return
        focus.clearFocus()
        busy = true
        error = ""
        scope.launch {
            try {
                job()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: if (initial.plugin == null) uiText(R.string.couldnt_process_script) else uiText(R.string.couldnt_process_edit)
            } finally {
                busy = false
            }
        }
    }

    fun delete(close: (UserScript?) -> Unit) = operate {
        check(app.saveRewrite(initial, null, revision)) { app.message }
        close(null)
    }

    fun save(script: UserScript, close: (UserScript?) -> Unit) = operate {
        val next = withContext(Dispatchers.Default) {
            val draft = script.normalized()
            val plugin = draft.plugin
            val compiled = if (plugin == null) draft.generated()
                else draft.copy(plugin = plugin.compile(), response = plugin.response.changed)
            val saved = compiled.copy(
                id = initial.id.ifEmpty { UUID.randomUUID().toString() },
                enabled = initial.enabled && compiled == initial,
            )
            saved.stages().forEach { Bridge.invoke("checkScript", "Script" to it.toJson()) }
            saved
        }
        check(app.saveRewrite(initial, next, revision)) { app.message }
        close(next)
        app.message = when {
            !next.enabled -> uiText(R.string.saved_to_rules_rewrite_enable_to)
            next.plugin != null -> uiText(R.string.edit_saved)
            else -> uiText(R.string.saved)
        }
    }
}

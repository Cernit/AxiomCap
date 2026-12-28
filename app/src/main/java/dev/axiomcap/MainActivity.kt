package dev.axiomcap

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.view.WindowCompat
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    private val app
        get() = application as CapApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) jump(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    app.refresh()
                    delay(if (app.running) 450 else 900)
                }
            }
        }
        setContent {
            WorkspaceTheme(app.appearance) { dark ->
                SideEffect {
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                Workspace(app)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        app.capture.visible(true)
        lifecycleScope.launch {
            app.refreshCertificate()
            if (app.unpin.config.enabled) {
                app.refreshUnpinStatus()
            }
        }
    }

    override fun onPause() {
        app.capture.visible(false)
        super.onPause()
    }

    override fun onDestroy() {
        if (isFinishing) app.leavePractice()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        jump(intent)
    }

    private fun jump(intent: Intent) {
        if (intent.action == RemoteStandbyService.MANAGE) {
            app.openRemote = true
            app.openQueue++
            return
        }
        TileLaunch.consume(intent)?.let { requested ->
            if (app.busy || app.debug != (requested == "off")) return
            app.selected = ""
            app.book.followCapture()
            app.tab = WorkspaceTab.CAPTURE
            app.quickAction = requested
            app.openQueue++
            return
        }
        if (intent.getBooleanExtra("askStop", false) && app.debug && intent.getStringExtra("session") == app.session) {
            app.confirmStop = true
            return
        }
        val guard = intent.getBooleanExtra("guard", false) && app.guarding
        val pending = intent.getBooleanExtra("pending", false)
        if (!guard && !pending && !(app.debug && intent.getBooleanExtra("capture", false))) return
        app.selected = ""
        if (!guard && !pending) app.book.followCapture()
        when {
            guard || pending -> {
                app.tab = WorkspaceTab.RULES
                app.ruleTab = if (guard) RuleTab.GUARD else RuleTab.BREAKPOINTS
                app.guardTab = 0
            }
            intent.getBooleanExtra("checks", false) -> {
                app.tab = WorkspaceTab.ANALYSIS
                app.openChecks = true
            }
            else -> app.tab = WorkspaceTab.CAPTURE
        }
        app.openQueue++
    }
}

@Composable
fun Workspace(app: CapApp) {
    val nav = rememberWorkspaceNavigator(app)
    // Keep the check independent of the current tab, sheet and start action.
    if (!app.debug && !app.busy && app.setup.capabilities == Backend.ROOT_PROXY &&
        app.setup.apps.ready && app.rootCheckFor("debug") == null
    ) {
        LaunchedEffect(app.setup.apps) { app.checkRoot("debug") }
    }
    var rule by remember { mutableStateOf<Json?>(null) }
    var handledQueue by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(app.openQueue) {
        if (app.openQueue > 0 && handledQueue != app.openQueue) {
            handledQueue = app.openQueue
            nav.reset()
            if (app.openRemote) {
                app.openRemote = false
                nav.push(WorkspacePage.REMOTE)
            } else if (app.openChecks) {
                app.openChecks = false
                nav.push(WorkspacePage.CHECKS)
            }
            rule = null
            app.verifying = null
        }
    }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(app.message) {
        if (app.message.isNotEmpty()) {
            snack.currentSnackbarData?.dismiss()
            val target = app.messageRule
            val message = app.message
            app.messageRule = null
            try {
                if (
                    snack.showSnackbar(
                        message,
                        if (target != null) "查看" else null,
                        duration = SnackbarDuration.Short,
                    ) == SnackbarResult.ActionPerformed
                )
                    rule = app.allRules.find { it.str("ID") == target }
            } finally {
                // Do not show an already-consumed toast over a new activity.
                if (app.message == message) app.message = ""
            }
        }
    }
    val change = captureActions(nav)
    fun add(draft: Json) {
        rule = draft
    }
    BackHandler(enabled = app.book.continuing.isNotEmpty() && app.tab == WorkspaceTab.CAPTURE && !nav.active) {
        app.book.cancelContinuation()
    }
    val primary = rule == null && app.verifying == null && !nav.active
    BackHandler(enabled = primary && app.tab != WorkspaceTab.CAPTURE) {
        if (app.tab == WorkspaceTab.HISTORY) nav.closeSessions()
        else if (app.tab == WorkspaceTab.REPEATER && app.repeater.active != null) app.repeater.overview()
        else nav.navigate(WorkspaceTab.CAPTURE)
    }
    Box(Modifier.fillMaxSize().background(Paper).windowInsetsPadding(WindowInsets.safeDrawing)) {
        val editing = rule != null || app.verifying != null
        Box(if (editing) Modifier.clearAndSetSemantics {} else Modifier) {
            WorkspacePages(nav, change, ::add)
        }
        when {
            rule != null -> key(rule) { RuleEditor(app, rule!!, ::add) { rule = null } }
            app.verifying != null -> RuleDetail(app, ::add) { app.verifying = null }
            !nav.extensions.active -> WorkspaceSheets(nav)
        }
        RemotePairingSheet(app.remote)
        val bottomInset = when {
            !primary -> 80
            app.tab == WorkspaceTab.CAPTURE || app.tab == WorkspaceTab.REPEATER && app.repeater.active != null ->
                if (app.pending.isEmpty()) 134 else 178
            app.pending.isNotEmpty() -> 118
            else -> 74
        }
        SnackbarHost(
            snack,
            Modifier.align(Alignment.BottomCenter).padding(bottom = bottomInset.dp),
        ) {
            Snackbar(
                it,
                containerColor = Ink,
                contentColor = Paper,
                actionColor = Paper,
                shape = Soft,
            )
        }
    }
}

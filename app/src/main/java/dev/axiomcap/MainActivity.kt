package dev.axiomcap

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.*
import io.github.suqi8.coui.kmp.basic.SnackbarDuration
import io.github.suqi8.coui.kmp.basic.SnackbarHost
import io.github.suqi8.coui.kmp.basic.SnackbarHostState
import io.github.suqi8.coui.kmp.basic.SnackbarResult
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    private val app
        get() = application as CapApp

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase.withAppLanguage())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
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
        jump(intent, relaunch = true)
    }

    private fun jump(intent: Intent, relaunch: Boolean = false) {
        if (intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            app.selected = ""
            app.tab = WorkspaceTab.CAPTURE
            // Only an existing activity has pages to dismiss. A new launch must allow restoreLast().
            if (relaunch) app.openQueue++
            return
        }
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
        val pending = intent.getBooleanExtra("pending", false)
        if (!pending && !(app.debug && intent.getBooleanExtra("capture", false))) return
        app.selected = ""
        if (!pending) app.book.followCapture()
        when {
            pending -> {
                app.tab = WorkspaceTab.RULES
                app.ruleTab = RuleTab.BREAKPOINTS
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
        app.setup.apps.ready && app.rootCheck == null
    ) {
        LaunchedEffect(app.setup.apps) { app.checkRoot() }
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
        }
    }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(app.message) {
        if (app.message.isNotEmpty()) {
            snack.newestSnackbarData()?.dismiss()
            val target = app.messageRule
            val message = app.message
            app.messageRule = null
            try {
                if (
                    snack.showSnackbar(
                        message,
                        if (target != null) uiText(R.string.view) else null,
                        duration = SnackbarDuration.Short,
                    ) == SnackbarResult.ActionPerformed
                )
                    rule = app.rules.find { it.str("ID") == target }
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
    val primary = rule == null && !nav.active
    BackHandler(enabled = primary && app.tab != WorkspaceTab.CAPTURE) {
        if (app.tab == WorkspaceTab.HISTORY) nav.closeSessions()
        else if (app.tab == WorkspaceTab.REPEATER && app.repeater.active != null) app.repeater.overview()
        else nav.navigate(WorkspaceTab.CAPTURE)
    }
    Box(Modifier.fillMaxSize().background(CanvasColor)) {
        Box(Modifier.fillMaxSize().behindPage(rule != null).retiring(rule != null)) {
            WorkspacePages(nav, change, ::add)
        }
        when {
            rule != null -> key(rule) {
                Box(Modifier.fillMaxSize().pageEntrance(distance = 0.65f).background(CanvasColor).safeDrawingPadding()) {
                    RuleEditor(app, rule!!) { rule = null }
                }
            }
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
            Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(bottom = bottomInset.dp),
        )
    }
}

package dev.axiomcap

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import androidx.core.view.isVisible
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

// A small, non-focusable foreground-service window. No packet content, app
// names or host names are passed to any view displayed over another app.
internal class FloatingControls(private val app: CapApp) {
    private val context by lazy {
        if (Build.VERSION.SDK_INT >= 30) {
            val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            app.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else app
    }
    private val windows by lazy { context.getSystemService(WindowManager::class.java) }
    private fun dp(n: Int) = (context.resources.displayMetrics.density * n).roundToInt()
    private val params by lazy {
        WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = dp(100)
            title = "AxiomCap"
        }
    }

    private var root: LinearLayout? = null
    private var title: TextView? = null
    private var pause: TextView? = null
    private var breakpoint: TextView? = null
    private var feedbackUntil = 0L
    private var count = 0
    private var flagged = 0
    private var pending = 0

    fun update(health: Json) {
        // A saved preference is not Android consent. Skipping permission is
        // normal, and granting it later should work in this session too.
        if (!app.shouldShowFloatingControls || !Settings.canDrawOverlays(app)) {
            hide()
            return
        }
        count = health.optInt("Count")
        flagged = health.optInt("Flagged")
        pending = health.optInt("Pending")
        runCatching {
            if (root == null) show()
            refresh()
        }.onFailure { unavailable() }
    }

    private fun unavailable() {
        app.floatingControlsUnavailable = true
        hide()
        app.message = uiText(R.string.cant_show_overlay_check_permissions_or)
    }

    fun hide() {
        val view = root ?: return
        root = null
        title = null
        pause = null
        breakpoint = null
        feedbackUntil = 0L
        runCatching { windows.removeViewImmediate(view) }
    }

    fun feedback(text: String) {
        feedbackUntil = SystemClock.elapsedRealtime() + 1600
        title?.text = text
    }

    private fun refresh() {
        val paused = app.capturePaused
        if (SystemClock.elapsedRealtime() >= feedbackUntil) title?.apply {
            text = buildString {
                append(if (paused) uiText(R.string.floatingcontrols_paused) else "●  ")
                append(count)
                if (flagged > 0) append("  ! $flagged")
            }
            contentDescription = uiText(R.string.floating_capture_controls_records_tap_to, app.captureStatus, count)
        }
        pause?.text = if (paused) uiText(R.string.resume_capture) else uiText(R.string.pause_capture)
        breakpoint?.apply {
            isVisible = pending > 0
            if (!isVisible) return@apply
            val label = uiText(R.string.floating_breakpoints, pending)
            if (text == label) return@apply
            text = label
            contentDescription = uiText(R.string.floating_breakpoints_description, pending)
        }
    }

    private fun button(label: String, color: Int = Color.WHITE, view: TextView = TextView(context), action: () -> Unit) =
        view.apply {
            gravity = Gravity.CENTER
            text = label
            textSize = 14f
            minHeight = dp(48)
            minWidth = dp(60)
            setPadding(dp(12), 0, dp(12), 0)
            setTextColor(color)
            background = RippleDrawable(ColorStateList.valueOf(0x30ffffff), null,
                GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(Color.WHITE) })
            setOnClickListener {
                if (app.debug && !app.busy) runCatching(action).onFailure { feedback(uiText(R.string.action_failed)) }
            }
        }

    private fun show() {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(0xff1e1e1e.toInt())
            }
        }
        val controls = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val accent = 0xff83baff.toInt()
        val heading = button("●  0", accent, Grip()) {
            controls.isVisible = !controls.isVisible
            box.post { reposition() }
        }
        val alert = button("", 0xffff958b.toInt()) {
            controls.isVisible = false
            openApp(true)
        }.apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        header.addView(heading, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, 1f))
        header.addView(alert)
        val toggle = button(uiText(R.string.pause_capture)) {
            if (app.capture.togglePause()) {
                feedbackUntil = 0
                refresh()
            } else feedback(uiText(R.string.switch_failed))
        }
        fun divider() = View(context).apply { setBackgroundColor(0xff3a3a3c.toInt()) }
        controls.addView(button(uiText(R.string.add_marker), accent) {
            feedback(if (app.capture.mark() != null) uiText(R.string.marked) else uiText(R.string.marker_failed))
        })
        controls.addView(divider(), dp(1), dp(18))
        controls.addView(toggle)
        controls.addView(divider(), dp(1), dp(18))
        controls.addView(button(uiText(R.string.back)) {
            controls.isVisible = false
            openApp(false)
        })
        box.addView(header, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        box.addView(controls)
        box.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reposition() }
        windows.addView(box, params)
        root = box
        title = heading
        pause = toggle
        breakpoint = alert
    }

    private fun openApp(showBreakpoints: Boolean) {
        app.startActivity(Intent(app, MainActivity::class.java)
            .putExtra("capture", true).putExtra("pending", showBreakpoints)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }

    private fun reposition(x: Int = params.x, y: Int = params.y) {
        val view = root ?: return
        val metrics = context.resources.displayMetrics
        val nextX = x.coerceIn(0, (metrics.widthPixels - view.width).coerceAtLeast(0))
        val nextY = y.coerceIn(0, (metrics.heightPixels - view.height - dp(48)).coerceAtLeast(0))
        if (params.x != nextX || params.y != nextY) {
            params.x = nextX
            params.y = nextY
            runCatching { windows.updateViewLayout(view, params) }.onFailure { unavailable() }
        }
    }

    private inner class Grip : TextView(this@FloatingControls.context) {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var x = 0
        private var y = 0
        private var startX = 0f
        private var startY = 0f
        private var moved = false
        override fun performClick(): Boolean = super.performClick()

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = e.rawX
                    startY = e.rawY
                    x = params.x
                    y = params.y
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - startX
                    val dy = e.rawY - startY
                    if (abs(dx) > slop || abs(dy) > slop) moved = true
                    if (moved) reposition(x + dx.roundToInt(), y + dy.roundToInt())
                }
                MotionEvent.ACTION_UP -> if (!moved) performClick()
            }
            return true
        }
    }
}

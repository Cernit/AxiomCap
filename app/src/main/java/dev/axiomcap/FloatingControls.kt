package dev.axiomcap

import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.widget.LinearLayout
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
    private var freeze: TextView? = null
    private var feedbackUntil = 0L
    private var count = 0
    private var flagged = 0
    private var pending = 0

    fun update(health: Json) {
        if (!app.debug || !app.floatingControls) {
            hide()
            return
        }
        if (!Settings.canDrawOverlays(app)) {
            unavailable()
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
        app.floatingControls = false
        hide()
        app.message = "无法显示悬浮窗，请检查系统权限。可使用抓包通知。"
    }

    fun hide() {
        val view = root ?: return
        root = null
        title = null
        freeze = null
        feedbackUntil = 0L
        runCatching { windows.removeViewImmediate(view) }
    }

    fun feedback(text: String) {
        feedbackUntil = SystemClock.elapsedRealtime() + 1600
        title?.text = text
    }

    private fun refresh() {
        if (SystemClock.elapsedRealtime() >= feedbackUntil) title?.text = buildString {
            append("●  $count")
            if (pending > 0) append("  待 $pending")
            if (flagged > 0) append("  ! $flagged")
        }
        freeze?.text = if (app.frozenIds == null) "暂停列表" else "恢复列表"
    }

    private fun button(label: String, color: Int = Color.WHITE, view: TextView = TextView(context), action: () -> Unit) =
        view.apply {
            gravity = Gravity.CENTER
            text = label
            textSize = 13f
            minHeight = dp(42)
            minWidth = dp(54)
            setPadding(dp(10), 0, dp(10), 0)
            setTextColor(color)
            setOnClickListener {
                if (app.debug && !app.busy) runCatching(action).onFailure { feedback("操作失败") }
            }
        }

    private fun show() {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xff191a1c.toInt())
            }
        }
        val controls = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val first = LinearLayout(context)
        val second = LinearLayout(context)
        val accent = 0xffffaa83.toInt()
        val heading = button("●  0", accent, Grip()) {
            controls.isVisible = !controls.isVisible
            box.post { reposition() }
        }.apply {
            contentDescription = "抓包悬浮控制，点按展开或收起，拖动可移动"
        }
        first.addView(button("打点", accent) {
            if (app.markMoment() != null) feedback("已打点") else feedback("无法打点")
        })
        val pause = button("暂停列表") { app.freezeList(); refresh() }
        first.addView(pause)
        first.addView(button("清屏") { app.clearView(); feedback("已隐藏之前的记录"); refresh() })
        second.addView(button("返回") { openApp(false) })
        second.addView(button("停止", 0xffff958b.toInt()) {
            if (Bridge.invoke("health").optInt("Pending") > 0) openApp(true)
            else { hide(); app.stopCapture() }
        })
        second.addView(button("隐藏") { app.floatingControls = false; hide() })
        controls.addView(first)
        controls.addView(second)
        box.addView(heading, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        box.addView(controls)
        box.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reposition() }
        windows.addView(box, params)
        root = box
        title = heading
        freeze = pause
    }

    private fun openApp(askStop: Boolean) {
        app.startActivity(Intent(app, MainActivity::class.java)
            .putExtra("capture", true).putExtra("askStop", askStop)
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

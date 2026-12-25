package com.jerica.agent.access

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.jerica.agent.MainActivity
import com.jerica.agent.agent.AgentController
import com.jerica.agent.agent.OverlayMode
import com.jerica.agent.agent.OverlayUi
import kotlin.math.abs
import kotlin.math.min

/**
 * Floating UI drawn as TYPE_ACCESSIBILITY_OVERLAY windows, so it needs no
 * SYSTEM_ALERT_WINDOW permission. A small draggable pill follows every running
 * task; a full-screen dimmed panel with "allow / deny" appears whenever the
 * safety net pauses a sensitive action for confirmation.
 */
class OverlayController(
    private val service: AgentAccessibilityService,
    private val controller: AgentController,
) {
    private val wm: WindowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val dm = service.resources.displayMetrics
    private val density = dm.density
    private val screenW = dm.widthPixels
    private val screenH = dm.heightPixels
    private val touchSlop = ViewConfiguration.get(service).scaledTouchSlop

    private var root: FrameLayout? = null
    private var currentMode: OverlayMode? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var pillX: Int? = null
    private var pillY: Int = dp(86)

    fun render(ui: OverlayUi) {
        when (ui.mode) {
            OverlayMode.HIDDEN -> detachView()
            OverlayMode.PILL -> showPill(ui)
            OverlayMode.CONFIRM -> showConfirm(ui)
        }
    }

    fun removeAll() {
        detachView()
    }

    // ---------------------------------------------------------------------
    // Pill
    // ---------------------------------------------------------------------

    private fun showPill(ui: OverlayUi) {
        val r = ensureRoot()
        val lp = baseParams().apply {
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            gravity = Gravity.TOP or Gravity.START
            x = pillX ?: 0
            y = pillY
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        windowParams = lp
        currentMode = OverlayMode.PILL
        r.removeAllViews()

        val accent = if (ui.waitingReply) ACCENT else PRIMARY
        val pill = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), dp(8), dp(8), dp(8))
            background = rounded(BG_PILL, 26f, withAlpha(accent, 0x66), 1.1f)
            elevation = dpF(8f)
        }

        pill.addView(View(service).apply {
            background = oval(accent)
        }, LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(9) })

        val textColumn = LinearLayout(service).apply { orientation = LinearLayout.VERTICAL }
        textColumn.addView(TextView(service).apply {
            text = ui.title
            setTextColor(TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(230)
        })
        if (ui.detail.isNotBlank()) {
            textColumn.addView(TextView(service).apply {
                text = ui.detail
                setTextColor(if (ui.waitingReply) ACCENT else MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = dp(230)
                setPadding(0, dp(1), 0, 0)
            })
        }
        pill.addView(textColumn, LinearLayout.LayoutParams(WindowManager.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        if (ui.canStop) {
            val stop = TextView(service).apply {
                text = "停止"
                gravity = Gravity.CENTER
                setTextColor(DANGER)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(11), dp(6), dp(11), dp(6))
                background = rounded(withAlpha(DANGER, 0x26), 14f, withAlpha(DANGER, 0x66), 1f)
                isClickable = true
                setOnClickListener { controller.stop() }
            }
            pill.addView(stop, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(10) })
        }

        // Drag anywhere on the pill; a tap without movement returns to Jerica.
        var startRawX = 0f
        var startRawY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        pill.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = ev.rawX
                    startRawY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - startRawX
                    val dy = ev.rawY - startRawY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) moved = true
                    if (moved) {
                        val maxX = (screenW - pill.width).coerceAtLeast(0)
                        val maxY = (screenH - pill.height - dp(20)).coerceAtLeast(0)
                        lp.x = (startX + dx.toInt()).coerceIn(0, maxX)
                        lp.y = (startY + dy.toInt()).coerceIn(0, maxY)
                        pillX = lp.x
                        pillY = lp.y
                        runCatching { wm.updateViewLayout(r, lp) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) openApp()
                    true
                }

                else -> true
            }
        }

        r.addView(pill, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ))

        val attached = if (r.parent == null) {
            runCatching { wm.addView(r, lp) }.isSuccess
        } else {
            runCatching { wm.updateViewLayout(r, lp) }.isSuccess
        }
        if (!attached) {
            root = null
            currentMode = null
            return
        }
        if (pillX == null) {
            pill.post {
                if (root === r && currentMode == OverlayMode.PILL && pillX == null && pill.width > 0) {
                    val cx = ((screenW - pill.width) / 2).coerceAtLeast(0)
                    pillX = cx
                    lp.x = cx
                    runCatching { wm.updateViewLayout(r, lp) }
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Confirmation panel
    // ---------------------------------------------------------------------

    private fun showConfirm(ui: OverlayUi) {
        val r = ensureRoot()
        val lp = baseParams().apply {
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        }
        windowParams = lp
        currentMode = OverlayMode.CONFIRM
        r.removeAllViews()

        val layer = FrameLayout(service).apply {
            setBackgroundColor(Color.parseColor("#B3070B10"))
            isClickable = true
            setOnClickListener { /* modal: swallow taps on the dimmed backdrop */ }
        }

        val panel = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(14))
            background = rounded(BG_PILL, 22f, withAlpha(ACCENT, 0x99), 1.2f)
            elevation = dpF(12f)
            isClickable = true
        }

        val lines = ui.detail.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val summary = lines.firstOrNull() ?: "执行敏感操作"
        val rest = lines.drop(1)

        panel.addView(TextView(service).apply {
            text = "敏感操作 · 需要你确认"
            setTextColor(ACCENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
        })
        panel.addView(TextView(service).apply {
            text = summary
            setTextColor(TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(6), 0, 0)
        })
        if (rest.isNotEmpty()) {
            panel.addView(TextView(service).apply {
                text = rest.joinToString("\n")
                setTextColor(Color.parseColor("#D6E0EA"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setLineSpacing(dpF(3f), 1f)
                setPadding(0, dp(10), 0, 0)
            })
        }
        panel.addView(TextView(service).apply {
            text = "只有你同意后 Jerica 才会执行这一步；拒绝后该操作不会发生。"
            setTextColor(MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(12), 0, 0)
        })

        val row = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(16), 0, 0)
        }
        val deny = panelButton("拒绝", bg = Color.parseColor("#1E2A36"), fg = TEXT, stroke = Color.parseColor("#3A4A5C"), bold = false)
        deny.setOnClickListener { controller.confirmSensitive(ui.confirmId, false) }
        val allow = panelButton("允许执行", bg = PRIMARY, fg = Color.parseColor("#04281F"), stroke = null, bold = true)
        allow.setOnClickListener { controller.confirmSensitive(ui.confirmId, true) }
        row.addView(deny, LinearLayout.LayoutParams(0, dp(46), 1f).apply { marginEnd = dp(10) })
        row.addView(allow, LinearLayout.LayoutParams(0, dp(46), 1.25f))
        panel.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val stop = TextView(service).apply {
            text = "停止整个任务"
            gravity = Gravity.CENTER
            setTextColor(DANGER)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8), dp(14), dp(8), dp(2))
            isClickable = true
            setOnClickListener { controller.stop() }
        }
        panel.addView(stop, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val panelWidth = min(screenW - dp(40), dp(440)).coerceAtLeast(dp(240))
        layer.addView(panel, FrameLayout.LayoutParams(panelWidth, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        r.addView(layer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        val attached = if (r.parent == null) {
            runCatching { wm.addView(r, lp) }.isSuccess
        } else {
            runCatching { wm.updateViewLayout(r, lp) }.isSuccess
        }
        if (!attached) {
            root = null
            currentMode = null
        }
    }

    private fun panelButton(label: String, bg: Int, fg: Int, stroke: Int?, bold: Boolean): TextView =
        TextView(service).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(fg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            background = rounded(bg, 14f, stroke, 1f)
            isClickable = true
            isFocusable = true
        }

    // ---------------------------------------------------------------------
    // Window helpers
    // ---------------------------------------------------------------------

    private fun ensureRoot(): FrameLayout = root ?: FrameLayout(service).also { root = it }

    private fun detachView() {
        val r = root
        root = null
        currentMode = null
        windowParams = null
        if (r != null) {
            runCatching { if (r.parent != null) wm.removeViewImmediate(r) }
        }
    }

    private fun baseParams(): WindowManager.LayoutParams = WindowManager.LayoutParams().apply {
        type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        format = PixelFormat.TRANSLUCENT
        if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
        if (Build.VERSION.SDK_INT >= 28) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun openApp() {
        runCatching {
            service.startActivity(
                Intent(service, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                ),
            )
        }
    }

    private fun dp(value: Int): Int = (value * density).toInt()
    private fun dpF(value: Float): Float = value * density

    private fun rounded(color: Int, radiusDp: Float, strokeColor: Int? = null, strokeDp: Float = 1f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radiusDp * density
            if (strokeColor != null) setStroke((strokeDp * density).toInt().coerceAtLeast(1), strokeColor)
        }

    private fun oval(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun withAlpha(color: Int, alpha: Int): Int = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    private companion object {
        val PRIMARY = Color.parseColor("#7CE3C4")
        val ACCENT = Color.parseColor("#FFD166")
        val DANGER = Color.parseColor("#FF6B6B")
        val TEXT = Color.parseColor("#E8EEF5")
        val MUTED = Color.parseColor("#8FA1B3")
        val BG_PILL = Color.parseColor("#F2141B24")
    }
}

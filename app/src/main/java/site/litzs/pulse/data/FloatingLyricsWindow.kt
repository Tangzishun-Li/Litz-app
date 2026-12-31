package site.litzs.pulse.data

import android.app.KeyguardManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.os.PowerManager
import android.text.TextUtils
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams as WindowParams
import android.view.accessibility.AccessibilityManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt
import site.litzs.pulse.R

/** Also used by the player sheet, so locking never makes the real window darker than its preview. */
internal fun floatingLyricsOpacity(context: Context, options: FloatingLyricsOptions): Float {
    val limit = if (options.locked && Build.VERSION.SDK_INT >= 31) {
        try {
            context.getSystemService(InputManager::class.java)?.maximumObscuringOpacityForTouch ?: .8f
        } catch (_: RuntimeException) {
            .8f
        }
    } else null
    return floatingLyricsAlpha(options.opacity, limit)
}

/** One small window owned by the playback service. All calls are on the main thread. */
internal class FloatingLyricsWindow(context: Context) {
    private val app = context.applicationContext
    private var host: Context? = null
    private var active: LyricsBubble? = null
    private var closed = false

    private fun windowContext(): Context {
        if (Build.VERSION.SDK_INT < 30) return app
        host?.let { return it }
        val display = requireNotNull(app.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY))
        return app.createDisplayContext(display).createWindowContext(WindowParams.TYPE_APPLICATION_OVERLAY, null)
            .also { host = it }
    }

    fun render(line: FloatingLine, options: FloatingLyricsOptions): Boolean {
        try {
            if (!closed && options.enabled && line.primary.isNotBlank() && app.canShowLyrics()) {
                val bubble = active ?: LyricsBubble(windowContext(), ::hide).also { active = it }
                bubble.bind(line, options)
                return true
            }
        } catch (_: RuntimeException) {
            // Permission can be revoked between checking it and adding/updating the window.
            host = null
        }
        hide()
        return false
    }

    fun hide() {
        val bubble = active ?: return
        active = null
        bubble.release()
    }

    fun close() {
        closed = true
        hide()
        host = null
    }
}

private fun Context.canShowLyrics(): Boolean {
    val guard = getSystemService(KeyguardManager::class.java) ?: return false
    return !guard.isKeyguardLocked && !guard.isDeviceLocked &&
        getSystemService(PowerManager::class.java)?.isInteractive == true && FloatingLyricsPrefs.permitted(this)
}

private class LyricsBubble(context: Context, private val dismiss: () -> Unit) : LinearLayout(context) {
    private val manager = requireNotNull(context.getSystemService(WindowManager::class.java))
    private val app = context.applicationContext
    private val baseFlags = WindowParams.FLAG_NOT_FOCUSABLE or WindowParams.FLAG_NOT_TOUCH_MODAL or WindowParams.FLAG_SECURE
    private val window = WindowParams(1, 1, WindowParams.TYPE_APPLICATION_OVERLAY, baseFlags, PixelFormat.TRANSLUCENT).apply {
        // Drag coordinates and saved anchors measure physical distance from the left in every locale.
        gravity = Gravity.LEFT or Gravity.TOP
        if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
        if (Build.VERSION.SDK_INT >= 30) {
            setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            setFitInsetsIgnoringVisibility(true)
        }
    }
    private val primary = label()
    private val secondary = label()
    private val controls = LinearLayout(context).apply {
        orientation = HORIZONTAL
        visibility = GONE
    }
    private lateinit var options: FloatingLyricsOptions
    private lateinit var horizontal: FloatingLyricsAxis
    private lateinit var vertical: FloatingLyricsAxis
    private var mounted = false
    private var disposed = false
    private var lastLine: FloatingLine? = null
    private var press: Press? = null
    private var slop = 0
    private val collapse = Runnable { toolbar(false) }
    private val reflow = Runnable { redraw { arrange() } }

    init {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        filterTouchesWhenObscured = true
        addView(primary, LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        addView(secondary, LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        addView(controls)
        action("A−", "缩小歌词") { resize(-1) }
        action("A+", "放大歌词") { resize(1) }
        action("锁定", "锁定歌词位置") { FloatingLyricsPrefs.update(app) { it.copy(locked = true) } }
        action("关闭", "关闭桌面歌词") {
            dismiss()
            FloatingLyricsPrefs.update(app) { it.copy(enabled = false) }
        }
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

    private fun label() = TextView(context).apply {
        gravity = Gravity.CENTER
        ellipsize = TextUtils.TruncateAt.END
        setTextIsSelectable(false)
    }

    private fun action(caption: String, description: String, run: () -> Unit) {
        controls.addView(TextView(context).apply {
            text = caption
            contentDescription = description
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setSingleLine()
            setOnClickListener {
                if (!disposed && !options.locked) run()
            }
        }, LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
    }

    private fun resize(by: Int) {
        FloatingLyricsPrefs.update(app) { it.copy(fontSp = (it.fontSp + by).coerceIn(11, 28)) }
        if (!disposed) scheduleCollapse()
    }

    private fun scheduleCollapse() {
        removeCallbacks(collapse)
        val timeout = if (Build.VERSION.SDK_INT >= 29) {
            context.getSystemService(AccessibilityManager::class.java)?.getRecommendedTimeoutMillis(
                3500, AccessibilityManager.FLAG_CONTENT_CONTROLS
            )
        } else null
        postDelayed(collapse, timeout?.toLong() ?: 3500L)
    }

    private fun toolbar(open: Boolean) {
        if (disposed || options.locked) return
        controls.visibility = if (open) VISIBLE else GONE
        if (open) scheduleCollapse() else removeCallbacks(collapse)
        redraw { arrange() }
    }

    fun bind(line: FloatingLine, value: FloatingLyricsOptions) {
        if (mounted && line == lastLine && value == options) return
        lastLine = line
        options = value
        isClickable = !value.locked
        if (value.locked) {
            controls.visibility = GONE
            removeCallbacks(collapse)
            press = null
        }
        // Bound layout work even when a malformed timestamp covers an entire document.
        primary.text = line.primary.take(512).dropLastWhile { it.isHighSurrogate() }
        secondary.text = if (value.translation) line.secondary.take(512).dropLastWhile { it.isHighSurrogate() } else ""
        arrange()
    }

    private fun style(view: TextView, sp: Float, color: Int, font: Typeface) {
        view.typeface = font
        view.setTextColor(color)
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        val density = resources.displayMetrics.density
        view.setShadowLayer(1.8f * density, 0f, .5f * density, if (options.darkText) Color.WHITE else Color.BLACK)
    }

    private fun measureContents(area: Point) {
        val inset = dp(6)
        minimumWidth = dp(40)
        minimumHeight = dp(40)
        setPadding(inset, dp(3), inset, dp(3))
        val maxWidth = (area.x - inset * 2).coerceAtLeast(1)
        val lyricsWidth = (area.x * options.widthPercent.coerceIn(35, 95) / 100 - 2 * inset).coerceIn(1, maxWidth)
        primary.maxWidth = lyricsWidth
        secondary.maxWidth = lyricsWidth
        val ink = if (options.darkText) Color.BLACK else Color.WHITE
        val wenkai = app.getSharedPreferences("appearance", Context.MODE_PRIVATE).getBoolean("wenkai", true)
        val font = if (wenkai) resources.getFont(R.font.lxgw_wenkai_medium) else Typeface.DEFAULT_BOLD
        val size = options.fontSp.coerceIn(11, 28).toFloat()
        style(primary, size, ink, font)
        style(secondary, (size * .84f).coerceAtLeast(10f), ink, font)
        secondary.alpha = .88f
        val barHeight = dp(44)
        if (controls.visibility == VISIBLE) {
            controls.layoutParams = LayoutParams(minOf(dp(192), maxWidth), barHeight)
            controls.background = GradientDrawable().apply {
                cornerRadius = barHeight / 2f
                setColor(0xe61b2836.toInt())
            }
            for (i in 0 until controls.childCount) {
                val label = controls.getChildAt(i) as TextView
                label.isEnabled = (i != 0 || options.fontSp > 11) && (i != 1 || options.fontSp < 28)
                label.alpha = if (label.isEnabled) 1f else .45f
                label.setAutoSizeTextTypeUniformWithConfiguration(dp(10), dp(15), 1, TypedValue.COMPLEX_UNIT_PX)
            }
        }
        val reserved = if (controls.visibility == VISIBLE) barHeight else 0
        val remaining = area.y - reserved - paddingTop - paddingBottom
        primary.maxLines = if (remaining >= primary.lineHeight * 2) 2 else 1
        secondary.maxLines = 1
        secondary.visibility = if (secondary.text.isNotBlank() && remaining >= primary.maxLines * primary.lineHeight + secondary.lineHeight)
            VISIBLE else GONE
        measure(MeasureSpec.makeMeasureSpec(area.x, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(area.y, MeasureSpec.AT_MOST))
    }

    /** WindowManager already fits the parent frame to these insets; subtract them only from travel. */
    private fun available(): Point {
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = manager.currentWindowMetrics
            val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            return Point(metrics.bounds.width() - bars.left - bars.right, metrics.bounds.height() - bars.top - bars.bottom)
        }
        if (isAttachedToWindow) {
            val frame = Rect()
            getWindowVisibleDisplayFrame(frame)
            if (!frame.isEmpty) return Point(frame.width(), frame.height())
        }
        @Suppress("DEPRECATION")
        return Point().also { manager.defaultDisplay.getSize(it) }
    }

    private fun arrange() {
        val area = available()
        require(area.x > 0 && area.y > 0)
        slop = ViewConfiguration.get(context).scaledTouchSlop
        measureContents(area)
        horizontal = FloatingLyricsAxis(area.x, measuredWidth, dp(4))
        vertical = FloatingLyricsAxis(area.y, measuredHeight, dp(4))
        window.width = measuredWidth
        window.height = measuredHeight
        // A new phrase can change the measured size in the middle of a drag.
        val drag = press?.moved == true
        window.x = if (drag) horizontal.drag(window.x, 0f) else horizontal.offset(options.xFraction)
        window.y = if (drag) vertical.drag(window.y, 0f) else vertical.offset(options.yFraction)
        window.flags = if (options.locked) baseFlags or WindowParams.FLAG_NOT_TOUCHABLE else baseFlags
        window.alpha = floatingLyricsOpacity(context, options)
        if (mounted) manager.updateViewLayout(this, window)
        else {
            manager.addView(this, window)
            mounted = true
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // On older releases the frame excluding system decorations is available only after attachment.
        if (Build.VERSION.SDK_INT < 30 && !disposed) post(reflow)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        press = null
        controls.visibility = GONE
        removeCallbacks(collapse)
        removeCallbacks(reflow)
        if (mounted && !disposed) post(reflow)
    }

    private inline fun redraw(verify: Boolean = true, block: () -> Unit) {
        if (disposed || !mounted) return
        try {
            if (!verify || app.canShowLyrics()) block() else dismiss()
        } catch (_: RuntimeException) {
            dismiss()
        }
    }

    private class Press(val x: Float, val y: Float, val originX: Int, val originY: Int, var moved: Boolean = false)

    override fun performClick(): Boolean {
        if (disposed || !mounted || !isClickable) return false
        super.performClick()
        toolbar(controls.visibility != VISIBLE)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (disposed || options.locked) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                press = Press(event.rawX, event.rawY, window.x, window.y)
                removeCallbacks(collapse)
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val touch = press ?: return true
                val dx = event.rawX - touch.x
                val dy = event.rawY - touch.y
                if (dx * dx + dy * dy > slop * slop) touch.moved = true
                if (touch.moved) {
                    val x = horizontal.drag(touch.originX, dx)
                    val y = vertical.drag(touch.originY, dy)
                    if (window.x != x || window.y != y) {
                        window.x = x
                        window.y = y
                        // Avoid binder calls for the keyguard, display and app-op on every pointer move.
                        redraw(verify = event.actionMasked == MotionEvent.ACTION_UP) { manager.updateViewLayout(this, window) }
                    }
                }
                if (event.actionMasked == MotionEvent.ACTION_UP && !disposed) {
                    press = null
                    if (!touch.moved) performClick()
                    else {
                        val x = horizontal.fraction(window.x, options.xFraction)
                        val y = vertical.fraction(window.y, options.yFraction)
                        FloatingLyricsPrefs.update(app) { it.copy(xFraction = x, yFraction = y) }
                        if (controls.visibility == VISIBLE) scheduleCollapse()
                    }
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                press = null
                toolbar(false)
            }
        }
        return true
    }

    fun release() {
        disposed = true
        removeCallbacks(collapse)
        removeCallbacks(reflow)
        press = null
        lastLine = null
        primary.text = ""
        secondary.text = ""
        visibility = GONE
        if (mounted || parent != null) {
            mounted = false
            try {
                manager.removeViewImmediate(this)
            } catch (_: RuntimeException) {
                // A revoked permission or display removal may have detached the root already.
            }
        }
    }
}

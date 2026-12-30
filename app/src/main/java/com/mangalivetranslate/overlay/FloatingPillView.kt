package com.mangalivetranslate.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.mangalivetranslate.R
import com.mangalivetranslate.core.TextRect
import kotlin.math.abs

/**
 * Compact draggable floating control pill with:
 * - Status dot
 * - Auto ON/OFF toggle
 * - Manual scan trigger
 * - Hide/Show overlays toggle
 * - Stop service button
 */
class FloatingPillView(
    context: Context,
    private val listener: Listener
) : LinearLayout(context) {

    interface Listener {
        fun onToggleAuto()
        fun onToggleOnlineMode()
        fun onManualScan()
        fun onToggleVisibility()
        fun onStopService()
        fun onDragMoved(deltaX: Int, deltaY: Int)
        fun onDragFinished()
    }

    enum class PillStatus {
        IDLE,
        SCROLLING,
        TRANSLATING,
        HIDDEN,
        ERROR
    }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val screenLocation = IntArray(2)

    private val statusDot: View
    private val autoButton: TextView
    private val modeButton: TextView
    private val scanButton: ImageButton
    private val visibilityButton: ImageButton
    private val stopButton: ImageButton

    private var downRawX = 0f
    private var downRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var isDragging = false

    private val dragTouchListener = OnTouchListener { v, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                isDragging = false
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val totalDx = abs(event.rawX - downRawX)
                val totalDy = abs(event.rawY - downRawY)
                if (isDragging || totalDx > touchSlop || totalDy > touchSlop) {
                    isDragging = true
                    val dx = (event.rawX - lastRawX).toInt()
                    val dy = (event.rawY - lastRawY).toInt()
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    if (dx != 0 || dy != 0) {
                        listener.onDragMoved(dx, dy)
                    }
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                if (isDragging) {
                    isDragging = false
                    listener.onDragFinished()
                }
                v.performClick()
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                true
            }
            else -> false
        }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val padH = dp(9)
        val padV = dp(6)
        setPadding(padH, padV, padH, padV)
        elevation = dp(10).toFloat()

        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24).toFloat()
            setColor(Color.argb(232, 22, 24, 30))
            setStroke(dp(1), Color.argb(110, 255, 255, 255))
        }

        // Status indicator dot (also serves as comfortable drag handle)
        statusDot = View(context).apply {
            val size = dp(10)
            layoutParams = LayoutParams(size, size).apply {
                marginEnd = dp(6)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#34D399"))
            }
        }
        addView(statusDot)

        // Auto ON/OFF pill chip
        autoButton = TextView(context).apply {
            text = context.getString(R.string.pill_auto_on)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTextColor(Color.WHITE)
            setPadding(dp(7), dp(4), dp(7), dp(4))
            background = createChipBackground(enabled = true)
            contentDescription = context.getString(R.string.cd_toggle_auto)
            setOnClickListener { listener.onToggleAuto() }
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
        }
        addView(autoButton)

        // ONLINE / OFFLINE mode chip
        modeButton = TextView(context).apply {
            text = context.getString(R.string.pill_offline)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.parseColor("#D1D5DB"))
            setPadding(dp(7), dp(4), dp(7), dp(4))
            background = createOnlineChipBackground(online = false)
            contentDescription = context.getString(R.string.cd_toggle_online)
            setOnClickListener { listener.onToggleOnlineMode() }
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(2)
            }
        }
        addView(modeButton)

        // Manual scan button
        scanButton = createIconButton(
            iconRes = R.drawable.ic_scan,
            contentDesc = context.getString(R.string.cd_manual_scan)
        ) {
            listener.onManualScan()
        }
        addView(scanButton)

        // Hide/Show button
        visibilityButton = createIconButton(
            iconRes = R.drawable.ic_visibility,
            contentDesc = context.getString(R.string.cd_toggle_visibility)
        ) {
            listener.onToggleVisibility()
        }
        addView(visibilityButton)

        // Stop button
        stopButton = createIconButton(
            iconRes = R.drawable.ic_stop,
            contentDesc = context.getString(R.string.cd_stop_service),
            tintColor = Color.parseColor("#F87171")
        ) {
            listener.onStopService()
        }
        addView(stopButton)

        // Make the pill container itself draggable while preserving clicks.
        setOnTouchListener(dragTouchListener)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                lastRawX = ev.rawX
                lastRawY = ev.rawY
                isDragging = false
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                val totalDx = abs(ev.rawX - downRawX)
                val totalDy = abs(ev.rawY - downRawY)
                if (totalDx > touchSlop || totalDy > touchSlop) {
                    isDragging = true
                    return true
                }
            }
        }
        return false
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    fun updateAutoState(enabled: Boolean) {
        autoButton.text = context.getString(if (enabled) R.string.pill_auto_on else R.string.pill_auto_off)
        autoButton.background = createChipBackground(enabled)
        autoButton.setTextColor(if (enabled) Color.parseColor("#0B141A") else Color.parseColor("#D1D5DB"))
    }

    fun updateOnlineModeState(online: Boolean) {
        modeButton.text = context.getString(if (online) R.string.pill_online else R.string.pill_offline)
        modeButton.background = createOnlineChipBackground(online)
        modeButton.setTextColor(if (online) Color.parseColor("#081426") else Color.parseColor("#D1D5DB"))
    }

    fun updateVisibilityState(visible: Boolean) {
        val icon = if (visible) R.drawable.ic_visibility else R.drawable.ic_visibility_off
        visibilityButton.setImageResource(icon)
    }

    fun updateStatus(status: PillStatus) {
        val color = when (status) {
            PillStatus.IDLE -> Color.parseColor("#34D399")        // Green
            PillStatus.SCROLLING -> Color.parseColor("#FBBF24")   // Amber
            PillStatus.TRANSLATING -> Color.parseColor("#60A5FA") // Blue
            PillStatus.HIDDEN -> Color.parseColor("#9CA3AF")      // Gray
            PillStatus.ERROR -> Color.parseColor("#F87171")       // Red
        }
        (statusDot.background as? GradientDrawable)?.setColor(color)
    }

    /**
     * Returns screen-space bounding box of this pill (with padding) so [FrameDiffDetector]
     * ignores it when checking for scroll motion.
     */
    fun getExclusionRect(extraPaddingPx: Int = dp(12)): TextRect? {
        if (visibility != VISIBLE || width <= 0 || height <= 0) return null
        getLocationOnScreen(screenLocation)
        val x = screenLocation[0]
        val y = screenLocation[1]
        return TextRect(
            left = x - extraPaddingPx,
            top = y - extraPaddingPx,
            right = x + width + extraPaddingPx,
            bottom = y + height + extraPaddingPx
        )
    }

    private fun createIconButton(
        iconRes: Int,
        contentDesc: String,
        tintColor: Int = Color.parseColor("#E5E7EB"),
        onClick: () -> Unit
    ): ImageButton = ImageButton(context).apply {
        val size = dp(30)
        layoutParams = LayoutParams(size, size).apply {
            marginStart = dp(1)
        }
        setPadding(dp(5), dp(5), dp(5), dp(5))
        background = ContextCompat.getDrawable(context, R.drawable.bg_pill_icon_ripple)
        setImageResource(iconRes)
        setColorFilter(tintColor)
        scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        contentDescription = contentDesc
        setOnClickListener { onClick() }
    }

    private fun createChipBackground(enabled: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(14).toFloat()
        if (enabled) {
            setColor(Color.parseColor("#34D399"))
        } else {
            setColor(Color.argb(65, 255, 255, 255))
            setStroke(dp(1), Color.argb(80, 255, 255, 255))
        }
    }

    private fun createOnlineChipBackground(online: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(14).toFloat()
        if (online) {
            setColor(Color.parseColor("#60A5FA"))
        } else {
            setColor(Color.argb(55, 255, 255, 255))
            setStroke(dp(1), Color.argb(75, 255, 255, 255))
        }
    }

    private fun dp(value: Int): Int = (value * density).toInt()
}

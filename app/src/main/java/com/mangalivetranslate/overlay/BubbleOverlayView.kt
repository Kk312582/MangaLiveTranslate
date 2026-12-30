package com.mangalivetranslate.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import com.mangalivetranslate.core.BubbleStyle
import com.mangalivetranslate.core.TextRect
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class TranslatedBubble(
    val sourceBox: TextRect,
    val englishText: String,
    val isVerticalSource: Boolean
)

/**
 * Full-screen non-touchable overlay that draws auto-sizing English manga bubbles
 * using [StaticLayout] in either White Manga or Dark Translucent style.
 */
class BubbleOverlayView(context: Context) : View(context) {

    private data class RenderedBubble(
        val rect: RectF,
        val layout: StaticLayout,
        val textStartY: Float,
        val padX: Float,
        val cornerRadius: Float
    )

    private var bubbles: List<TranslatedBubble> = emptyList()
    private var renderedBubbles: List<RenderedBubble> = emptyList()
    private var bubbleStyle: BubbleStyle = BubbleStyle.WHITE_MANGA
    private var overlaysVisible: Boolean = true
    private var lastLayoutWidth: Int = 0
    private var lastLayoutHeight: Int = 0

    private val density = resources.displayMetrics.density
    private val minTextSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 9f, resources.displayMetrics)
    private val maxTextSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 17f, resources.displayMetrics)
    private val defaultPadX = 7f * density
    private val defaultPadY = 5f * density
    private val screenMargin = 8f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val screenLocation = IntArray(2)

    init {
        isClickable = false
        isFocusable = false
        setWillNotDraw(false)
        applyStylePaints()
    }

    fun setStyle(style: BubbleStyle) {
        if (bubbleStyle == style) return
        bubbleStyle = style
        applyStylePaints()
        if (bubbles.isNotEmpty() && width > 0 && height > 0) {
            rebuildLayouts(width, height)
        }
        invalidate()
    }

    fun setBubbles(newBubbles: List<TranslatedBubble>) {
        bubbles = newBubbles
        if (width > 0 && height > 0) {
            rebuildLayouts(width, height)
        }
        invalidate()
    }

    fun clearBubbles() {
        bubbles = emptyList()
        renderedBubbles = emptyList()
        invalidate()
    }

    fun setOverlaysVisible(visible: Boolean) {
        if (overlaysVisible == visible) return
        overlaysVisible = visible
        invalidate()
    }

    /**
     * Returns screen-space bounding boxes of currently drawn bubbles so [FrameDiffDetector]
     * can mask them out and avoid feedback loops.
     */
    fun getExclusionRects(extraPaddingPx: Int = (10f * density).roundToInt()): List<TextRect> {
        if (!overlaysVisible || renderedBubbles.isEmpty() || visibility != VISIBLE) {
            return emptyList()
        }
        getLocationOnScreen(screenLocation)
        val offsetX = screenLocation[0]
        val offsetY = screenLocation[1]
        return renderedBubbles.map { item ->
            TextRect(
                left = (item.rect.left + offsetX - extraPaddingPx).toInt(),
                top = (item.rect.top + offsetY - extraPaddingPx).toInt(),
                right = (item.rect.right + offsetX + extraPaddingPx).toInt(),
                bottom = (item.rect.bottom + offsetY + extraPaddingPx).toInt()
            )
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && (w != lastLayoutWidth || h != lastLayoutHeight)) {
            rebuildLayouts(w, h)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!overlaysVisible || renderedBubbles.isEmpty()) return

        for (item in renderedBubbles) {
            canvas.drawRoundRect(item.rect, item.cornerRadius, item.cornerRadius, fillPaint)
            canvas.drawRoundRect(item.rect, item.cornerRadius, item.cornerRadius, strokePaint)

            canvas.save()
            canvas.translate(item.rect.left + item.padX, item.textStartY)
            item.layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun applyStylePaints() {
        when (bubbleStyle) {
            BubbleStyle.WHITE_MANGA -> {
                fillPaint.color = Color.argb(248, 255, 255, 255)
                strokePaint.color = Color.argb(180, 32, 32, 36)
                textPaint.color = Color.rgb(18, 18, 22)
            }
            BubbleStyle.DARK_TRANSLUCENT -> {
                fillPaint.color = Color.argb(226, 16, 18, 24)
                strokePaint.color = Color.argb(75, 235, 240, 255)
                textPaint.color = Color.rgb(248, 250, 252)
            }
        }
    }

    private fun rebuildLayouts(viewWidth: Int, viewHeight: Int) {
        lastLayoutWidth = viewWidth
        lastLayoutHeight = viewHeight
        if (bubbles.isEmpty()) {
            renderedBubbles = emptyList()
            return
        }

        getLocationOnScreen(screenLocation)
        val offsetX = screenLocation[0].toFloat()
        val offsetY = screenLocation[1].toFloat()

        val result = ArrayList<RenderedBubble>(bubbles.size)
        for (bubble in bubbles) {
            val text = bubble.englishText.trim()
            if (text.isEmpty()) continue

            val clampedRect = computeReadableBubbleRect(
                src = bubble.sourceBox,
                isVerticalSource = bubble.isVerticalSource,
                offsetX = offsetX,
                offsetY = offsetY,
                maxWidth = viewWidth.toFloat(),
                maxHeight = viewHeight.toFloat(),
                textLength = text.length
            )

            // Compute padding strictly AFTER clamping so text can never clip at screen edges.
            val padX = defaultPadX.coerceAtMost(clampedRect.width() * 0.12f)
            val padY = defaultPadY.coerceAtMost(clampedRect.height() * 0.12f)
            val innerW = (clampedRect.width() - padX * 2f).toInt().coerceAtLeast(24)
            val innerH = (clampedRect.height() - padY * 2f).toInt().coerceAtLeast(18)

            val layout = fitStaticLayout(text, innerW, innerH)
            val finalRect = if (layout.height > innerH) {
                val extra = (layout.height - innerH) / 2f + 2f * density
                RectF(
                    clampedRect.left,
                    (clampedRect.top - extra).coerceAtLeast(screenMargin),
                    clampedRect.right,
                    (clampedRect.bottom + extra).coerceAtMost(viewHeight - screenMargin)
                )
            } else {
                clampedRect
            }

            val textStartY = finalRect.top + (finalRect.height() - layout.height) / 2f
            val cornerRadius = min(finalRect.width(), finalRect.height()).coerceAtMost(48f * density) * 0.22f

            result.add(
                RenderedBubble(
                    rect = finalRect,
                    layout = layout,
                    textStartY = textStartY.coerceAtLeast(finalRect.top + padY * 0.5f),
                    padX = padX,
                    cornerRadius = cornerRadius.coerceIn(7f * density, 14f * density)
                )
            )
        }
        renderedBubbles = result
    }

    /**
     * Vertical Japanese speech columns are tall and narrow; widen slightly around the same center
     * without ballooning across artwork or faces.
     */
    private fun computeReadableBubbleRect(
        src: TextRect,
        isVerticalSource: Boolean,
        offsetX: Float,
        offsetY: Float,
        maxWidth: Float,
        maxHeight: Float,
        textLength: Int
    ): RectF {
        var left = src.left - offsetX - defaultPadX
        var top = src.top - offsetY - defaultPadY
        var right = src.right - offsetX + defaultPadX
        var bottom = src.bottom - offsetY + defaultPadY

        val w = right - left
        val h = bottom - top

        val minReadableW = (when {
            textLength > 48 -> 118f
            textLength > 20 -> 94f
            else -> 64f
        }) * density

        val desiredW = if (isVerticalSource) {
            max(w, min(h * 0.65f, maxWidth * 0.42f)).coerceAtLeast(minReadableW)
        } else {
            max(w, minReadableW).coerceAtMost(maxWidth - screenMargin * 2f)
        }

        if (desiredW > w) {
            val centerX = (left + right) / 2f
            left = centerX - desiredW / 2f
            right = centerX + desiredW / 2f
        }

        val minReadableH = 30f * density
        if (h < minReadableH) {
            val centerY = (top + bottom) / 2f
            top = centerY - minReadableH / 2f
            bottom = centerY + minReadableH / 2f
        }

        // Strict screen-bounds clamping on BOTH sides.
        if (left < screenMargin) {
            right += (screenMargin - left)
            left = screenMargin
        }
        if (right > maxWidth - screenMargin) {
            left -= (right - (maxWidth - screenMargin))
            right = maxWidth - screenMargin
        }
        left = left.coerceIn(screenMargin, (maxWidth - screenMargin - 32f).coerceAtLeast(screenMargin))
        right = right.coerceIn(left + 32f, (maxWidth - screenMargin).coerceAtLeast(left + 32f))

        if (top < screenMargin) {
            bottom += (screenMargin - top)
            top = screenMargin
        }
        if (bottom > maxHeight - screenMargin) {
            top -= (bottom - (maxHeight - screenMargin))
            bottom = maxHeight - screenMargin
        }
        top = top.coerceIn(screenMargin, (maxHeight - screenMargin - 24f).coerceAtLeast(screenMargin))
        bottom = bottom.coerceIn(top + 24f, (maxHeight - screenMargin).coerceAtLeast(top + 24f))

        return RectF(left, top, right, bottom)
    }

    private fun fitStaticLayout(text: String, innerWidth: Int, innerHeight: Int): StaticLayout {
        var low = minTextSizePx
        var high = maxTextSizePx
        var bestLayout: StaticLayout? = null

        repeat(8) {
            val mid = (low + high) / 2f
            val candidate = buildLayout(text, innerWidth, mid)
            val fitsHeight = candidate.height <= innerHeight
            val fitsWidth = maxLineWidth(candidate) <= innerWidth + 1f
            if (fitsHeight && fitsWidth) {
                bestLayout = candidate
                low = mid
            } else {
                high = mid
            }
        }

        return bestLayout ?: buildLayout(text, innerWidth, minTextSizePx)
    }

    private fun buildLayout(text: String, widthPx: Int, textSizePx: Float): StaticLayout {
        textPaint.textSize = textSizePx
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.04f)
            .build()
    }

    private fun maxLineWidth(layout: StaticLayout): Float {
        var maxW = 0f
        for (i in 0 until layout.lineCount) {
            maxW = max(maxW, ceil(layout.getLineWidth(i)))
        }
        return maxW
    }
}

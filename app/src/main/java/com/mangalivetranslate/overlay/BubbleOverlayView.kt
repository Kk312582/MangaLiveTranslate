package com.mangalivetranslate.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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
 * Full-screen non-touchable overlay that draws auto-sizing English manga bubbles tightly over
 * only the regions where Japanese text was actually written.
 *
 * Each [RenderedBubble] holds its own immutable [StaticLayout] built with a dedicated [TextPaint]
 * snapshot so font sizes never leak across bubbles during drawing.
 */
class BubbleOverlayView(context: Context) : View(context) {

    private data class RenderedBubble(
        val rect: RectF,
        val layout: StaticLayout,
        val textStartY: Float,
        val padX: Float,
        val padY: Float,
        val cornerRadius: Float
    )

    private var bubbles: List<TranslatedBubble> = emptyList()
    private var renderedBubbles: List<RenderedBubble> = emptyList()
    private var bubbleStyle: BubbleStyle = BubbleStyle.WHITE_MANGA
    private var overlaysVisible: Boolean = true
    private var lastLayoutWidth: Int = 0
    private var lastLayoutHeight: Int = 0

    private val density = resources.displayMetrics.density
    private val minTextSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 7.5f, resources.displayMetrics)
    private val maxTextSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15.5f, resources.displayMetrics)
    private val tightPadX = 5f * density
    private val tightPadY = 3f * density
    private val screenMargin = 6f * density
    private val minVerticalBubbleGapPx = 3f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val baseTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val clipPath = Path()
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
    fun getExclusionRects(extraPaddingPx: Int = (8f * density).roundToInt()): List<TextRect> {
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

            // Clip text strictly inside the bubble rounded rect so nothing can ever bleed out.
            canvas.save()
            clipPath.reset()
            clipPath.addRoundRect(item.rect, item.cornerRadius, item.cornerRadius, Path.Direction.CW)
            canvas.clipPath(clipPath)
            canvas.translate(item.rect.left + item.padX, item.textStartY)
            item.layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun applyStylePaints() {
        when (bubbleStyle) {
            BubbleStyle.WHITE_MANGA -> {
                fillPaint.color = Color.argb(248, 255, 255, 255)
                strokePaint.color = Color.argb(170, 32, 32, 36)
                baseTextPaint.color = Color.rgb(18, 18, 22)
            }
            BubbleStyle.DARK_TRANSLUCENT -> {
                fillPaint.color = Color.argb(228, 14, 16, 22)
                strokePaint.color = Color.argb(65, 235, 240, 255)
                baseTextPaint.color = Color.rgb(248, 250, 252)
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

        // Step 1: Compute tight text-hugging rectangles around where Japanese was actually written.
        val validBubbles = bubbles.filter { it.englishText.trim().isNotEmpty() }
        val baseRects = validBubbles.map { bubble ->
            computeTightBubbleRect(
                src = bubble.sourceBox,
                isVerticalSource = bubble.isVerticalSource,
                offsetX = offsetX,
                offsetY = offsetY,
                maxWidth = viewWidth.toFloat(),
                maxHeight = viewHeight.toFloat()
            )
        }

        // Step 2: Clamp slight horizontal expansion so adjacent bubbles don't cover each other.
        val adjustedRects = resolveHorizontalOverlaps(baseRects, viewWidth.toFloat())

        // Step 3: Fit each bubble's StaticLayout with its OWN TextPaint snapshot so sizes never leak.
        val result = ArrayList<RenderedBubble>(validBubbles.size)
        for (i in validBubbles.indices) {
            val text = validBubbles[i].englishText.trim()
            val rect = adjustedRects[i]

            val padX = tightPadX.coerceAtMost(rect.width() * 0.10f)
            val padY = tightPadY.coerceAtMost(rect.height() * 0.10f)
            val innerW = (rect.width() - padX * 2f).toInt().coerceAtLeast(18)
            val innerH = (rect.height() - padY * 2f).toInt().coerceAtLeast(14)

            val layout = fitStaticLayout(text, innerW, innerH)
            val textStartY = rect.top + (rect.height() - layout.height) / 2f
            val cornerRadius = min(rect.width(), rect.height()).coerceAtMost(36f * density) * 0.20f

            result.add(
                RenderedBubble(
                    rect = rect,
                    layout = layout,
                    textStartY = textStartY.coerceAtLeast(rect.top + padY * 0.4f),
                    padX = padX,
                    padY = padY,
                    cornerRadius = cornerRadius.coerceIn(5f * density, 12f * density)
                )
            )
        }
        renderedBubbles = result
    }

    /**
     * Hugs the exact written Japanese bounds tightly with minimal padding.
     *
     * Only ultra-narrow vertical strips get a gentle width nudge (up to ~1.35x source width,
     * capped at 32% of screen width) so English letters stay readable without covering artwork.
     */
    private fun computeTightBubbleRect(
        src: TextRect,
        isVerticalSource: Boolean,
        offsetX: Float,
        offsetY: Float,
        maxWidth: Float,
        maxHeight: Float
    ): RectF {
        var left = src.left - offsetX - tightPadX
        var top = src.top - offsetY - tightPadY
        var right = src.right - offsetX + tightPadX
        var bottom = src.bottom - offsetY + tightPadY

        val rawW = (right - left).coerceAtLeast(24f)
        val rawH = (bottom - top).coerceAtLeast(20f)

        // Minimal readability floor for ultra-thin vertical single columns only.
        if (isVerticalSource) {
            val minWidthForVertical = (48f * density).coerceAtMost(maxWidth * 0.30f)
            val targetW = max(rawW, min(rawW * 1.35f, maxWidth * 0.32f))
                .coerceAtLeast(minWidthForVertical)
                .coerceAtMost(maxWidth - screenMargin * 2f)
            if (targetW > rawW) {
                val centerX = (left + right) / 2f
                left = centerX - targetW / 2f
                right = centerX + targetW / 2f
            }
        }

        // Strict screen-bounds clamping on BOTH axes.
        if (left < screenMargin) {
            right += (screenMargin - left)
            left = screenMargin
        }
        if (right > maxWidth - screenMargin) {
            left -= (right - (maxWidth - screenMargin))
            right = maxWidth - screenMargin
        }
        left = left.coerceIn(screenMargin, (maxWidth - screenMargin - 24f).coerceAtLeast(screenMargin))
        right = right.coerceIn(left + 24f, (maxWidth - screenMargin).coerceAtLeast(left + 24f))

        if (top < screenMargin) {
            bottom += (screenMargin - top)
            top = screenMargin
        }
        if (bottom > maxHeight - screenMargin) {
            top -= (bottom - (maxHeight - screenMargin))
            bottom = maxHeight - screenMargin
        }
        top = top.coerceIn(screenMargin, (maxHeight - screenMargin - 20f).coerceAtLeast(screenMargin))
        bottom = bottom.coerceIn(top + 20f, (maxHeight - screenMargin).coerceAtLeast(top + 20f))

        return RectF(left, top, right, bottom)
    }

    /**
     * Prevents expanded neighboring bubbles on the same vertical band from overlapping each other
     * by splitting any shared overlap region cleanly down the midpoint.
     */
    private fun resolveHorizontalOverlaps(rects: List<RectF>, maxWidth: Float): List<RectF> {
        if (rects.size <= 1) return rects
        val copies = rects.map { RectF(it) }

        for (i in copies.indices) {
            for (j in i + 1 until copies.size) {
                val a = copies[i]
                val b = copies[j]

                val vOverlap = min(a.bottom, b.bottom) - max(a.top, b.top)
                if (vOverlap <= 8f * density) continue

                val hOverlap = min(a.right, b.right) - max(a.left, b.left)
                if (hOverlap <= 0f) continue

                // Split overlap down the midpoint horizontally so both stay side-by-side.
                val aIsLeft = a.centerX() <= b.centerX()
                val leftRect = if (aIsLeft) a else b
                val rightRect = if (aIsLeft) b else a

                val mid = (leftRect.right + rightRect.left) / 2f
                val halfGap = minVerticalBubbleGapPx / 2f
                val minWidth = 28f * density

                val newLeftRight = (mid - halfGap).coerceAtLeast(leftRect.left + minWidth)
                val newRightLeft = (mid + halfGap).coerceAtMost(rightRect.right - minWidth)

                if (newLeftRight <= newRightLeft) {
                    leftRect.right = newLeftRight.coerceAtMost(maxWidth - screenMargin)
                    rightRect.left = newRightLeft.coerceAtLeast(screenMargin)
                }
            }
        }
        return copies
    }

    private fun fitStaticLayout(text: String, innerWidth: Int, innerHeight: Int): StaticLayout {
        var low = minTextSizePx
        var high = maxTextSizePx
        var bestLayout: StaticLayout? = null

        repeat(9) {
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

    /**
     * Always allocates a fresh [TextPaint] copy for each layout so [StaticLayout.draw] uses the
     * exact font size calculated for that bubble (never mutated by later binary-search iterations).
     */
    private fun buildLayout(text: String, widthPx: Int, textSizePx: Float): StaticLayout {
        val paintSnapshot = TextPaint(baseTextPaint).apply {
            textSize = textSizePx
        }
        return StaticLayout.Builder.obtain(text, 0, text.length, paintSnapshot, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.03f)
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

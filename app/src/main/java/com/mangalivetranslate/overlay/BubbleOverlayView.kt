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
 * Full-screen non-touchable overlay that renders Google Lens-style manga translation bubbles:
 * - Solid opaque white background (no raw Japanese bleeding through) with clean borderless pill look
 *   in [BubbleStyle.WHITE_MANGA] mode (or crisp smoky fill in [BubbleStyle.DARK_TRANSLUCENT]).
 * - Rotates English text 90° clockwise inside tall vertical speech bubbles so text runs smoothly
 *   along the bubble's long axis instead of cramming horizontally across artwork/faces.
 * - Each [RenderedBubble] holds an immutable [StaticLayout] with its own [TextPaint] snapshot.
 */
class BubbleOverlayView(context: Context) : View(context) {

    private data class RenderedBubble(
        val rect: RectF,
        val layout: StaticLayout,
        val rotated90Clockwise: Boolean,
        val padX: Float,
        val padY: Float,
        val cornerRadius: Float
    )

    private var bubbles: List<TranslatedBubble> = emptyList()
    private var renderedBubbles: List<RenderedBubble> = emptyList()
    private var bubbleStyle: BubbleStyle = BubbleStyle.WHITE_MANGA
    private var rotateVerticalBubbles: Boolean = true
    private var overlaysVisible: Boolean = true
    private var lastLayoutWidth: Int = 0
    private var lastLayoutHeight: Int = 0

    private val density = resources.displayMetrics.density
    private val minTextSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 8f, resources.displayMetrics)
    private val maxTextSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15.5f, resources.displayMetrics)
    private val padAlongShortAxis = 5f * density
    private val padAlongLongAxis = 7f * density
    private val screenMargin = 5f * density
    private val minBubbleGapPx = 3f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.8f * density
    }

    // Subtle elevation halo for borderless white Lens-style pills on dark/halftone backgrounds.
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(38, 0, 0, 0)
    }

    private val baseTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private val clipPath = Path()
    private val shadowRect = RectF()
    private val screenLocation = IntArray(2)

    init {
        isClickable = false
        isFocusable = false
        alpha = 1.0f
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

    fun setRotateVerticalBubbles(enabled: Boolean) {
        if (rotateVerticalBubbles == enabled) return
        rotateVerticalBubbles = enabled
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
            // Very soft drop shadow on white Lens-style pills instead of a heavy dark box border.
            if (bubbleStyle == BubbleStyle.WHITE_MANGA) {
                shadowRect.set(
                    item.rect.left,
                    item.rect.top + 1f * density,
                    item.rect.right,
                    item.rect.bottom + 1.5f * density
                )
                canvas.drawRoundRect(shadowRect, item.cornerRadius, item.cornerRadius, shadowPaint)
            }

            canvas.drawRoundRect(item.rect, item.cornerRadius, item.cornerRadius, fillPaint)
            if (borderPaint.alpha > 0) {
                canvas.drawRoundRect(item.rect, item.cornerRadius, item.cornerRadius, borderPaint)
            }

            // Clip strictly inside the rounded pill so text can never leak outside.
            canvas.save()
            clipPath.reset()
            clipPath.addRoundRect(item.rect, item.cornerRadius, item.cornerRadius, Path.Direction.CW)
            canvas.clipPath(clipPath)

            if (item.rotated90Clockwise) {
                // Rotate 90° clockwise around the bubble center (exact Google Lens manga style).
                // In rotated coordinates: +X goes downward along the bubble height,
                // and +Y goes leftward across the bubble width.
                canvas.translate(item.rect.centerX(), item.rect.centerY())
                canvas.rotate(90f)
                val drawX = -item.layout.width / 2f
                val drawY = -item.layout.height / 2f
                canvas.translate(drawX, drawY)
                item.layout.draw(canvas)
            } else {
                val drawX = item.rect.left + item.padX
                val drawY = item.rect.top + (item.rect.height() - item.layout.height) / 2f
                canvas.translate(drawX, drawY)
                item.layout.draw(canvas)
            }

            canvas.restore()
        }
    }

    private fun applyStylePaints() {
        when (bubbleStyle) {
            BubbleStyle.WHITE_MANGA -> {
                // 100% solid pure white (alpha 255) — completely masks raw Japanese ink underneath.
                fillPaint.color = Color.argb(255, 255, 255, 255)
                // Borderless Google Lens look with soft shadow halo drawn above.
                borderPaint.color = Color.argb(26, 0, 0, 0)
                baseTextPaint.color = Color.rgb(22, 22, 26)
                baseTextPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            }
            BubbleStyle.DARK_TRANSLUCENT -> {
                fillPaint.color = Color.argb(242, 16, 18, 24)
                borderPaint.color = Color.argb(60, 235, 240, 255)
                baseTextPaint.color = Color.rgb(248, 250, 252)
                baseTextPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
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

        val validBubbles = bubbles.filter { it.englishText.trim().isNotEmpty() }
        val baseRects = validBubbles.map { bubble ->
            val shouldRotate = shouldRotateVertical(bubble)
            computeTightBubbleRect(
                src = bubble.sourceBox,
                rotateVertical = shouldRotate,
                offsetX = offsetX,
                offsetY = offsetY,
                maxWidth = viewWidth.toFloat(),
                maxHeight = viewHeight.toFloat()
            )
        }

        val adjustedRects = resolveHorizontalOverlaps(baseRects, viewWidth.toFloat())

        val result = ArrayList<RenderedBubble>(validBubbles.size)
        for (i in validBubbles.indices) {
            val bubble = validBubbles[i]
            val text = bubble.englishText.trim()
            val rect = adjustedRects[i]
            val rotate = shouldRotateVertical(bubble) && rect.height() > rect.width() * 1.25f

            if (rotate) {
                // Inside 90° clockwise rotated space:
                // text flow width maps to rect.height(), wrapped line stack height maps to rect.width().
                val padLong = padAlongLongAxis.coerceAtMost(rect.height() * 0.08f)
                val padShort = padAlongShortAxis.coerceAtMost(rect.width() * 0.12f)
                val flowWidth = (rect.height() - padLong * 2f).toInt().coerceAtLeast(24)
                val maxStackHeight = (rect.width() - padShort * 2f).toInt().coerceAtLeast(16)

                val layout = fitStaticLayout(text, flowWidth, maxStackHeight)
                val cornerRadius = min(rect.width(), rect.height()).coerceAtMost(28f * density) * 0.24f

                result.add(
                    RenderedBubble(
                        rect = rect,
                        layout = layout,
                        rotated90Clockwise = true,
                        padX = padShort,
                        padY = padLong,
                        cornerRadius = cornerRadius.coerceIn(5f * density, 10f * density)
                    )
                )
            } else {
                val padX = padAlongLongAxis.coerceAtMost(rect.width() * 0.10f)
                val padY = padAlongShortAxis.coerceAtMost(rect.height() * 0.12f)
                val innerW = (rect.width() - padX * 2f).toInt().coerceAtLeast(20)
                val innerH = (rect.height() - padY * 2f).toInt().coerceAtLeast(14)

                val layout = fitStaticLayout(text, innerW, innerH)
                val cornerRadius = min(rect.width(), rect.height()).coerceAtMost(28f * density) * 0.24f

                result.add(
                    RenderedBubble(
                        rect = rect,
                        layout = layout,
                        rotated90Clockwise = false,
                        padX = padX,
                        padY = padY,
                        cornerRadius = cornerRadius.coerceIn(5f * density, 10f * density)
                    )
                )
            }
        }
        renderedBubbles = result
    }

    private fun shouldRotateVertical(bubble: TranslatedBubble): Boolean {
        if (!rotateVerticalBubbles) return false
        val w = bubble.sourceBox.width.toFloat()
        val h = bubble.sourceBox.height.toFloat()
        return bubble.isVerticalSource && h > w * 1.40f
    }

    /**
     * Hugs ONLY where Japanese text was actually written with clean tight padding.
     *
     * Because tall vertical bubbles rotate text 90° clockwise, they stay slender and never need
     * to balloon sideways over artwork or characters' faces!
     */
    private fun computeTightBubbleRect(
        src: TextRect,
        rotateVertical: Boolean,
        offsetX: Float,
        offsetY: Float,
        maxWidth: Float,
        maxHeight: Float
    ): RectF {
        val px = if (rotateVertical) padAlongShortAxis else padAlongLongAxis
        val py = if (rotateVertical) padAlongLongAxis else padAlongShortAxis

        var left = src.left - offsetX - px
        var top = src.top - offsetY - py
        var right = src.right - offsetX + px
        var bottom = src.bottom - offsetY + py

        val rawW = (right - left).coerceAtLeast(20f)
        val rawH = (bottom - top).coerceAtLeast(20f)

        // Ensure ultra-thin 1-column vertical text still holds at least 1 readable line of rotated English.
        if (rotateVertical) {
            val minRotatedThickness = 26f * density
            if (rawW < minRotatedThickness) {
                val cx = (left + right) / 2f
                left = cx - minRotatedThickness / 2f
                right = cx + minRotatedThickness / 2f
            }
        } else if (rawH < 24f * density) {
            val cy = (top + bottom) / 2f
            top = cy - 12f * density
            bottom = cy + 12f * density
        }

        // Strict screen-bounds clamping on both axes.
        if (left < screenMargin) {
            right += (screenMargin - left)
            left = screenMargin
        }
        if (right > maxWidth - screenMargin) {
            left -= (right - (maxWidth - screenMargin))
            right = maxWidth - screenMargin
        }
        left = left.coerceIn(screenMargin, (maxWidth - screenMargin - 20f).coerceAtLeast(screenMargin))
        right = right.coerceIn(left + 20f, (maxWidth - screenMargin).coerceAtLeast(left + 20f))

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

                val aIsLeft = a.centerX() <= b.centerX()
                val leftRect = if (aIsLeft) a else b
                val rightRect = if (aIsLeft) b else a

                val mid = (leftRect.right + rightRect.left) / 2f
                val halfGap = minBubbleGapPx / 2f
                val minWidth = 22f * density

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
        val probe = StaticLayout.Builder.obtain(text, 0, text.length, paintSnapshot, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.06f)
            .build()

        // Match Google Lens style: centered for crisp single-line bubbles, clean left-aligned for multi-line.
        if (probe.lineCount <= 1) return probe

        return StaticLayout.Builder.obtain(text, 0, text.length, paintSnapshot, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.06f)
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

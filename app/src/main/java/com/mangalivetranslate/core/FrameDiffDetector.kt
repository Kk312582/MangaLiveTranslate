package com.mangalivetranslate.core

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * Compares screen frames on a masked 36x64 grayscale grid.
 *
 * Regions occupied by drawn translation bubbles and the floating control pill are masked out
 * so overlay updates never trigger false scroll events (no feedback loops).
 */
class FrameDiffDetector {

    data class DiffResult(
        val meanAbsDiff: Float,
        val changedFraction: Float,
        val unmaskedCells: Int,
        val isSignificantChange: Boolean
    )

    private var scratchPixels = IntArray(0)

    fun toGrayscaleGrid(bitmap: Bitmap): FloatArray {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0 || bitmap.isRecycled) {
            return FloatArray(GRID_SIZE)
        }
        val needed = w * h
        if (scratchPixels.size < needed) {
            scratchPixels = IntArray(needed)
        }
        bitmap.getPixels(scratchPixels, 0, w, 0, 0, w, h)
        return toGrayscaleGridFromPixels(scratchPixels, w, h)
    }

    fun toGrayscaleGridFromPixels(pixels: IntArray, width: Int, height: Int): FloatArray {
        val grid = FloatArray(GRID_SIZE)
        if (width <= 0 || height <= 0) return grid

        for (gy in 0 until GRID_HEIGHT) {
            val yStart = (gy * height) / GRID_HEIGHT
            val yEnd = (((gy + 1) * height) / GRID_HEIGHT).coerceAtLeast(yStart + 1).coerceAtMost(height)
            // Sample up to 3 rows per cell for speed while smoothing single-pixel noise.
            val yStep = ((yEnd - yStart) / 3).coerceAtLeast(1)

            for (gx in 0 until GRID_WIDTH) {
                val xStart = (gx * width) / GRID_WIDTH
                val xEnd = (((gx + 1) * width) / GRID_WIDTH).coerceAtLeast(xStart + 1).coerceAtMost(width)
                val xStep = ((xEnd - xStart) / 3).coerceAtLeast(1)

                var sum = 0f
                var count = 0
                var y = yStart
                while (y < yEnd) {
                    val rowOffset = y * width
                    var x = xStart
                    while (x < xEnd) {
                        val color = pixels[rowOffset + x]
                        val r = (color shr 16) and 0xFF
                        val g = (color shr 8) and 0xFF
                        val b = color and 0xFF
                        // Rec. 601 luminance
                        sum += 0.299f * r + 0.587f * g + 0.114f * b
                        count++
                        x += xStep
                    }
                    y += yStep
                }
                grid[gy * GRID_WIDTH + gx] = if (count > 0) sum / count else 0f
            }
        }
        return grid
    }

    /**
     * Marks grid cells that intersect any exclusion rectangle (e.g. bubbles, floating pill).
     * Coordinates must be in the same screen-space dimensions as [frameWidth] x [frameHeight].
     */
    fun buildMask(
        frameWidth: Int,
        frameHeight: Int,
        exclusionRects: List<TextRect>
    ): BooleanArray {
        val mask = BooleanArray(GRID_SIZE)
        if (frameWidth <= 0 || frameHeight <= 0 || exclusionRects.isEmpty()) return mask

        for (rect in exclusionRects) {
            if (rect.width <= 0 || rect.height <= 0) continue
            val gxStart = ((rect.left.toFloat() / frameWidth) * GRID_WIDTH).toInt().coerceIn(0, GRID_WIDTH - 1)
            val gxEnd = ((rect.right.toFloat() / frameWidth) * GRID_WIDTH).toInt().coerceIn(0, GRID_WIDTH - 1)
            val gyStart = ((rect.top.toFloat() / frameHeight) * GRID_HEIGHT).toInt().coerceIn(0, GRID_HEIGHT - 1)
            val gyEnd = ((rect.bottom.toFloat() / frameHeight) * GRID_HEIGHT).toInt().coerceIn(0, GRID_HEIGHT - 1)

            for (gy in gyStart..gyEnd) {
                val row = gy * GRID_WIDTH
                for (gx in gxStart..gxEnd) {
                    mask[row + gx] = true
                }
            }
        }
        return mask
    }

    fun compare(
        previousGrid: FloatArray,
        currentGrid: FloatArray,
        mask: BooleanArray,
        sensitivity: ScrollSensitivity
    ): DiffResult {
        var totalDiff = 0f
        var changedCount = 0
        var unmaskedCount = 0

        for (i in 0 until GRID_SIZE) {
            if (i < mask.size && mask[i]) continue
            val diff = abs(currentGrid[i] - previousGrid[i])
            totalDiff += diff
            if (diff >= CELL_CHANGE_THRESHOLD) {
                changedCount++
            }
            unmaskedCount++
        }

        // If almost the entire screen is masked out, fall back conservatively to no scroll detection.
        if (unmaskedCount < MIN_UNMASKED_CELLS) {
            return DiffResult(
                meanAbsDiff = 0f,
                changedFraction = 0f,
                unmaskedCells = unmaskedCount,
                isSignificantChange = false
            )
        }

        val meanDiff = totalDiff / unmaskedCount
        val changedFraction = changedCount.toFloat() / unmaskedCount
        val isSignificant = meanDiff >= sensitivity.meanDiffThreshold ||
            changedFraction >= sensitivity.changedCellThreshold

        return DiffResult(
            meanAbsDiff = meanDiff,
            changedFraction = changedFraction,
            unmaskedCells = unmaskedCount,
            isSignificantChange = isSignificant
        )
    }

    companion object {
        const val GRID_WIDTH = 36
        const val GRID_HEIGHT = 64
        const val GRID_SIZE = GRID_WIDTH * GRID_HEIGHT
        private const val CELL_CHANGE_THRESHOLD = 14f
        private const val MIN_UNMASKED_CELLS = 120
    }
}

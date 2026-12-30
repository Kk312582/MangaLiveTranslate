package com.mangalivetranslate

import com.mangalivetranslate.core.FrameDiffDetector
import com.mangalivetranslate.core.ScrollSensitivity
import com.mangalivetranslate.core.TextRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameDiffDetectorTest {

    private val detector = FrameDiffDetector()

    @Test
    fun identicalFramesHaveZeroDiff() {
        val width = 72
        val height = 128
        val pixels = IntArray(width * height) { 0xFF202020.toInt() }
        val gridA = detector.toGrayscaleGridFromPixels(pixels, width, height)
        val gridB = detector.toGrayscaleGridFromPixels(pixels, width, height)

        val result = detector.compare(gridA, gridB, BooleanArray(FrameDiffDetector.GRID_SIZE), ScrollSensitivity.MEDIUM)
        assertEquals(0f, result.meanAbsDiff, 0.001f)
        assertEquals(0f, result.changedFraction, 0.001f)
        assertFalse(result.isSignificantChange)
    }

    @Test
    fun maskedRegionChangeIsIgnoredToPreventFeedbackLoop() {
        val width = 72
        val height = 128
        val basePixels = IntArray(width * height) { 0xFF101010.toInt() }
        val overlayPixels = basePixels.copyOf()

        // Simulate drawing a bright white translation bubble in (10,20)-(40,60)
        for (y in 20 until 60) {
            for (x in 10 until 40) {
                overlayPixels[y * width + x] = 0xFFFFFFFF.toInt()
            }
        }

        val baseGrid = detector.toGrayscaleGridFromPixels(basePixels, width, height)
        val overlayGrid = detector.toGrayscaleGridFromPixels(overlayPixels, width, height)

        val unmaskedResult = detector.compare(
            baseGrid,
            overlayGrid,
            BooleanArray(FrameDiffDetector.GRID_SIZE),
            ScrollSensitivity.MEDIUM
        )
        assertTrue(unmaskedResult.isSignificantChange)

        val mask = detector.buildMask(
            frameWidth = width,
            frameHeight = height,
            exclusionRects = listOf(TextRect(10, 20, 40, 60))
        )
        val maskedResult = detector.compare(baseGrid, overlayGrid, mask, ScrollSensitivity.MEDIUM)
        assertFalse(maskedResult.isSignificantChange)
        assertEquals(0f, maskedResult.meanAbsDiff, 0.001f)
    }

    @Test
    fun unmaskedScrollMovementIsDetected() {
        val width = 72
        val height = 128
        val basePixels = IntArray(width * height) { 0xFF101010.toInt() }
        val scrolledPixels = IntArray(width * height) { idx ->
            val y = idx / width
            if (y < 64) 0xFF101010.toInt() else 0xFFE0E0E0.toInt()
        }

        val mask = detector.buildMask(width, height, listOf(TextRect(4, 4, 24, 16)))
        val baseGrid = detector.toGrayscaleGridFromPixels(basePixels, width, height)
        val scrolledGrid = detector.toGrayscaleGridFromPixels(scrolledPixels, width, height)

        val result = detector.compare(baseGrid, scrolledGrid, mask, ScrollSensitivity.MEDIUM)
        assertTrue(result.isSignificantChange)
        assertTrue(result.changedFraction > 0.4f)
    }
}

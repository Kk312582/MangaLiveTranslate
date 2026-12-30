package com.mangalivetranslate

import com.mangalivetranslate.core.MangaTextProcessor
import com.mangalivetranslate.core.OcrBlock
import com.mangalivetranslate.core.OcrLine
import com.mangalivetranslate.core.TextRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaTextProcessorTest {

    @Test
    fun filtersOutNonJapaneseAndNoiseBlocks() {
        val blocks = listOf(
            OcrBlock("12", TextRect(10, 10, 40, 30)),
            OcrBlock("BOOM!", TextRect(50, 10, 140, 40)),
            OcrBlock("…！？", TextRect(150, 10, 200, 40)),
            OcrBlock("こんにちは", TextRect(200, 100, 320, 140))
        )

        val result = MangaTextProcessor.process(blocks)
        assertEquals(1, result.size)
        assertEquals("こんにちは", result[0].japaneseText)
    }

    @Test
    fun sortsVerticalColumnsRightToLeftAndMergesSameBubble() {
        val leftCol = OcrLine("ですか", TextRect(100, 100, 130, 260))
        val rightCol = OcrLine("お元気", TextRect(142, 100, 172, 260))
        val block = OcrBlock(
            text = "お元気ですか",
            box = TextRect(100, 100, 172, 260),
            lines = listOf(leftCol, rightCol)
        )

        val result = MangaTextProcessor.process(listOf(block))
        assertEquals(1, result.size)
        assertTrue(result[0].isVertical)
        assertEquals("お元気ですか", result[0].japaneseText)
    }

    @Test
    fun keepsDistantSpeechBubblesSeparate() {
        val bubbleRight = OcrBlock(
            text = "行くぞ",
            box = TextRect(600, 120, 640, 280),
            lines = listOf(OcrLine("行くぞ", TextRect(600, 120, 640, 280)))
        )
        val bubbleLeft = OcrBlock(
            text = "待って",
            box = TextRect(80, 120, 120, 280),
            lines = listOf(OcrLine("待って", TextRect(80, 120, 120, 280)))
        )

        val result = MangaTextProcessor.process(listOf(bubbleLeft, bubbleRight))
        assertEquals(2, result.size)
        // Manga reading order: right bubble before left bubble on the same vertical band
        assertEquals("行くぞ", result[0].japaneseText)
        assertEquals("待って", result[1].japaneseText)
    }

    @Test
    fun mergesTightHorizontalRowsTopToBottom() {
        val topLine = OcrLine("これはテスト", TextRect(100, 100, 340, 130))
        val bottomLine = OcrLine("の文章です", TextRect(100, 138, 300, 168))
        val block = OcrBlock(
            text = "これはテスト\nの文章です",
            box = TextRect(100, 100, 340, 168),
            lines = listOf(bottomLine, topLine)
        )

        val result = MangaTextProcessor.process(listOf(block))
        assertEquals(1, result.size)
        assertFalse(result[0].isVertical)
        assertEquals("これはテストの文章です", result[0].japaneseText)
    }

    @Test
    fun cleansWhitespaceAndEdgeArtifacts() {
        assertEquals("ありがとう", MangaTextProcessor.cleanText(" | あ り が と う ・ "))
    }
}

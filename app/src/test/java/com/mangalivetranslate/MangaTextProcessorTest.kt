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
            OcrBlock("06:23 P 漢", TextRect(10, 10, 120, 40)),
            OcrBlock("こんにちは", TextRect(200, 100, 320, 140))
        )

        val result = MangaTextProcessor.process(blocks)
        assertEquals(1, result.size)
        assertEquals("こんにちは", result[0].japaneseText)
    }

    @Test
    fun stripsNarrowFuriganaColumnsBesideMainDialogue() {
        val mainColumn = OcrLine("先生を", TextRect(100, 100, 146, 300))       // width 46
        val furiganaColumn = OcrLine("せんせい", TextRect(152, 105, 174, 240))  // width 22 (< 0.62 * 46)
        val block = OcrBlock(
            text = "先生をせんせい",
            box = TextRect(100, 100, 174, 300),
            lines = listOf(furiganaColumn, mainColumn)
        )

        val result = MangaTextProcessor.process(listOf(block))
        assertEquals(1, result.size)
        assertEquals("先生を", result[0].japaneseText)
    }

    @Test
    fun keepsDialogueBubbleSeparateFromLargeSfx() {
        // Normal speech line (width 28) vs much larger scream/SFX below (width 64)
        val speechLine = OcrLine("アイツは", TextRect(100, 100, 128, 220))
        val bigSfx = OcrLine("ああああ", TextRect(90, 245, 154, 420))
        val result = MangaTextProcessor.process(
            listOf(
                OcrBlock(speechLine.text, speechLine.box, listOf(speechLine)),
                OcrBlock(bigSfx.text, bigSfx.box, listOf(bigSfx))
            )
        )

        assertEquals(2, result.size)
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
    fun cleansWhitespaceIsolatedAsciiAndEdgeArtifacts() {
        assertEquals("ありがとう", MangaTextProcessor.cleanText(" | あ り が と う ・ "))
        assertEquals("あのイカ野郎が", MangaTextProcessor.cleanText("あのイカS野郎が^|"))
    }
}

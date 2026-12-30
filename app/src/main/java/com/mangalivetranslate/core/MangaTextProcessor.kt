package com.mangalivetranslate.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin geometry and OCR models so [MangaTextProcessor] can be unit-tested on JVM
 * without Android framework or ML Kit mocks.
 */
data class TextRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f

    fun union(other: TextRect): TextRect = TextRect(
        left = min(left, other.left),
        top = min(top, other.top),
        right = max(right, other.right),
        bottom = max(bottom, other.bottom)
    )

    fun expand(padX: Int, padY: Int): TextRect = TextRect(
        left = left - padX,
        top = top - padY,
        right = right + padX,
        bottom = bottom + padY
    )

    fun horizontalOverlapRatio(other: TextRect): Float {
        val overlap = (min(right, other.right) - max(left, other.left)).coerceAtLeast(0)
        val minWidth = min(width, other.width).coerceAtLeast(1)
        return overlap.toFloat() / minWidth.toFloat()
    }

    fun verticalOverlapRatio(other: TextRect): Float {
        val overlap = (min(bottom, other.bottom) - max(top, other.top)).coerceAtLeast(0)
        val minHeight = min(height, other.height).coerceAtLeast(1)
        return overlap.toFloat() / minHeight.toFloat()
    }

    fun horizontalGap(other: TextRect): Int = when {
        right < other.left -> other.left - right
        other.right < left -> left - other.right
        else -> 0
    }

    fun verticalGap(other: TextRect): Int = when {
        bottom < other.top -> other.top - bottom
        other.bottom < top -> top - other.bottom
        else -> 0
    }
}

data class OcrLine(
    val text: String,
    val box: TextRect
)

data class OcrBlock(
    val text: String,
    val box: TextRect,
    val lines: List<OcrLine> = emptyList()
)

data class MergedBubble(
    val japaneseText: String,
    val box: TextRect,
    val isVertical: Boolean
)

/**
 * Cleans OCR output, filters to Japanese manga dialogue, sorts vertical columns right-to-left,
 * and merges tight adjacent lines inside the same speech bubble.
 */
object MangaTextProcessor {

    // Clean Unicode ranges: Hiragana, Katakana, CJK Unified Ideographs + Extension A, halfwidth Katakana
    private val JAPANESE_CHAR_REGEX =
        Regex("[\\u3040-\\u309F\\u30A0-\\u30FF\\u4E00-\\u9FFF\\u3400-\\u4DBF\\uFF66-\\uFF9F]")

    // Whitespace normalization
    private val WHITESPACE_REGEX = Regex("\\s+")

    // Pure punctuation / digit / symbol noise
    private val NOISE_ONLY_REGEX = Regex("^[\\p{P}\\p{S}\\d\\sー〜…・、。！？「」『』（）()]+$")

    // Remove stray OCR vertical bars or bullet dots that sometimes appear at bubble edges
    private val EDGE_ARTIFACT_REGEX = Regex("^[|｜•・]+|[|｜•・]+$")

    fun containsJapanese(text: String): Boolean = JAPANESE_CHAR_REGEX.containsMatchIn(text)

    fun cleanText(raw: String): String {
        val collapsed = WHITESPACE_REGEX.replace(raw, "").trim()
        return EDGE_ARTIFACT_REGEX.replace(collapsed, "").trim()
    }

    fun isUsefulJapaneseText(text: String): Boolean {
        val cleaned = cleanText(text)
        if (cleaned.isEmpty()) return false
        if (!containsJapanese(cleaned)) return false
        if (NOISE_ONLY_REGEX.matches(cleaned)) return false
        return true
    }

    /**
     * Converts raw OCR blocks into merged, ordered speech bubbles ready for translation.
     */
    fun process(blocks: List<OcrBlock>): List<MergedBubble> {
        // Step 1: Extract useful Japanese lines (falling back to block box if lines are empty).
        val candidateLines = mutableListOf<OcrLine>()
        for (block in blocks) {
            if (block.lines.isNotEmpty()) {
                for (line in block.lines) {
                    val cleaned = cleanText(line.text)
                    if (isUsefulJapaneseText(cleaned) && line.box.width > 0 && line.box.height > 0) {
                        candidateLines.add(OcrLine(cleaned, line.box))
                    }
                }
            } else {
                val cleaned = cleanText(block.text)
                if (isUsefulJapaneseText(cleaned) && block.box.width > 0 && block.box.height > 0) {
                    candidateLines.add(OcrLine(cleaned, block.box))
                }
            }
        }

        if (candidateLines.isEmpty()) return emptyList()

        // Step 2: Merge tight adjacent lines inside the same speech bubble via connected components.
        val groups = clusterIntoBubbles(candidateLines)

        // Step 3: Sort lines inside each bubble (vertical RTL columns, horizontal LTR rows).
        val bubbles = groups.mapNotNull { group ->
            if (group.isEmpty()) return@mapNotNull null
            val vertical = isVerticalGroup(group)
            val orderedLines = if (vertical) {
                sortVerticalRightToLeft(group)
            } else {
                sortHorizontalTopToBottom(group)
            }
            val unionBox = group.map { it.box }.reduce { acc, rect -> acc.union(rect) }
            val mergedText = cleanText(orderedLines.joinToString("") { it.text })
            if (!isUsefulJapaneseText(mergedText)) return@mapNotNull null
            MergedBubble(
                japaneseText = mergedText,
                box = unionBox,
                isVertical = vertical
            )
        }

        // Step 4: Sort bubbles in manga reading order (top-to-bottom bands, right-to-left).
        return sortBubblesReadingOrder(bubbles)
    }

    internal fun isVerticalLine(line: OcrLine): Boolean {
        val w = line.box.width.toFloat()
        val h = line.box.height.toFloat()
        if (w <= 0f) return true
        // Single character boxes are roughly square; multi-char vertical columns are taller than wide.
        return h > w * 1.15f
    }

    private fun isVerticalGroup(lines: List<OcrLine>): Boolean {
        val verticalCount = lines.count { isVerticalLine(it) }
        return when {
            verticalCount > lines.size - verticalCount -> true
            verticalCount == lines.size - verticalCount -> {
                val union = lines.map { it.box }.reduce { acc, rect -> acc.union(rect) }
                union.height >= union.width
            }
            else -> false
        }
    }

    /**
     * Sorts vertical manga columns right-to-left; lines within the same column sort top-to-bottom.
     */
    internal fun sortVerticalRightToLeft(lines: List<OcrLine>): List<OcrLine> {
        if (lines.size <= 1) return lines
        val avgWidth = lines.map { it.box.width }.average().toFloat().coerceAtLeast(1f)
        val columnTolerance = avgWidth * 0.65f

        val columns = mutableListOf<MutableList<OcrLine>>()
        for (line in lines.sortedByDescending { it.box.centerX }) {
            val matchingColumn = columns.firstOrNull { col ->
                val colCenterX = col.map { it.box.centerX }.average().toFloat()
                abs(colCenterX - line.box.centerX) <= columnTolerance
            }
            if (matchingColumn != null) {
                matchingColumn.add(line)
            } else {
                columns.add(mutableListOf(line))
            }
        }

        return columns
            .sortedByDescending { col -> col.map { it.box.centerX }.average() }
            .flatMap { col -> col.sortedBy { it.box.top } }
    }

    internal fun sortHorizontalTopToBottom(lines: List<OcrLine>): List<OcrLine> {
        if (lines.size <= 1) return lines
        val avgHeight = lines.map { it.box.height }.average().toFloat().coerceAtLeast(1f)
        val rowTolerance = avgHeight * 0.6f

        val rows = mutableListOf<MutableList<OcrLine>>()
        for (line in lines.sortedBy { it.box.centerY }) {
            val matchingRow = rows.firstOrNull { row ->
                val rowCenterY = row.map { it.box.centerY }.average().toFloat()
                abs(rowCenterY - line.box.centerY) <= rowTolerance
            }
            if (matchingRow != null) {
                matchingRow.add(line)
            } else {
                rows.add(mutableListOf(line))
            }
        }

        return rows
            .sortedBy { row -> row.map { it.box.centerY }.average() }
            .flatMap { row -> row.sortedBy { it.box.left } }
    }

    private fun clusterIntoBubbles(lines: List<OcrLine>): List<List<OcrLine>> {
        val n = lines.size
        val parent = IntArray(n) { it }

        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var curr = x
            while (parent[curr] != r) {
                val next = parent[curr]
                parent[curr] = r
                curr = next
            }
            return r
        }

        fun unite(a: Int, b: Int) {
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[rb] = ra
        }

        for (i in 0 until n) {
            for (j in i + 1 until n) {
                if (shouldMergeLines(lines[i], lines[j])) {
                    unite(i, j)
                }
            }
        }

        val groups = linkedMapOf<Int, MutableList<OcrLine>>()
        for (i in 0 until n) {
            val root = find(i)
            groups.getOrPut(root) { mutableListOf() }.add(lines[i])
        }
        return groups.values.toList()
    }

    private fun shouldMergeLines(a: OcrLine, b: OcrLine): Boolean {
        val aVertical = isVerticalLine(a)
        val bVertical = isVerticalLine(b)

        val charThicknessA = min(a.box.width, a.box.height).coerceAtLeast(1)
        val charThicknessB = min(b.box.width, b.box.height).coerceAtLeast(1)
        val refSize = max(charThicknessA, charThicknessB).toFloat()

        // Guard against merging vastly different font sizes (e.g., SFX beside dialogue).
        val ratio = max(charThicknessA, charThicknessB).toFloat() /
            min(charThicknessA, charThicknessB).coerceAtLeast(1).toFloat()
        if (ratio > 2.2f) return false

        val hGap = a.box.horizontalGap(b.box).toFloat()
        val vGap = a.box.verticalGap(b.box).toFloat()

        // Case 1: Two vertical columns side by side inside the same bubble.
        if (aVertical && bVertical) {
            val vOverlap = a.box.verticalOverlapRatio(b.box)
            val closeColumns = vOverlap >= 0.25f && hGap <= refSize * 1.45f
            val splitColumnContinuation = a.box.horizontalOverlapRatio(b.box) >= 0.45f && vGap <= refSize * 1.1f
            return closeColumns || splitColumnContinuation
        }

        // Case 2: Two horizontal lines stacked tightly inside the same bubble.
        if (!aVertical && !bVertical) {
            val hOverlap = a.box.horizontalOverlapRatio(b.box)
            val closeRows = hOverlap >= 0.25f && vGap <= refSize * 1.35f
            val splitRowContinuation = a.box.verticalOverlapRatio(b.box) >= 0.45f && hGap <= refSize * 1.0f
            return closeRows || splitRowContinuation
        }

        // Case 3: Mixed (e.g., single-character square column next to a tall column inside one bubble).
        val overlapsBoth = a.box.verticalOverlapRatio(b.box) >= 0.35f && hGap <= refSize * 1.15f
        val stackedTightly = a.box.horizontalOverlapRatio(b.box) >= 0.45f && vGap <= refSize * 0.9f
        return overlapsBoth || stackedTightly
    }

    private fun sortBubblesReadingOrder(bubbles: List<MergedBubble>): List<MergedBubble> {
        if (bubbles.size <= 1) return bubbles
        val avgHeight = bubbles.map { it.box.height }.average().toFloat().coerceAtLeast(1f)
        val bandTolerance = avgHeight * 0.5f

        val bands = mutableListOf<MutableList<MergedBubble>>()
        for (bubble in bubbles.sortedBy { it.box.top }) {
            val matchingBand = bands.firstOrNull { band ->
                val bandTop = band.map { it.box.centerY }.average().toFloat()
                abs(bandTop - bubble.box.centerY) <= bandTolerance
            }
            if (matchingBand != null) {
                matchingBand.add(bubble)
            } else {
                bands.add(mutableListOf(bubble))
            }
        }

        return bands
            .sortedBy { band -> band.map { it.box.centerY }.average() }
            .flatMap { band -> band.sortedByDescending { it.box.centerX } }
    }
}

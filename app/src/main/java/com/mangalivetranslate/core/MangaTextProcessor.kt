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
    val area: Int get() = width * height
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

    fun offset(dx: Int, dy: Int): TextRect = TextRect(
        left = left + dx,
        top = top + dy,
        right = right + dx,
        bottom = bottom + dy
    )

    fun intersectionArea(other: TextRect): Int {
        val ix = (min(right, other.right) - max(left, other.left)).coerceAtLeast(0)
        val iy = (min(bottom, other.bottom) - max(top, other.top)).coerceAtLeast(0)
        return ix * iy
    }

    fun iou(other: TextRect): Float {
        val inter = intersectionArea(other).toFloat()
        if (inter <= 0f) return 0f
        val union = (area + other.area - inter).coerceAtLeast(1f)
        return inter / union
    }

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
 * Cleans OCR output, filters to Japanese manga dialogue, deduplicates overlapping OCR hits,
 * strips tiny furigana (ruby) columns, removes stray ASCII/bullet noise, sorts vertical columns
 * right-to-left, and merges tight adjacent lines inside the same speech bubble without fusing
 * separate bubbles, SFX, or vertical bios with horizontal paragraphs.
 */
object MangaTextProcessor {

    private val JAPANESE_CHAR_REGEX =
        Regex("[\\u3040-\\u309F\\u30A0-\\u30FF\\u4E00-\\u9FFF\\u3400-\\u4DBF\\uFF66-\\uFF9F]")

    private val ASCII_LETTER_REGEX = Regex("[A-Za-z]")
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val NOISE_ONLY_REGEX = Regex("^[\\p{P}\\p{S}\\d\\sー〜…・、。！？「」『』（）()]+$")
    private val EDGE_ARTIFACT_REGEX = Regex("^[|｜•・^_~`●▶▸◆■□○]+|[|｜•・^_~`●▶▸◆■□○]+$")
    private val STRAY_SYMBOL_REGEX = Regex("[|｜^`●▶▸◆■□○]+")

    private val ISOLATED_LATIN_IN_JA_REGEX =
        Regex("(?<=[\\u3040-\\u309F\\u30A0-\\u30FF\\u4E00-\\u9FFF\\u3400-\\u4DBF、。！？…・ー])[A-Za-z]{1,2}(?=[\\u3040-\\u309F\\u30A0-\\u30FF\\u4E00-\\u9FFF\\u3400-\\u4DBF、。！？…・ー]|$)|^[A-Za-z]{1,2}(?=[\\u3040-\\u309F\\u30A0-\\u30FF\\u4E00-\\u9FFF\\u3400-\\u4DBF])")

    fun containsJapanese(text: String): Boolean = JAPANESE_CHAR_REGEX.containsMatchIn(text)

    fun countJapaneseChars(text: String): Int = JAPANESE_CHAR_REGEX.findAll(text).count()

    fun cleanText(raw: String): String {
        val noSpace = WHITESPACE_REGEX.replace(raw, "").trim()
        val noStraySymbols = STRAY_SYMBOL_REGEX.replace(noSpace, "")
        val noEdge = EDGE_ARTIFACT_REGEX.replace(noStraySymbols, "").trim()
        return ISOLATED_LATIN_IN_JA_REGEX.replace(noEdge, "").trim()
    }

    fun isUsefulJapaneseText(text: String): Boolean {
        val cleaned = cleanText(text)
        if (cleaned.isEmpty()) return false
        if (NOISE_ONLY_REGEX.matches(cleaned)) return false

        val jaCount = countJapaneseChars(cleaned)
        if (jaCount == 0) return false

        val asciiLetters = ASCII_LETTER_REGEX.findAll(cleaned).count()
        val totalAlpha = jaCount + asciiLetters
        if (asciiLetters > 0 && jaCount.toFloat() / totalAlpha.toFloat() < 0.50f) {
            return false
        }

        if (jaCount == 1 && cleaned.length >= 3) {
            return false
        }
        return true
    }

    fun process(blocks: List<OcrBlock>): List<MergedBubble> {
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

        // Step 2: Deduplicate overlapping OCR boxes (prevents repeated text like 美術美術美術部).
        val deduped = deduplicateOverlappingLines(candidateLines)

        // Step 3: Strip tiny vertical furigana (ruby) columns right beside main dialogue columns.
        val withoutFurigana = filterFuriganaLines(deduped)
        if (withoutFurigana.isEmpty()) return emptyList()

        // Step 4: Merge tight adjacent lines inside the same speech bubble.
        val groups = clusterIntoBubbles(withoutFurigana)

        // Step 5: Sort lines inside each bubble (vertical RTL columns, horizontal LTR rows).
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

        return sortBubblesReadingOrder(bubbles)
    }

    /**
     * Drops duplicate/heavily-overlapping OCR line detections while preferring the longer,
     * higher-information Japanese line.
     */
    internal fun deduplicateOverlappingLines(lines: List<OcrLine>): List<OcrLine> {
        if (lines.size <= 1) return lines
        val sorted = lines.sortedWith(
            compareByDescending<OcrLine> { countJapaneseChars(it.text) }
                .thenByDescending { it.box.area }
        )
        val kept = mutableListOf<OcrLine>()
        for (candidate in sorted) {
            val isDup = kept.any { existing ->
                val iou = candidate.box.iou(existing.box)
                val inter = candidate.box.intersectionArea(existing.box).toFloat()
                val containedRatio = inter / candidate.box.area.coerceAtLeast(1).toFloat()
                iou >= 0.55f || containedRatio >= 0.78f
            }
            if (!isDup) {
                kept.add(candidate)
            }
        }
        return kept
    }

    internal fun filterFuriganaLines(lines: List<OcrLine>): List<OcrLine> {
        if (lines.size <= 1) return lines

        return lines.filterIndexed { i, candidate ->
            if (!isVerticalLine(candidate)) return@filterIndexed true

            val isFurigana = lines.indices.any { j ->
                if (i == j) return@any false
                val neighbor = lines[j]
                if (!isVerticalLine(neighbor)) return@any false

                val significantlyNarrower = candidate.box.width < neighbor.box.width * 0.62f
                val overlapsVertically = candidate.box.verticalOverlapRatio(neighbor.box) >= 0.25f
                val closeHorizontally = candidate.box.horizontalGap(neighbor.box) <= neighbor.box.width * 0.9f
                significantlyNarrower && overlapsVertically && closeHorizontally
            }
            !isFurigana
        }
    }

    internal fun isVerticalLine(line: OcrLine): Boolean {
        val w = line.box.width.toFloat()
        val h = line.box.height.toFloat()
        if (w <= 0f) return true
        return h > w * 1.15f
    }

    internal fun isHorizontalLine(line: OcrLine): Boolean {
        val w = line.box.width.toFloat()
        val h = line.box.height.toFloat()
        if (h <= 0f) return true
        return w > h * 1.15f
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
        val aHorizontal = isHorizontalLine(a)
        val bHorizontal = isHorizontalLine(b)

        // Never merge a clearly vertical column with a clearly horizontal paragraph (e.g. bios above synopsis).
        if ((aVertical && bHorizontal) || (aHorizontal && bVertical)) {
            return false
        }

        val charThicknessA = min(a.box.width, a.box.height).coerceAtLeast(1)
        val charThicknessB = min(b.box.width, b.box.height).coerceAtLeast(1)
        val refSize = max(charThicknessA, charThicknessB).toFloat()

        val ratio = max(charThicknessA, charThicknessB).toFloat() /
            min(charThicknessA, charThicknessB).coerceAtLeast(1).toFloat()
        if (ratio > 1.55f) return false

        val hGap = a.box.horizontalGap(b.box).toFloat()
        val vGap = a.box.verticalGap(b.box).toFloat()

        // Case 1: Two vertical columns side by side inside the same bubble.
        if (aVertical && bVertical) {
            val vOverlap = a.box.verticalOverlapRatio(b.box)
            val closeColumns = vOverlap >= 0.30f && hGap <= refSize * 1.15f
            val splitColumnContinuation = a.box.horizontalOverlapRatio(b.box) >= 0.50f && vGap <= refSize * 0.60f
            return closeColumns || splitColumnContinuation
        }

        // Case 2: Two horizontal lines stacked tightly inside the same paragraph/bubble.
        if (aHorizontal && bHorizontal) {
            val hOverlap = a.box.horizontalOverlapRatio(b.box)
            val closeRows = hOverlap >= 0.30f && vGap <= refSize * 1.05f
            val splitRowContinuation = a.box.verticalOverlapRatio(b.box) >= 0.50f && hGap <= refSize * 0.70f
            return closeRows || splitRowContinuation
        }

        // Case 3: One line is roughly square (single-char vertical/horizontal continuation).
        val shortA = a.text.length <= 2
        val shortB = b.text.length <= 2
        if (!shortA && !shortB) return false

        val overlapsVert = a.box.verticalOverlapRatio(b.box) >= 0.45f && hGap <= refSize * 0.85f
        val stackedTight = a.box.horizontalOverlapRatio(b.box) >= 0.55f && vGap <= refSize * 0.55f
        return overlapsVert || stackedTight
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

package com.mangalivetranslate.core

import android.graphics.Bitmap
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.Closeable
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Bundled offline Japanese OCR engine (com.google.mlkit:text-recognition-japanese:16.0.1).
 * Works completely offline with no runtime model download.
 */
class JapaneseOcrEngine : Closeable {

    private val recognizer: TextRecognizer =
        TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())

    /**
     * Recognizes and merges Japanese manga speech bubbles while ignoring the status bar
     * ([excludeTopPx]) and navigation bar ([excludeBottomPx]) so clocks/icons never produce
     * bogus overlays.
     */
    suspend fun recognizeBubbles(
        bitmap: Bitmap,
        excludeTopPx: Int = 0,
        excludeBottomPx: Int = 0
    ): List<MergedBubble> = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled) return@withContext emptyList()

        val safeTop = excludeTopPx.coerceIn(0, (bitmap.height / 4).coerceAtLeast(0))
        val safeBottom = excludeBottomPx.coerceIn(0, (bitmap.height / 4).coerceAtLeast(0))
        val cropHeight = (bitmap.height - safeTop - safeBottom).coerceAtLeast(0)

        var cropped: Bitmap? = null
        try {
            val targetBitmap = if (cropHeight >= 100 && (safeTop > 0 || safeBottom > 0)) {
                cropped = Bitmap.createBitmap(bitmap, 0, safeTop, bitmap.width, cropHeight)
                cropped
            } else {
                bitmap
            }
            val offsetY = if (cropped != null) safeTop else 0

            val image = InputImage.fromBitmap(targetBitmap, 0)
            val result = recognizer.process(image).awaitResult()
            val blocks = result.toOcrBlocks(offsetY)
            MangaTextProcessor.process(blocks)
        } finally {
            if (cropped != null && !cropped.isRecycled) {
                cropped.recycle()
            }
        }
    }

    private fun Text.toOcrBlocks(offsetY: Int): List<OcrBlock> = textBlocks.mapNotNull { block ->
        val box = block.boundingBox ?: return@mapNotNull null
        val ocrLines = block.lines.mapNotNull { line ->
            val lineBox = line.boundingBox ?: return@mapNotNull null
            OcrLine(
                text = line.text,
                box = TextRect(lineBox.left, lineBox.top + offsetY, lineBox.right, lineBox.bottom + offsetY)
            )
        }
        OcrBlock(
            text = block.text,
            box = TextRect(box.left, box.top + offsetY, box.right, box.bottom + offsetY),
            lines = ocrLines
        )
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value ->
            if (cont.isActive) cont.resume(value)
        }
        addOnFailureListener { error ->
            if (cont.isActive) cont.resumeWithException(error)
        }
        addOnCanceledListener {
            if (cont.isActive) cont.cancel()
        }
    }

    override fun close() {
        recognizer.close()
    }
}

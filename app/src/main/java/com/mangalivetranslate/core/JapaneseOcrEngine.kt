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

    suspend fun recognizeBubbles(bitmap: Bitmap): List<MergedBubble> = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled) return@withContext emptyList()
        val image = InputImage.fromBitmap(bitmap, 0)
        val result = recognizer.process(image).awaitResult()
        val blocks = result.toOcrBlocks()
        MangaTextProcessor.process(blocks)
    }

    private fun Text.toOcrBlocks(): List<OcrBlock> = textBlocks.mapNotNull { block ->
        val box = block.boundingBox ?: return@mapNotNull null
        val ocrLines = block.lines.mapNotNull { line ->
            val lineBox = line.boundingBox ?: return@mapNotNull null
            OcrLine(
                text = line.text,
                box = TextRect(lineBox.left, lineBox.top, lineBox.right, lineBox.bottom)
            )
        }
        OcrBlock(
            text = block.text,
            box = TextRect(box.left, box.top, box.right, box.bottom),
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

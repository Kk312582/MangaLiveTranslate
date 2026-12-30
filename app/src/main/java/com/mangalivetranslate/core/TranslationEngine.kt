package com.mangalivetranslate.core

import java.io.Closeable

/**
 * Abstraction for offline Japanese -> English translation.
 *
 * Swap [MlKitTranslationEngine] with a Play-Services-free backend (such as an ONNX Runtime
 * Opus-MT model) by implementing this interface without changing the service or UI.
 */
interface TranslationEngine : Closeable {

    val engineName: String

    data class DownloadProgress(
        val message: String,
        val percent: Int? = null,
        val isPausedOrWaiting: Boolean = false
    )

    sealed interface ModelStatus {
        data object Ready : ModelStatus
        data object NotDownloaded : ModelStatus
        data class Error(val message: String) : ModelStatus
    }

    suspend fun getModelStatus(): ModelStatus

    /**
     * Downloads or prepares the offline translation model if not already present.
     * After this completes once (~30 MB for ML Kit ja->en), translation runs 100% offline.
     */
    suspend fun ensureModelDownloaded(
        allowCellular: Boolean,
        onProgress: (DownloadProgress) -> Unit = {}
    ): Result<Unit>

    /**
     * Clears any stuck/partial download queue and deletes local model files so the user can
     * restart cleanly.
     */
    suspend fun resetModel(): Result<Unit> = Result.success(Unit)

    /**
     * Translates a single Japanese text snippet to English using the local offline model.
     */
    suspend fun translate(text: String): Result<String>

    /**
     * Translates a batch of Japanese snippets sequentially/cooperatively, returning English
     * strings aligned with the input list. On per-item failure, returns the fallback string
     * or empty string so partial page translations still render cleanly.
     */
    suspend fun translateBatch(texts: List<String>): List<String> {
        return texts.map { source ->
            translate(source).getOrElse { "" }
        }
    }

    fun clearCache()
}

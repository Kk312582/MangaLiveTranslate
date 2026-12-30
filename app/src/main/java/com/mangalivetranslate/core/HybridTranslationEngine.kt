package com.mangalivetranslate.core

import android.content.Context

/**
 * Facade implementing [TranslationEngine] that switches live between:
 *  - [TranslationMode.OFFLINE_MLKIT] (local ~30 MB pack, zero internet)
 *  - [TranslationMode.ONLINE_GOOGLE_CLOUD] (official Cloud Translation API v2)
 *  - [TranslationMode.ONLINE_GEMINI] (official Gemini API, best for manga slang/SFX)
 *
 * When an online mode is active and fails (no signal, quota, timeout, missing key),
 * it automatically falls back to the offline ML Kit engine if [AppPreferences.fallbackToOffline]
 * is enabled.
 */
class HybridTranslationEngine(
    context: Context,
    private val prefs: AppPreferences,
    private val glossaryStore: OfflineGlossaryStore
) : TranslationEngine {

    val mlKitEngine = MlKitTranslationEngine(
        context = context.applicationContext,
        glossaryStore = glossaryStore
    )

    val cloudEngine = GoogleCloudTranslationEngine(
        apiKeyProvider = { prefs.googleCloudApiKey },
        glossaryStore = glossaryStore
    )

    val geminiEngine = GeminiTranslationEngine(
        apiKeyProvider = { prefs.geminiApiKey },
        modelProvider = { prefs.geminiModel },
        glossaryStore = glossaryStore
    )

    override val engineName: String
        get() = when (prefs.translationMode) {
            TranslationMode.OFFLINE_MLKIT -> mlKitEngine.engineName
            TranslationMode.ONLINE_GOOGLE_CLOUD -> cloudEngine.engineName
            TranslationMode.ONLINE_GEMINI -> geminiEngine.engineName
        }

    override suspend fun getModelStatus(): TranslationEngine.ModelStatus {
        return mlKitEngine.getModelStatus()
    }

    override suspend fun ensureModelDownloaded(
        allowCellular: Boolean,
        onProgress: (TranslationEngine.DownloadProgress) -> Unit
    ): Result<Unit> {
        return mlKitEngine.ensureModelDownloaded(allowCellular, onProgress)
    }

    override suspend fun resetModel(): Result<Unit> = mlKitEngine.resetModel()

    override suspend fun translate(text: String): Result<String> {
        return when (prefs.translationMode) {
            TranslationMode.OFFLINE_MLKIT -> mlKitEngine.translate(text)
            TranslationMode.ONLINE_GOOGLE_CLOUD -> {
                val res = cloudEngine.translate(text)
                if (res.isSuccess || !prefs.fallbackToOffline) res
                else mlKitEngine.translate(text)
            }
            TranslationMode.ONLINE_GEMINI -> {
                val res = geminiEngine.translate(text)
                if (res.isSuccess || !prefs.fallbackToOffline) res
                else mlKitEngine.translate(text)
            }
        }
    }

    override suspend fun translateBatch(texts: List<String>): List<String> {
        if (texts.isEmpty()) return emptyList()
        return when (prefs.translationMode) {
            TranslationMode.OFFLINE_MLKIT -> mlKitEngine.translateBatch(texts)
            TranslationMode.ONLINE_GOOGLE_CLOUD -> {
                val online = cloudEngine.translateBatchStrict(texts)
                online.getOrElse {
                    if (prefs.fallbackToOffline) mlKitEngine.translateBatch(texts)
                    else List(texts.size) { "" }
                }
            }
            TranslationMode.ONLINE_GEMINI -> {
                val online = geminiEngine.translateBatchStrict(texts)
                online.getOrElse {
                    if (prefs.fallbackToOffline) mlKitEngine.translateBatch(texts)
                    else List(texts.size) { "" }
                }
            }
        }
    }

    fun combinedCacheSnapshot(): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        merged.putAll(mlKitEngine.cacheSnapshot())
        merged.putAll(cloudEngine.cacheSnapshot())
        merged.putAll(geminiEngine.cacheSnapshot())
        return merged
    }

    override fun clearCache() {
        mlKitEngine.clearCache()
        cloudEngine.clearCache()
        geminiEngine.clearCache()
    }

    override fun close() {
        mlKitEngine.close()
        cloudEngine.close()
        geminiEngine.close()
    }
}

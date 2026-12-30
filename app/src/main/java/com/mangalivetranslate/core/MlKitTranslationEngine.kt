package com.mangalivetranslate.core

import android.util.LruCache
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Offline Google ML Kit On-Device Translation engine (Japanese -> English, 17.0.3).
 *
 * Uses the same local offline models as Google Translate offline mode (~30 MB one-time download,
 * then 100% offline with zero network calls during reading) backed by a 300-entry [LruCache].
 */
class MlKitTranslationEngine(
    private val cacheSize: Int = DEFAULT_CACHE_SIZE
) : TranslationEngine {

    override val engineName: String = "ML Kit On-Device (ja→en)"

    private val modelManager: RemoteModelManager = RemoteModelManager.getInstance()
    private val jaModel: TranslateRemoteModel =
        TranslateRemoteModel.Builder(TranslateLanguage.JAPANESE).build()
    private val enModel: TranslateRemoteModel =
        TranslateRemoteModel.Builder(TranslateLanguage.ENGLISH).build()

    private val options: TranslatorOptions = TranslatorOptions.Builder()
        .setSourceLanguage(TranslateLanguage.JAPANESE)
        .setTargetLanguage(TranslateLanguage.ENGLISH)
        .build()

    private val translator: Translator = Translation.getClient(options)

    private val cacheLock = Any()
    private val cache = LruCache<String, String>(cacheSize)
    private val translateMutex = Mutex()

    @Volatile
    private var modelVerifiedReady: Boolean = false

    override suspend fun getModelStatus(): TranslationEngine.ModelStatus = withContext(Dispatchers.IO) {
        try {
            val jaReady = modelManager.isModelDownloaded(jaModel).awaitResult()
            val enReady = modelManager.isModelDownloaded(enModel).awaitResult()
            if (jaReady && enReady) {
                modelVerifiedReady = true
                TranslationEngine.ModelStatus.Ready
            } else {
                modelVerifiedReady = false
                TranslationEngine.ModelStatus.NotDownloaded
            }
        } catch (e: Exception) {
            TranslationEngine.ModelStatus.Error(
                e.localizedMessage ?: "Unable to check offline translation pack"
            )
        }
    }

    override suspend fun ensureModelDownloaded(allowCellular: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val conditionsBuilder = DownloadConditions.Builder()
                if (!allowCellular) {
                    conditionsBuilder.requireWifi()
                }
                translator.downloadModelIfNeeded(conditionsBuilder.build()).awaitResult()
                modelVerifiedReady = true
            }
        }

    override suspend fun translate(text: String): Result<String> {
        val key = text.trim()
        if (key.isEmpty()) return Result.success("")

        synchronized(cacheLock) {
            cache.get(key)?.let { cached -> return Result.success(cached) }
        }

        return withContext(Dispatchers.IO) {
            runCatching {
                translateMutex.withLock {
                    synchronized(cacheLock) {
                        cache.get(key)?.let { cached -> return@withLock cached }
                    }
                    if (!modelVerifiedReady) {
                        val jaReady = modelManager.isModelDownloaded(jaModel).awaitResult()
                        val enReady = modelManager.isModelDownloaded(enModel).awaitResult()
                        if (!jaReady || !enReady) {
                            throw IllegalStateException(
                                "Offline Japanese→English model not downloaded yet."
                            )
                        }
                        modelVerifiedReady = true
                    }
                    val translated = translator.translate(key).awaitResult().trim()
                    if (translated.isNotEmpty()) {
                        synchronized(cacheLock) {
                            cache.put(key, translated)
                        }
                    }
                    translated
                }
            }
        }
    }

    override fun clearCache() {
        synchronized(cacheLock) {
            cache.evictAll()
        }
    }

    override fun close() {
        clearCache()
        translator.close()
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { exception ->
            if (cont.isActive) cont.resumeWithException(exception)
        }
        addOnCanceledListener {
            if (cont.isActive) cont.cancel()
        }
    }

    companion object {
        const val DEFAULT_CACHE_SIZE = 300
    }
}

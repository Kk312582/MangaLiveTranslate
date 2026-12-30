package com.mangalivetranslate.core

import android.content.Context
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Offline Google ML Kit On-Device Translation engine (Japanese -> English, 17.0.3).
 *
 * Uses the same local offline models as Google Translate offline mode (~30 MB one-time download,
 * then 100% offline with zero network calls during reading), backed by:
 *  - Optional imported [OfflineGlossaryStore] overrides (custom names/dialogue/SFX)
 *  - 300-entry [LruCache]
 *  - Live [DownloadManager] progress polling & stuck-queue reset via [ModelDownloadDiagnostics]
 */
class MlKitTranslationEngine(
    private val context: Context? = null,
    private val glossaryStore: OfflineGlossaryStore? = null,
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

    override suspend fun ensureModelDownloaded(
        allowCellular: Boolean,
        onProgress: (TranslationEngine.DownloadProgress) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            // Fast precondition checks so we never hang silently when Wi-Fi or Play Services are missing.
            context?.let { ctx ->
                val check = ModelDownloadDiagnostics.inspectSystem(ctx)
                val blocking = check.blockingIssue(allowCellular)
                if (blocking != null) {
                    throw IllegalStateException(blocking)
                }
            }

            // Already downloaded?
            val alreadyJa = modelManager.isModelDownloaded(jaModel).awaitResult()
            val alreadyEn = modelManager.isModelDownloaded(enModel).awaitResult()
            if (alreadyJa && alreadyEn) {
                modelVerifiedReady = true
                return@runCatching
            }

            onProgress(
                TranslationEngine.DownloadProgress(
                    message = "Starting download (~30 MB)…",
                    percent = null
                )
            )

            // If an earlier Wi-Fi-only request is stuck paused in DownloadManager, clear it before retrying.
            context?.let { ctx ->
                val existing = ModelDownloadDiagnostics.queryAppDownloads(ctx)
                val hasStuck = existing.any { it.isFailed || it.isPausedOrWaiting }
                if (hasStuck && allowCellular) {
                    ModelDownloadDiagnostics.clearAppDownloads(ctx)
                    delay(300)
                }
            }

            val conditionsBuilder = DownloadConditions.Builder()
            if (!allowCellular) {
                conditionsBuilder.requireWifi()
            }
            val conditions = conditionsBuilder.build()

            var lastBytes = -1L
            var lastBytesChangeMs = System.currentTimeMillis()
            var lastStatusMessage = "Connecting to Google model server…"

            val progressJob = context?.let { ctx ->
                launch {
                    while (true) {
                        delay(POLL_INTERVAL_MS)
                        val rows = ModelDownloadDiagnostics.queryAppDownloads(ctx)
                        val active = rows.firstOrNull { row ->
                            row.uri.contains("ja", ignoreCase = true) ||
                                row.uri.contains("translate", ignoreCase = true) ||
                                row.uri.endsWith(".zip", ignoreCase = true)
                        } ?: rows.firstOrNull()

                        if (active != null) {
                            lastStatusMessage = active.statusText
                            if (active.bytesDownloaded > lastBytes) {
                                lastBytes = active.bytesDownloaded
                                lastBytesChangeMs = System.currentTimeMillis()
                            }
                            onProgress(
                                TranslationEngine.DownloadProgress(
                                    message = active.statusText,
                                    percent = active.progressPercent,
                                    isPausedOrWaiting = active.isPausedOrWaiting
                                )
                            )
                        }
                    }
                }
            }

            try {
                // Use RemoteModelManager.download(jaModel) explicitly first when needed, plus translator helper.
                val completed = withTimeoutOrNull(DOWNLOAD_TIMEOUT_MS) {
                    if (!alreadyJa) {
                        modelManager.download(jaModel, conditions).awaitResult()
                    }
                    if (!alreadyEn) {
                        translator.downloadModelIfNeeded(conditions).awaitResult()
                    }
                    true
                }

                if (completed != true) {
                    val stalledSec = (System.currentTimeMillis() - lastBytesChangeMs) / 1000L
                    throw IllegalStateException(
                        "Download stalled ($lastStatusMessage, no new bytes for ${stalledSec}s). " +
                            "Tap Reset to clear the queue, or try Wi-Fi."
                    )
                }

                modelVerifiedReady = true
            } finally {
                progressJob?.cancel()
            }
        }
    }

    override suspend fun resetModel(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            context?.let { ctx ->
                ModelDownloadDiagnostics.clearAppDownloads(ctx)
            }
            try {
                modelManager.deleteDownloadedModel(jaModel).awaitResult()
            } catch (_: Exception) {
                // Model may not exist locally yet.
            }
            modelVerifiedReady = false
            clearCache()
        }
    }

    override suspend fun translate(text: String): Result<String> {
        val key = text.trim()
        if (key.isEmpty()) return Result.success("")

        // 1. Check imported offline glossary / custom translations first (works even without ML Kit pack).
        glossaryStore?.lookup(key)?.let { override ->
            return Result.success(override)
        }

        // 2. Check 300-entry in-memory LRU cache.
        synchronized(cacheLock) {
            cache.get(key)?.let { cached -> return Result.success(cached) }
        }

        // 3. Fall back to local ML Kit offline model.
        return withContext(Dispatchers.IO) {
            runCatching {
                translateMutex.withLock {
                    glossaryStore?.lookup(key)?.let { override -> return@withLock override }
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

    fun cacheSnapshot(): Map<String, String> = synchronized(cacheLock) {
        cache.snapshot()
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
        private const val POLL_INTERVAL_MS = 700L
        private const val DOWNLOAD_TIMEOUT_MS = 120_000L
    }
}

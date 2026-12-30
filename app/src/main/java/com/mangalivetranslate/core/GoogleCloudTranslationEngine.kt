package com.mangalivetranslate.core

import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Official Google Cloud Translation API v2 engine (ja -> en).
 *
 * Batches all uncached bubbles on a page into a single HTTPS request and keeps the user's API key
 * strictly in the `X-goog-api-key` header (never in URL query strings).
 */
class GoogleCloudTranslationEngine(
    private val apiKeyProvider: () -> String,
    private val glossaryStore: OfflineGlossaryStore? = null,
    private val cacheSize: Int = DEFAULT_CACHE_SIZE
) : TranslationEngine {

    override val engineName: String = "Google Cloud Translate (ja→en)"

    private val cacheLock = Any()
    private val cache = LruCache<String, String>(cacheSize)

    override suspend fun getModelStatus(): TranslationEngine.ModelStatus {
        return if (apiKeyProvider().isNotBlank()) {
            TranslationEngine.ModelStatus.Ready
        } else {
            TranslationEngine.ModelStatus.Error("Enter a Google Cloud Translation API key first.")
        }
    }

    override suspend fun ensureModelDownloaded(
        allowCellular: Boolean,
        onProgress: (TranslationEngine.DownloadProgress) -> Unit
    ): Result<Unit> {
        return if (apiKeyProvider().isNotBlank()) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Google Cloud Translation API key is missing."))
        }
    }

    override suspend fun translate(text: String): Result<String> = runCatching {
        val key = text.trim()
        if (key.isEmpty()) return@runCatching ""
        glossaryStore?.lookup(key)?.let { return@runCatching it }
        synchronized(cacheLock) {
            cache.get(key)?.let { return@runCatching it }
        }
        val batch = translateBatchStrict(listOf(key)).getOrThrow()
        batch.firstOrNull().orEmpty()
    }

    override suspend fun translateBatch(texts: List<String>): List<String> {
        return translateBatchStrict(texts).getOrElse { List(texts.size) { "" } }
    }

    suspend fun translateBatchStrict(texts: List<String>): Result<List<String>> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (texts.isEmpty()) return@runCatching emptyList()

                val results = MutableList(texts.size) { "" }
                val pendingIndexes = mutableListOf<Int>()
                val pendingTexts = mutableListOf<String>()

                for (i in texts.indices) {
                    val cleaned = texts[i].trim()
                    if (cleaned.isEmpty()) continue

                    val glossaryHit = glossaryStore?.lookup(cleaned)
                    if (glossaryHit != null) {
                        results[i] = glossaryHit
                        continue
                    }

                    val cached = synchronized(cacheLock) { cache.get(cleaned) }
                    if (cached != null) {
                        results[i] = cached
                        continue
                    }

                    pendingIndexes.add(i)
                    pendingTexts.add(cleaned)
                }

                if (pendingTexts.isEmpty()) return@runCatching results

                val apiKey = apiKeyProvider().trim()
                if (apiKey.isEmpty()) {
                    throw IllegalStateException("Google Cloud API key is missing.")
                }

                val payload = JSONObject().apply {
                    put("q", JSONArray().apply { pendingTexts.forEach { put(it) } })
                    put("source", "ja")
                    put("target", "en")
                    put("format", "text")
                }

                val conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("X-goog-api-key", apiKey)
                }

                try {
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                        writer.write(payload.toString())
                    }

                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

                    if (code !in 200..299) {
                        val errMsg = extractApiError(body) ?: "Cloud Translate HTTP $code"
                        throw IllegalStateException(errMsg)
                    }

                    val translatedList = parseResponseJson(body)
                    if (translatedList.size != pendingTexts.size) {
                        throw IllegalStateException(
                            "Cloud Translate returned ${translatedList.size} items for ${pendingTexts.size} inputs."
                        )
                    }

                    for (k in pendingTexts.indices) {
                        val eng = translatedList[k].trim()
                        results[pendingIndexes[k]] = eng
                        if (eng.isNotEmpty()) {
                            synchronized(cacheLock) {
                                cache.put(pendingTexts[k], eng)
                            }
                        }
                    }
                    results
                } finally {
                    conn.disconnect()
                }
            }
        }

    fun cacheSnapshot(): Map<String, String> = synchronized(cacheLock) { cache.snapshot() }

    override fun clearCache() {
        synchronized(cacheLock) { cache.evictAll() }
    }

    override fun close() {
        clearCache()
    }

    companion object {
        private const val ENDPOINT = "https://translation.googleapis.com/language/translate/v2"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 15_000
        const val DEFAULT_CACHE_SIZE = 300

        internal fun parseResponseJson(raw: String): List<String> {
            val root = JSONObject(raw)
            val data = root.getJSONObject("data")
            val translations = data.getJSONArray("translations")
            return List(translations.length()) { idx ->
                val item = translations.getJSONObject(idx)
                decodeBasicHtmlEntities(item.optString("translatedText", "").trim())
            }
        }

        internal fun decodeBasicHtmlEntities(input: String): String {
            if (!input.contains('&')) return input
            return input
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&")
        }

        private fun extractApiError(body: String): String? {
            return try {
                JSONObject(body).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }
    }
}

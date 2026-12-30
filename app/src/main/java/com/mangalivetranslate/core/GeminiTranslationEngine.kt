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
 * Official Gemini API translation engine optimized for Japanese manga dialogue, slang, honorifics,
 * and katakana SFX. Sends an entire page of bubbles in a single structured JSON call for fast,
 * context-aware translations.
 */
class GeminiTranslationEngine(
    private val apiKeyProvider: () -> String,
    private val modelProvider: () -> String = { AppPreferences.DEFAULT_GEMINI_MODEL },
    private val glossaryStore: OfflineGlossaryStore? = null,
    private val cacheSize: Int = DEFAULT_CACHE_SIZE
) : TranslationEngine {

    override val engineName: String = "Gemini AI (ja→en)"

    private val cacheLock = Any()
    private val cache = LruCache<String, String>(cacheSize)

    override suspend fun getModelStatus(): TranslationEngine.ModelStatus {
        return if (apiKeyProvider().isNotBlank()) {
            TranslationEngine.ModelStatus.Ready
        } else {
            TranslationEngine.ModelStatus.Error("Enter a Gemini API key from Google AI Studio first.")
        }
    }

    override suspend fun ensureModelDownloaded(
        allowCellular: Boolean,
        onProgress: (TranslationEngine.DownloadProgress) -> Unit
    ): Result<Unit> {
        return if (apiKeyProvider().isNotBlank()) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Gemini API key is missing."))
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
                    throw IllegalStateException("Gemini API key is missing.")
                }
                val model = modelProvider().trim().ifEmpty { AppPreferences.DEFAULT_GEMINI_MODEL }
                val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"

                val inputArray = JSONArray().apply { pendingTexts.forEach { put(it) } }
                val prompt = buildMangaPrompt(inputArray)

                val payload = JSONObject().apply {
                    put(
                        "contents",
                        JSONArray().put(
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", prompt))
                            )
                        )
                    )
                    put(
                        "generationConfig",
                        JSONObject().apply {
                            put("temperature", 0.1)
                            put("responseMimeType", "application/json")
                        }
                    )
                }

                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("x-goog-api-key", apiKey)
                }

                try {
                    OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                        writer.write(payload.toString())
                    }

                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()

                    if (code !in 200..299) {
                        val errMsg = extractApiError(body) ?: "Gemini HTTP $code"
                        throw IllegalStateException(errMsg)
                    }

                    val translatedList = parseGeminiResponseJson(body, pendingTexts.size)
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

    private fun buildMangaPrompt(linesArray: JSONArray): String =
        """
        Translate the following Japanese manga speech-bubble lines into natural, concise English that fits inside manga bubbles.
        Keep slang, tone, and SFX expressive (e.g., オラッ!! -> "Ora!" or "Take this!"). Use the other lines on the page as context.
        Return ONLY a JSON array of strings with the exact same length and order as the input array.

        Input:
        $linesArray
        """.trimIndent()

    companion object {
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val READ_TIMEOUT_MS = 20_000
        const val DEFAULT_CACHE_SIZE = 300

        internal fun parseGeminiResponseJson(rawResponse: String, expectedCount: Int): List<String> {
            val root = JSONObject(rawResponse)
            val candidates = root.getJSONArray("candidates")
            if (candidates.length() == 0) {
                throw IllegalStateException("Gemini returned no candidates.")
            }
            val parts = candidates.getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
            val text = parts.getJSONObject(0).getString("text")
            return parseTranslatedArray(text, expectedCount)
        }

        internal fun parseTranslatedArray(rawText: String, expectedCount: Int): List<String> {
            var cleaned = rawText.trim()
            if (cleaned.startsWith("```")) {
                cleaned = cleaned
                    .removePrefix("```json")
                    .removePrefix("```")
                    .removeSuffix("```")
                    .trim()
            }

            val arr = when {
                cleaned.startsWith("[") -> JSONArray(cleaned)
                cleaned.startsWith("{") -> {
                    val obj = JSONObject(cleaned)
                    obj.optJSONArray("translations")
                        ?: obj.optJSONArray("lines")
                        ?: throw IllegalStateException("Gemini JSON object did not contain translations array.")
                }
                else -> throw IllegalStateException("Gemini did not return valid JSON.")
            }

            if (arr.length() != expectedCount) {
                throw IllegalStateException(
                    "Gemini returned ${arr.length()} lines, expected $expectedCount."
                )
            }
            return List(arr.length()) { i -> arr.optString(i, "").trim() }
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

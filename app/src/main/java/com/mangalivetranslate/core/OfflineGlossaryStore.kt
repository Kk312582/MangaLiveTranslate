package com.mangalivetranslate.core

import org.json.JSONObject
import java.io.File

/**
 * Pure-Kotlin persistent Japanese -> English glossary / translation memory store.
 *
 * Allows importing and exporting custom offline translations (e.g. character names, SFX,
 * recurring dialogue, or previously saved lines) as a simple JSON map:
 * ```json
 * { "行くぞ": "Let's go!", "こんにちは": "Hello" }
 * ```
 */
class OfflineGlossaryStore(private val storageFile: File) {

    private val lock = Any()
    private val entries = linkedMapOf<String, String>()

    init {
        loadFromDisk()
    }

    fun lookup(source: String): String? {
        val key = source.trim()
        if (key.isEmpty()) return null
        synchronized(lock) {
            return entries[key]
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun snapshot(): Map<String, String> = synchronized(lock) { LinkedHashMap(entries) }

    fun putAll(newEntries: Map<String, String>): Int {
        var added = 0
        synchronized(lock) {
            for ((k, v) in newEntries) {
                val key = k.trim()
                val value = v.trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    entries[key] = value
                    added++
                }
            }
            saveToDiskLocked()
        }
        return added
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            if (storageFile.exists()) {
                storageFile.delete()
            }
        }
    }

    /**
     * Parses a UTF-8 JSON object mapping Japanese keys to English values and merges it into the
     * persistent store. Returns the count of imported entries.
     */
    fun importJson(jsonText: String): Result<Int> = runCatching {
        val parsed = parseGlossaryJson(jsonText)
        if (parsed.isEmpty()) {
            throw IllegalArgumentException("No valid Japanese→English entries found in JSON.")
        }
        putAll(parsed)
    }

    /**
     * Serializes all stored entries (plus any optional extra cache entries) to pretty-printed JSON.
     */
    fun exportJson(extraEntries: Map<String, String> = emptyMap()): String {
        val combined = LinkedHashMap<String, String>()
        synchronized(lock) {
            combined.putAll(entries)
        }
        for ((k, v) in extraEntries) {
            val key = k.trim()
            val value = v.trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                combined.putIfAbsent(key, value)
            }
        }
        val obj = JSONObject()
        for ((k, v) in combined) {
            obj.put(k, v)
        }
        return obj.toString(2)
    }

    private fun loadFromDisk() {
        if (!storageFile.exists()) return
        try {
            val text = storageFile.readText(Charsets.UTF_8)
            val parsed = parseGlossaryJson(text)
            synchronized(lock) {
                entries.clear()
                entries.putAll(parsed)
            }
        } catch (_: Exception) {
        }
    }

    private fun saveToDiskLocked() {
        try {
            storageFile.parentFile?.mkdirs()
            val obj = JSONObject()
            for ((k, v) in entries) {
                obj.put(k, v)
            }
            storageFile.writeText(obj.toString(2), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    companion object {
        fun parseGlossaryJson(raw: String): Map<String, String> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return emptyMap()
            val obj = JSONObject(trimmed)
            val map = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val key = rawKey.trim()
                val value = obj.optString(rawKey, "").trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    map[key] = value
                }
            }
            return map
        }
    }
}

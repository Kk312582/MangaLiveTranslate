package com.mangalivetranslate.core

import android.content.Context
import android.content.SharedPreferences

class AppPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var settleDelayMs: Long
        get() = prefs.getLong(KEY_SETTLE_DELAY_MS, DEFAULT_SETTLE_DELAY_MS)
            .coerceIn(MIN_SETTLE_DELAY_MS, MAX_SETTLE_DELAY_MS)
        set(value) {
            prefs.edit()
                .putLong(KEY_SETTLE_DELAY_MS, value.coerceIn(MIN_SETTLE_DELAY_MS, MAX_SETTLE_DELAY_MS))
                .apply()
        }

    var bubbleStyle: BubbleStyle
        get() = BubbleStyle.fromPrefValue(prefs.getString(KEY_BUBBLE_STYLE, BubbleStyle.WHITE_MANGA.prefValue))
        set(value) {
            prefs.edit().putString(KEY_BUBBLE_STYLE, value.prefValue).apply()
        }

    var scrollSensitivity: ScrollSensitivity
        get() = ScrollSensitivity.fromPrefValue(
            prefs.getString(KEY_SCROLL_SENSITIVITY, ScrollSensitivity.MEDIUM.prefValue)
        )
        set(value) {
            prefs.edit().putString(KEY_SCROLL_SENSITIVITY, value.prefValue).apply()
        }

    var allowCellularDownload: Boolean
        get() = prefs.getBoolean(KEY_ALLOW_CELLULAR, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ALLOW_CELLULAR, value).apply()
        }

    var autoTranslateOnStart: Boolean
        get() = prefs.getBoolean(KEY_AUTO_TRANSLATE_ON_START, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_TRANSLATE_ON_START, value).apply()
        }

    var autoCheckUpdates: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CHECK_UPDATES, true)
        set(value) {
            prefs.edit().putBoolean(KEY_AUTO_CHECK_UPDATES, value).apply()
        }

    var rotateVerticalBubbles: Boolean
        get() = prefs.getBoolean(KEY_ROTATE_VERTICAL_BUBBLES, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ROTATE_VERTICAL_BUBBLES, value).apply()
        }

    var translationMode: TranslationMode
        get() = TranslationMode.fromPrefValue(
            prefs.getString(KEY_TRANSLATION_MODE, TranslationMode.OFFLINE_MLKIT.prefValue)
        )
        set(value) {
            prefs.edit().putString(KEY_TRANSLATION_MODE, value.prefValue).apply()
        }

    var googleCloudApiKey: String
        get() = prefs.getString(KEY_GOOGLE_CLOUD_API_KEY, "").orEmpty().trim()
        set(value) {
            prefs.edit().putString(KEY_GOOGLE_CLOUD_API_KEY, value.trim()).apply()
        }

    var geminiApiKey: String
        get() = prefs.getString(KEY_GEMINI_API_KEY, "").orEmpty().trim()
        set(value) {
            prefs.edit().putString(KEY_GEMINI_API_KEY, value.trim()).apply()
        }

    var geminiModel: String
        get() = prefs.getString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL).orEmpty().trim()
            .ifEmpty { DEFAULT_GEMINI_MODEL }
        set(value) {
            prefs.edit().putString(KEY_GEMINI_MODEL, value.trim().ifEmpty { DEFAULT_GEMINI_MODEL }).apply()
        }

    var fallbackToOffline: Boolean
        get() = prefs.getBoolean(KEY_FALLBACK_TO_OFFLINE, true)
        set(value) {
            prefs.edit().putBoolean(KEY_FALLBACK_TO_OFFLINE, value).apply()
        }

    var lastOnlineMode: TranslationMode
        get() {
            val saved = TranslationMode.fromPrefValue(
                prefs.getString(KEY_LAST_ONLINE_MODE, null)
            )
            return when {
                saved != TranslationMode.OFFLINE_MLKIT -> saved
                geminiApiKey.isNotBlank() -> TranslationMode.ONLINE_GEMINI
                googleCloudApiKey.isNotBlank() -> TranslationMode.ONLINE_GOOGLE_CLOUD
                else -> TranslationMode.ONLINE_GEMINI
            }
        }
        set(value) {
            if (value != TranslationMode.OFFLINE_MLKIT) {
                prefs.edit().putString(KEY_LAST_ONLINE_MODE, value.prefValue).apply()
            }
        }

    fun hasKeyFor(mode: TranslationMode): Boolean = when (mode) {
        TranslationMode.OFFLINE_MLKIT -> true
        TranslationMode.ONLINE_GOOGLE_CLOUD -> googleCloudApiKey.isNotBlank()
        TranslationMode.ONLINE_GEMINI -> geminiApiKey.isNotBlank()
    }

    companion object {
        private const val PREFS_NAME = "manga_live_translate_prefs"
        private const val KEY_SETTLE_DELAY_MS = "settle_delay_ms"
        private const val KEY_BUBBLE_STYLE = "bubble_style"
        private const val KEY_SCROLL_SENSITIVITY = "scroll_sensitivity"
        private const val KEY_ALLOW_CELLULAR = "allow_cellular_download"
        private const val KEY_AUTO_TRANSLATE_ON_START = "auto_translate_on_start"
        private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
        private const val KEY_ROTATE_VERTICAL_BUBBLES = "rotate_vertical_bubbles"
        private const val KEY_TRANSLATION_MODE = "translation_mode"
        private const val KEY_LAST_ONLINE_MODE = "last_online_mode"
        private const val KEY_GOOGLE_CLOUD_API_KEY = "google_cloud_api_key"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_FALLBACK_TO_OFFLINE = "fallback_to_offline"

        const val DEFAULT_GEMINI_MODEL = "gemini-3.5-flash-lite"
        const val MIN_SETTLE_DELAY_MS = 250L
        const val MAX_SETTLE_DELAY_MS = 1000L
        const val DEFAULT_SETTLE_DELAY_MS = 450L
    }
}

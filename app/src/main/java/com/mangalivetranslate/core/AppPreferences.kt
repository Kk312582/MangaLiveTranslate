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

    companion object {
        private const val PREFS_NAME = "manga_live_translate_prefs"
        private const val KEY_SETTLE_DELAY_MS = "settle_delay_ms"
        private const val KEY_BUBBLE_STYLE = "bubble_style"
        private const val KEY_SCROLL_SENSITIVITY = "scroll_sensitivity"
        private const val KEY_ALLOW_CELLULAR = "allow_cellular_download"
        private const val KEY_AUTO_TRANSLATE_ON_START = "auto_translate_on_start"
        private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
        private const val KEY_ROTATE_VERTICAL_BUBBLES = "rotate_vertical_bubbles"

        const val MIN_SETTLE_DELAY_MS = 250L
        const val MAX_SETTLE_DELAY_MS = 1000L
        const val DEFAULT_SETTLE_DELAY_MS = 450L
    }
}

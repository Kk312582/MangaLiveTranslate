package com.mangalivetranslate.core

enum class BubbleStyle(val prefValue: String, val label: String) {
    WHITE_MANGA("white_manga", "White Manga"),
    DARK_TRANSLUCENT("dark_translucent", "Dark Translucent");

    companion object {
        fun fromPrefValue(value: String?): BubbleStyle =
            entries.firstOrNull { it.prefValue == value } ?: WHITE_MANGA
    }
}

enum class ScrollSensitivity(
    val prefValue: String,
    val label: String,
    val meanDiffThreshold: Float,
    val changedCellThreshold: Float
) {
    LOW("low", "Low", 14.0f, 0.12f),
    MEDIUM("medium", "Medium", 8.5f, 0.065f),
    HIGH("high", "High", 5.0f, 0.035f);

    companion object {
        fun fromPrefValue(value: String?): ScrollSensitivity =
            entries.firstOrNull { it.prefValue == value } ?: MEDIUM
    }
}

enum class TranslationMode(val prefValue: String, val label: String) {
    OFFLINE_MLKIT("offline_mlkit", "Offline ML Kit"),
    ONLINE_GOOGLE_CLOUD("google_cloud", "Cloud Translate"),
    ONLINE_GEMINI("gemini", "Gemini AI");

    companion object {
        fun fromPrefValue(value: String?): TranslationMode =
            entries.firstOrNull { it.prefValue == value } ?: OFFLINE_MLKIT
    }
}

package com.mangalivetranslate

import com.mangalivetranslate.core.GeminiTranslationEngine
import com.mangalivetranslate.core.GoogleCloudTranslationEngine
import org.junit.Assert.assertEquals
import org.junit.Test

class OnlineTranslationParsingTest {

    @Test
    fun parsesGoogleCloudV2BatchAndDecodesHtmlEntities() {
        val json = """
            {
              "data": {
                "translations": [
                  { "translatedText": "I can&#39;t stop him!" },
                  { "translatedText": "&quot;Wait!&quot; &amp; run!" }
                ]
              }
            }
        """.trimIndent()

        val result = GoogleCloudTranslationEngine.parseResponseJson(json)
        assertEquals(listOf("I can't stop him!", "\"Wait!\" & run!"), result)
    }

    @Test
    fun parsesGeminiPlainAndCodeFencedArrays() {
        val response = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      { "text": "```json\n[\"Ora!\", \"I know...\"]\n```" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val result = GeminiTranslationEngine.parseGeminiResponseJson(response, 2)
        assertEquals(listOf("Ora!", "I know..."), result)
    }

    @Test
    fun parsesGeminiObjectWrappedTranslations() {
        val wrapped = """{ "translations": ["Let's go!", "No way!"] }"""
        val result = GeminiTranslationEngine.parseTranslatedArray(wrapped, 2)
        assertEquals(listOf("Let's go!", "No way!"), result)
    }
}

package com.mangalivetranslate

import com.mangalivetranslate.core.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun parsesGitHubReleaseJsonAndFindsApkAsset() {
        val json = """
            {
              "tag_name": "latest",
              "name": "MangaLiveTranslate v1.3.0 (build 4)",
              "body": "versionCode: 4\nversionName: 1.3.0\nBug fixes",
              "html_url": "https://github.com/Kk312582/MangaLiveTranslate/releases/tag/latest",
              "assets": [
                {
                  "name": "app-debug.apk",
                  "browser_download_url": "https://github.com/Kk312582/MangaLiveTranslate/releases/download/latest/app-debug.apk",
                  "size": 113000000
                }
              ]
            }
        """.trimIndent()

        val release = AppUpdater.parseReleaseJson(json)
        assertNotNull(release)
        assertEquals("1.3.0", release!!.versionName)
        assertEquals(4, release.versionCode)
        assertEquals(113000000L, release.apkSizeBytes)
        assertTrue(release.apkDownloadUrl.endsWith("app-debug.apk"))
    }

    @Test
    fun comparesVersionCodeAndSemverAccurately() {
        assertTrue(AppUpdater.isNewerRelease(4, "1.3.0", 3, "1.2.0-debug"))
        assertFalse(AppUpdater.isNewerRelease(3, "1.2.0", 3, "1.2.0-debug"))
        assertFalse(AppUpdater.isNewerRelease(2, "1.1.0", 3, "1.2.0-debug"))

        // Fallback to semver when versionCode is absent
        assertTrue(AppUpdater.isNewerRelease(null, "1.2.1", 3, "1.2.0-debug"))
        assertFalse(AppUpdater.isNewerRelease(null, "1.2.0", 3, "1.2.0-debug"))
        assertTrue(AppUpdater.compareSemver("2.0.0", "1.9.9") > 0)
    }
}

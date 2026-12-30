package com.mangalivetranslate.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks `Kk312582/MangaLiveTranslate` GitHub Releases for newer APKs, streams the APK directly
 * with real byte/% progress, and launches Android's package installer via [FileProvider].
 */
object AppUpdater {

    const val GITHUB_OWNER = "Kk312582"
    const val GITHUB_REPO = "MangaLiveTranslate"
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases/latest"
    private const val APK_ASSET_NAME = "app-debug.apk"
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000

    private val VERSION_CODE_REGEX = Regex("versionCode\\s*[:=]\\s*(\\d+)", RegexOption.IGNORE_CASE)
    private val VERSION_NAME_REGEX = Regex("v?(\\d+\\.\\d+(?:\\.\\d+)?)")

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val versionCode: Int?,
        val releaseNotes: String,
        val htmlUrl: String,
        val apkDownloadUrl: String,
        val apkSizeBytes: Long
    )

    sealed interface CheckResult {
        data class UpdateAvailable(val release: ReleaseInfo) : CheckResult
        data class UpToDate(val currentVersionName: String, val currentVersionCode: Int) : CheckResult
        data class Error(val message: String) : CheckResult
    }

    suspend fun checkForUpdate(
        currentVersionCode: Int,
        currentVersionName: String
    ): CheckResult = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "MangaLiveTranslate/$currentVersionName")
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext CheckResult.Error("GitHub returned HTTP $code")
            }

            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()

            val release = parseReleaseJson(body)
                ?: return@withContext CheckResult.Error("No app-debug.apk found in latest release")

            val newer = isNewerRelease(
                remoteVersionCode = release.versionCode,
                remoteVersionName = release.versionName,
                currentVersionCode = currentVersionCode,
                currentVersionName = currentVersionName
            )

            if (newer) {
                CheckResult.UpdateAvailable(release)
            } else {
                CheckResult.UpToDate(currentVersionName, currentVersionCode)
            }
        } catch (e: Exception) {
            CheckResult.Error(e.localizedMessage ?: "Unable to check GitHub releases")
        }
    }

    suspend fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (downloadedBytes: Long, totalBytes: Long, percent: Int?) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: File(context.cacheDir, "updates").apply { mkdirs() }
            if (!dir.exists()) dir.mkdirs()

            val targetFile = File(dir, "MangaLiveTranslate-update.apk")
            if (targetFile.exists()) targetFile.delete()

            val conn = openRedirectAwareConnection(release.apkDownloadUrl)
            try {
                val httpCode = conn.responseCode
                if (httpCode !in 200..299) {
                    throw IllegalStateException("Download failed (HTTP $httpCode)")
                }
                val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: release.apkSizeBytes
                var downloaded = 0L
                var lastReportedPct = -1
                var lastReportedTime = 0L

                conn.inputStream.use { input ->
                    FileOutputStream(targetFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            val pct = if (totalBytes > 0L) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                null
                            }
                            if ((pct != null && pct != lastReportedPct) || now - lastReportedTime >= 250L) {
                                lastReportedPct = pct ?: -1
                                lastReportedTime = now
                                onProgress(downloaded, totalBytes, pct)
                            }
                        }
                        output.flush()
                    }
                }

                if (targetFile.length() < 1_000_000L) {
                    targetFile.delete()
                    throw IllegalStateException("Downloaded APK is incomplete (${targetFile.length()} bytes)")
                }
                onProgress(downloaded, totalBytes, 100)
                targetFile
            } finally {
                conn.disconnect()
            }
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    fun launchApkInstaller(context: Context, apkFile: File): Result<Unit> = runCatching {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    internal fun parseReleaseJson(raw: String): ReleaseInfo? {
        val obj = JSONObject(raw)
        val tag = obj.optString("tag_name", "latest")
        val title = obj.optString("name", "")
        val body = obj.optString("body", "")
        val htmlUrl = obj.optString("html_url", "")
        val assets = obj.optJSONArray("assets") ?: return null

        var apkUrl = ""
        var apkSize = -1L
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "")
            if (name.equals(APK_ASSET_NAME, ignoreCase = true) || name.endsWith(".apk", ignoreCase = true)) {
                apkUrl = asset.optString("browser_download_url", "")
                apkSize = asset.optLong("size", -1L)
                break
            }
        }
        if (apkUrl.isEmpty()) return null

        val combinedText = "$title\n$body"
        val versionCode = VERSION_CODE_REGEX.find(combinedText)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val versionName = VERSION_NAME_REGEX.find(title)?.groupValues?.getOrNull(1)
            ?: VERSION_NAME_REGEX.find(tag)?.groupValues?.getOrNull(1)
            ?: VERSION_NAME_REGEX.find(body)?.groupValues?.getOrNull(1)
            ?: tag

        return ReleaseInfo(
            tagName = tag,
            versionName = versionName,
            versionCode = versionCode,
            releaseNotes = body,
            htmlUrl = htmlUrl,
            apkDownloadUrl = apkUrl,
            apkSizeBytes = apkSize
        )
    }

    internal fun isNewerRelease(
        remoteVersionCode: Int?,
        remoteVersionName: String,
        currentVersionCode: Int,
        currentVersionName: String
    ): Boolean {
        if (remoteVersionCode != null && remoteVersionCode > 0) {
            return remoteVersionCode > currentVersionCode
        }
        return compareSemver(remoteVersionName, currentVersionName) > 0
    }

    internal fun compareSemver(a: String, b: String): Int {
        val partsA = a.removePrefix("v").substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val partsB = b.removePrefix("v").substringBefore("-").split(".").map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }

    private fun openRedirectAwareConnection(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        repeat(5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", "MangaLiveTranslate-Updater")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val next = conn.getHeaderField("Location")
                conn.disconnect()
                if (!next.isNullOrBlank()) {
                    currentUrl = next
                    return@repeat
                }
            }
            return conn
        }
        throw IllegalStateException("Too many redirects while downloading update APK")
    }
}

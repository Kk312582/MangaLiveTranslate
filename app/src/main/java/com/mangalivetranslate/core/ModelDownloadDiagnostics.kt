package com.mangalivetranslate.core

import android.app.DownloadManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build

/**
 * Checks device preconditions for ML Kit's one-time model download and inspects Android's
 * [DownloadManager] queue to surface real byte progress and stall/error reasons instead of
 * leaving the UI stuck on "Downloading..." forever.
 */
object ModelDownloadDiagnostics {

    data class NetworkState(
        val isConnected: Boolean,
        val isWifi: Boolean,
        val isCellular: Boolean,
        val label: String
    )

    data class SystemCheck(
        val network: NetworkState,
        val playServicesAvailable: Boolean,
        val playServicesEnabled: Boolean,
        val downloadManagerEnabled: Boolean
    ) {
        fun blockingIssue(allowCellular: Boolean): String? = when {
            !downloadManagerEnabled ->
                "System Download Manager is disabled. Enable it in Settings → Apps → Show system apps."
            !playServicesAvailable ->
                "Google Play Services is not installed on this device (required for ML Kit model download)."
            !playServicesEnabled ->
                "Google Play Services is disabled. Enable it once to download the ~30 MB pack."
            !network.isConnected ->
                "No internet connection detected."
            !allowCellular && !network.isWifi ->
                "Waiting for Wi-Fi. Turn ON 'Allow mobile data' above or connect to Wi-Fi."
            else -> null
        }
    }

    data class ActiveDownloadInfo(
        val id: Long,
        val status: Int,
        val reason: Int,
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val uri: String,
        val statusText: String
    ) {
        val progressPercent: Int?
            get() = if (totalBytes > 0L && bytesDownloaded >= 0L) {
                ((bytesDownloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
            } else {
                null
            }

        val isPausedOrWaiting: Boolean
            get() = status == DownloadManager.STATUS_PAUSED || status == DownloadManager.STATUS_PENDING

        val isFailed: Boolean
            get() = status == DownloadManager.STATUS_FAILED
    }

    fun inspectSystem(context: Context): SystemCheck {
        val network = checkNetwork(context)
        val (gmsPresent, gmsEnabled) = checkPackageState(context, "com.google.android.gms")
        val (_, dmEnabled) = checkPackageState(context, "com.android.providers.downloads")
        return SystemCheck(
            network = network,
            playServicesAvailable = gmsPresent,
            playServicesEnabled = gmsEnabled,
            downloadManagerEnabled = dmEnabled
        )
    }

    fun checkNetwork(context: Context): NetworkState {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkState(false, false, false, "Unknown")

        val active = cm.activeNetwork ?: return NetworkState(false, false, false, "Offline")
        val caps = cm.getNetworkCapabilities(active)
            ?: return NetworkState(false, false, false, "Offline")

        val connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        val isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        val label = when {
            !connected -> "Offline"
            isWifi -> "Wi-Fi"
            isCellular -> "Mobile data"
            else -> "Connected"
        }
        return NetworkState(connected, isWifi, isCellular, label)
    }

    private fun checkPackageState(context: Context, packageName: String): Pair<Boolean, Boolean> {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getApplicationInfo(
                    packageName,
                    PackageManager.ApplicationInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getApplicationInfo(packageName, 0)
            }
            true to info.enabled
        } catch (_: PackageManager.NameNotFoundException) {
            false to false
        } catch (_: Exception) {
            true to true
        }
    }

    /**
     * Queries Android's [DownloadManager] for rows owned by this app (ML Kit Translate stores its
     * `en_ja.zip` model downloads there).
     */
    fun queryAppDownloads(context: Context): List<ActiveDownloadInfo> {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return emptyList()
        val results = mutableListOf<ActiveDownloadInfo>()
        try {
            val query = DownloadManager.Query()
            dm.query(query)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DownloadManager.COLUMN_ID)
                val statusIdx = cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                val reasonIdx = cursor.getColumnIndex(DownloadManager.COLUMN_REASON)
                val bytesIdx = cursor.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val totalIdx = cursor.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                val uriIdx = cursor.getColumnIndex(DownloadManager.COLUMN_URI)

                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else -1L
                    val status = if (statusIdx >= 0) cursor.getInt(statusIdx) else 0
                    val reason = if (reasonIdx >= 0) cursor.getInt(reasonIdx) else 0
                    val bytes = if (bytesIdx >= 0) cursor.getLong(bytesIdx) else 0L
                    val total = if (totalIdx >= 0) cursor.getLong(totalIdx) else -1L
                    val uri = if (uriIdx >= 0) cursor.getString(uriIdx).orEmpty() else ""

                    results.add(
                        ActiveDownloadInfo(
                            id = id,
                            status = status,
                            reason = reason,
                            bytesDownloaded = bytes,
                            totalBytes = total,
                            uri = uri,
                            statusText = describeStatus(status, reason, bytes, total)
                        )
                    )
                }
            }
        } catch (_: SecurityException) {
            // Some OEM builds restrict querying DownloadManager rows.
        } catch (_: Exception) {
        }
        return results
    }

    /**
     * Cancels and removes any stuck/queued [DownloadManager] requests owned by this app.
     */
    fun clearAppDownloads(context: Context): Int {
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return 0
        val downloads = queryAppDownloads(context)
        if (downloads.isEmpty()) return 0
        val ids = downloads.mapNotNull { info -> info.id.takeIf { it >= 0L } }.toLongArray()
        if (ids.isEmpty()) return 0
        return try {
            dm.remove(*ids)
        } catch (_: Exception) {
            0
        }
    }

    fun formatBytesMb(bytes: Long): String {
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return String.format(java.util.Locale.US, "%.1f MB", mb)
    }

    fun describeStatus(status: Int, reason: Int, bytesDownloaded: Long, totalBytes: Long): String {
        return when (status) {
            DownloadManager.STATUS_RUNNING -> {
                if (totalBytes > 0L) {
                    val pct = ((bytesDownloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                    "Downloading… ${formatBytesMb(bytesDownloaded)} / ${formatBytesMb(totalBytes)} ($pct%)"
                } else if (bytesDownloaded > 0L) {
                    "Downloading… ${formatBytesMb(bytesDownloaded)}"
                } else {
                    "Connecting to Google model server…"
                }
            }
            DownloadManager.STATUS_PENDING -> "Queued in Android Download Manager…"
            DownloadManager.STATUS_PAUSED -> when (reason) {
                DownloadManager.PAUSED_QUEUED_FOR_WIFI ->
                    "Paused — waiting for Wi-Fi (tap Reset after allowing mobile data)"
                DownloadManager.PAUSED_WAITING_FOR_NETWORK ->
                    "Paused — waiting for network connection"
                DownloadManager.PAUSED_WAITING_TO_RETRY ->
                    "Paused — network slow/stalled, retrying…"
                else -> "Paused (code $reason) — tap Reset to retry"
            }
            DownloadManager.STATUS_FAILED -> when (reason) {
                DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Failed — not enough free storage"
                DownloadManager.ERROR_CANNOT_RESUME -> "Failed — cannot resume (tap Reset)"
                DownloadManager.ERROR_DEVICE_NOT_FOUND -> "Failed — storage unavailable"
                DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "Failed — too many redirects"
                DownloadManager.ERROR_HTTP_DATA_ERROR -> "Failed — network data error"
                in 400..599 -> "Failed — server returned HTTP $reason"
                else -> "Failed in Download Manager (code $reason)"
            }
            DownloadManager.STATUS_SUCCESSFUL -> "Downloaded — unpacking model…"
            else -> "Preparing download (~30 MB)…"
        }
    }
}

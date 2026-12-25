package com.bgs.updater

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.StatFs
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class ApkDownloader(private val context: Context) {

    private val cancelled = AtomicBoolean(false)
    private val inProgress = AtomicBoolean(false)

    companion object {
        private const val CHANNEL_ID = "bgs_app_updates"
        private const val NOTIF_ID = 4102
    }

    fun isDownloading(): Boolean = inProgress.get()

    fun cancel() {
        cancelled.set(true)
    }

    fun getTargetApkFile(versionName: String): File {
        val dir = File(context.filesDir, "updates").apply { mkdirs() }
        val safeVer = versionName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(dir, "update_${safeVer}.apk")
    }

    suspend fun download(
        appName: String,
        release: ReleaseInfo,
        onProgress: (DownloadProgressState) -> Unit
    ): DownloadProgressState = withContext(Dispatchers.IO) {
        if (!inProgress.compareAndSet(false, true)) {
            return@withContext DownloadProgressState.Failed(
                UpdateError.DownloadFailed("A download is already in progress.")
            )
        }
        cancelled.set(false)

        val targetFile = getTargetApkFile(release.versionName)
        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")

        var conn: HttpURLConnection? = null
        try {
            if (!release.apkDownloadUrl.startsWith("https://")) {
                return@withContext DownloadProgressState.Failed(
                    UpdateError.DownloadFailed("Insecure download URL.")
                )
            }

            // Check available storage
            val stat = StatFs(context.filesDir.absolutePath)
            val availBytes = stat.availableBytes
            if (release.apkSizeBytes > 0 && availBytes < release.apkSizeBytes + 10_000_000L) {
                return@withContext DownloadProgressState.Failed(UpdateError.InsufficientStorage)
            }

            val existingBytes = if (partFile.exists()) partFile.length() else 0L
            conn = openFollowingRedirects(release.apkDownloadUrl, existingBytes)
            val code = conn.responseCode

            var appendMode = false
            var totalBytes = release.apkSizeBytes
            var downloaded = 0L

            if (code == 206 && existingBytes > 0L) {
                appendMode = true
                downloaded = existingBytes
                val contentLen = conn.contentLengthLong
                if (contentLen > 0) totalBytes = existingBytes + contentLen
            } else if (code in 200..299) {
                val contentLen = conn.contentLengthLong
                if (contentLen > 0) totalBytes = contentLen
                if (partFile.exists()) partFile.delete()
            } else {
                return@withContext DownloadProgressState.Failed(
                    UpdateError.DownloadFailed("HTTP $code")
                )
            }

            val contentType = (conn.contentType ?: "").lowercase()
            if (contentType.contains("text/html")) {
                return@withContext DownloadProgressState.Failed(UpdateError.InvalidApk)
            }

            ensureNotificationChannel()

            conn.inputStream.use { input ->
                FileOutputStream(partFile, appendMode).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var lastEmitMs = System.currentTimeMillis()
                    var lastBytes = downloaded
                    var firstRead = !appendMode

                    while (!cancelled.get()) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (firstRead && read >= 2) {
                            firstRead = false
                            // Valid APK is a ZIP archive starting with 'PK' (0x50, 0x4B)
                            if (buffer[0] != 0x50.toByte() || buffer[1] != 0x4B.toByte()) {
                                return@withContext DownloadProgressState.Failed(UpdateError.InvalidApk)
                            }
                        }
                        output.write(buffer, 0, read)
                        downloaded += read

                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 350L || (totalBytes > 0 && downloaded >= totalBytes)) {
                            val dt = (now - lastEmitMs).coerceAtLeast(1L)
                            val dBytes = (downloaded - lastBytes).coerceAtLeast(0L)
                            val speedBps = (dBytes * 1000L) / dt
                            val pct = if (totalBytes > 0) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                            val state = DownloadProgressState.Downloading(downloaded, totalBytes, pct, speedBps)
                            withContext(Dispatchers.Main) { onProgress(state) }
                            updateProgressNotification(appName, release.versionName, pct)
                            lastEmitMs = now
                            lastBytes = downloaded
                        }
                    }
                }
            }

            if (cancelled.get()) {
                clearNotification()
                return@withContext DownloadProgressState.Cancelled
            }

            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                return@withContext DownloadProgressState.Failed(UpdateError.DownloadInterrupted)
            }

            clearNotification()
            val ready = DownloadProgressState.ReadyToInstall(targetFile.absolutePath, release.versionName)
            withContext(Dispatchers.Main) { onProgress(ready) }
            ready
        } catch (e: Exception) {
            clearNotification()
            val state = DownloadProgressState.Failed(
                if (cancelled.get()) UpdateError.DownloadInterrupted
                else UpdateError.DownloadFailed(e.localizedMessage ?: "Network error")
            )
            withContext(Dispatchers.Main) { onProgress(state) }
            state
        } finally {
            conn?.disconnect()
            inProgress.set(false)
        }
    }

    private fun openFollowingRedirects(startUrl: String, rangeStart: Long): HttpURLConnection {
        var currentUrl = startUrl
        repeat(5) {
            val url = URL(currentUrl)
            val conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 20_000
                setRequestProperty("User-Agent", "BGS-AndroidUpdater")
                if (rangeStart > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStart-")
                }
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank() || !loc.startsWith("https://")) {
                    throw IllegalStateException("Invalid redirect")
                }
                currentUrl = loc
            } else {
                return conn
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "App Updates",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
    }

    private fun updateProgressNotification(appName: String, version: String, percent: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading $appName v$version")
            .setContentText("$percent%")
            .setProgress(100, percent, percent == 0)
            .setOngoing(true)
            .build()
        nm.notify(NOTIF_ID, notif)
    }

    private fun clearNotification() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID)
    }
}

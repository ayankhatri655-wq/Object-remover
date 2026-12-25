package com.bgs.updater

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class GitHubReleaseClient(
    private val context: Context,
    private val config: UpdateConfig
) {

    fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    suspend fun checkForUpdate(): UpdateCheckResult = withContext(Dispatchers.IO) {
        if (!isNetworkAvailable()) {
            return@withContext UpdateCheckResult.Failure(UpdateError.NoInternet)
        }

        val installedVersion = VersionUtils.getInstalledVersionName(context)
        var conn: HttpURLConnection? = null
        try {
            val url = URL(config.releaseApiUrl)
            if (url.protocol != "https") {
                return@withContext UpdateCheckResult.Failure(UpdateError.ApiUnavailable)
            }
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "${config.repo}-AndroidUpdater")
            }

            val code = conn.responseCode
            val remaining = conn.getHeaderField("X-RateLimit-Remaining")
            if (code == 429 || (code == 403 && remaining == "0")) {
                return@withContext UpdateCheckResult.Failure(UpdateError.RateLimitExceeded)
            }
            if (code == 404) {
                return@withContext UpdateCheckResult.Failure(UpdateError.NoApkAsset)
            }
            if (code !in 200..299) {
                return@withContext UpdateCheckResult.Failure(UpdateError.ApiUnavailable)
            }

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val isDraft = json.optBoolean("draft", false)
            val isPrerelease = json.optBoolean("prerelease", false)
            if (isDraft || isPrerelease) {
                return@withContext UpdateCheckResult.UpToDate(installedVersion, installedVersion)
            }

            val tagName = json.optString("tag_name", "")
            val remoteVersion = VersionUtils.normalizeVersion(tagName)
            val releaseName = json.optString("name", tagName)
            val notes = json.optString("body", "").trim()
            val publishedAt = json.optString("published_at", "")

            val assets = json.optJSONArray("assets")
            var apkName = ""
            var apkUrl = ""
            var apkSize = 0L

            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val dlUrl = asset.optString("browser_download_url", "")
                    if (name.endsWith(".apk", ignoreCase = true) && dlUrl.startsWith("https://")) {
                        apkName = name
                        apkUrl = dlUrl
                        apkSize = asset.optLong("size", 0L)
                        break
                    }
                }
            }

            if (apkUrl.isBlank()) {
                return@withContext UpdateCheckResult.Failure(UpdateError.NoApkAsset)
            }

            val release = ReleaseInfo(
                tagName = tagName,
                versionName = remoteVersion,
                releaseName = releaseName,
                releaseNotes = notes.ifBlank { "Bug fixes and performance improvements." },
                publishedAt = publishedAt.take(10),
                apkAssetName = apkName,
                apkDownloadUrl = apkUrl,
                apkSizeBytes = apkSize,
                isDraft = isDraft,
                isPrerelease = isPrerelease
            )

            if (VersionUtils.isRemoteNewer(installedVersion, remoteVersion)) {
                UpdateCheckResult.UpdateAvailable(release, installedVersion)
            } else {
                UpdateCheckResult.UpToDate(installedVersion, tagName)
            }
        } catch (_: Exception) {
            UpdateCheckResult.Failure(UpdateError.ApiUnavailable)
        } finally {
            conn?.disconnect()
        }
    }
}

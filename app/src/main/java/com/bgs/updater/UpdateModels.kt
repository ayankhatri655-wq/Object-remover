package com.bgs.updater

data class UpdateConfig(
    val owner: String,
    val repo: String,
    val appName: String,
    val releaseApiUrl: String = "https://api.github.com/repos/$owner/$repo/releases/latest",
    val officialRepoUrl: String = "https://github.com/$owner/$repo"
)

data class ReleaseInfo(
    val tagName: String,
    val versionName: String,
    val releaseName: String,
    val releaseNotes: String,
    val publishedAt: String,
    val apkAssetName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val isDraft: Boolean,
    val isPrerelease: Boolean
)

sealed class UpdateError(val userMessage: String) {
    object NoInternet : UpdateError("No internet connection. Please check your network and try again.")
    object ApiUnavailable : UpdateError("GitHub is currently unavailable. Please try again later.")
    object RateLimitExceeded : UpdateError("GitHub API rate limit exceeded. Please try again in a few minutes.")
    object NoApkAsset : UpdateError("The latest release does not contain a valid APK file.")
    object InsufficientStorage : UpdateError("Not enough storage space to download the update.")
    data class DownloadFailed(val detail: String) : UpdateError("Download failed: $detail")
    object DownloadInterrupted : UpdateError("Download was interrupted. Tap Retry to resume.")
    object InvalidApk : UpdateError("Downloaded file is corrupted or not a valid Android APK.")
    object PackageMismatch : UpdateError("Update rejected: application ID does not match this app.")
    object SignatureMismatch : UpdateError("Update rejected: signing certificate does not match.")
    object OlderOrSameVersion : UpdateError("Downloaded APK is not newer than the currently installed version.")
    object UnknownSourcesRequired : UpdateError("Please allow installing unknown apps from this source in Settings.")
    data class InstallFailed(val detail: String) : UpdateError("Could not launch installer: $detail")
}

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo, val installedVersion: String) : UpdateCheckResult()
    data class UpToDate(val installedVersion: String, val latestTag: String) : UpdateCheckResult()
    data class Failure(val error: UpdateError) : UpdateCheckResult()
}

sealed class DownloadProgressState {
    object Idle : DownloadProgressState()
    data class Downloading(
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val percent: Int,
        val speedBps: Long
    ) : DownloadProgressState()
    data class ReadyToInstall(val apkPath: String, val versionName: String) : DownloadProgressState()
    data class Failed(val error: UpdateError) : DownloadProgressState()
    object Cancelled : DownloadProgressState()
}

package com.bgs.updater

import android.content.Context
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

object AppUpdateManager {

    private var checkedThisProcess = false
    private var popupShownThisSession = false
    private var checkingInProgress = false

    fun checkOnFreshLaunch(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        config: UpdateConfig
    ) {
        UpdateCheckWorker.schedule(context.applicationContext, config.owner, config.repo, config.appName)

        val prefs = UpdatePreferences(context)
        if (!prefs.autoCheckEnabled) return
        if (checkedThisProcess || checkingInProgress || popupShownThisSession) return

        checkedThisProcess = true
        checkingInProgress = true

        val client = GitHubReleaseClient(context.applicationContext, config)
        val downloader = ApkDownloader(context.applicationContext)

        lifecycleOwner.lifecycleScope.launch {
            try {
                val result = client.checkForUpdate()
                prefs.lastCheckedAtMs = System.currentTimeMillis()
                if (result is UpdateCheckResult.UpdateAvailable && !popupShownThisSession) {
                    prefs.latestKnownVersion = result.release.versionName
                    popupShownThisSession = true
                    UpdateDialog(
                        context = context,
                        lifecycleOwner = lifecycleOwner,
                        config = config,
                        release = result.release,
                        installedVersion = result.installedVersion,
                        downloader = downloader,
                        prefs = prefs,
                        onLater = {}
                    ).show()
                } else if (result is UpdateCheckResult.UpToDate) {
                    prefs.latestKnownVersion = VersionUtils.normalizeVersion(result.latestTag)
                }
            } finally {
                checkingInProgress = false
            }
        }
    }

    fun openSettings(context: Context, config: UpdateConfig) {
        context.startActivity(UpdateSettingsActivity.createIntent(context, config))
    }
}

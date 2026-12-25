package com.bgs.updater

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class UpdateCheckWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val UNIQUE_WORK = "bgs_periodic_update_check"
        private const val CHANNEL_ID = "bgs_app_updates"
        private const val NOTIF_ID = 4103

        fun schedule(context: Context, owner: String, repo: String, appName: String) {
            val input = androidx.work.workDataOf(
                "owner" to owner,
                "repo" to repo,
                "appName" to appName
            )
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<UpdateCheckWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setInputData(input)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }

    override suspend fun doWork(): Result {
        val prefs = UpdatePreferences(applicationContext)
        if (!prefs.autoCheckEnabled) return Result.success()

        val owner = inputData.getString("owner") ?: return Result.success()
        val repo = inputData.getString("repo") ?: return Result.success()
        val appName = inputData.getString("appName") ?: repo

        val client = GitHubReleaseClient(applicationContext, UpdateConfig(owner, repo, appName))
        val res = client.checkForUpdate()
        prefs.lastCheckedAtMs = System.currentTimeMillis()

        if (res is UpdateCheckResult.UpdateAvailable) {
            prefs.latestKnownVersion = res.release.versionName
            showUpdateNotification(appName, res.release.versionName)
        }
        return Result.success()
    }

    private fun showUpdateNotification(appName: String, version: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                applicationContext,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "App Updates", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val launchIntent = applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)
        val pi = if (launchIntent != null) {
            PendingIntent.getActivity(
                applicationContext,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else null

        val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("$appName v$version available")
            .setContentText("Tap to download and install the latest update.")
            .setAutoCancel(true)
            .apply { if (pi != null) setContentIntent(pi) }
            .build()
        nm.notify(NOTIF_ID, notif)
    }
}

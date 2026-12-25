package com.bgs.updater

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.io.File

class UpdateSettingsActivity : ComponentActivity() {

    private lateinit var prefs: UpdatePreferences
    private lateinit var downloader: ApkDownloader
    private var latestRelease: ReleaseInfo? = null
    private var readyApkFile: File? = null

    companion object {
        private const val EXTRA_OWNER = "owner"
        private const val EXTRA_REPO = "repo"
        private const val EXTRA_APP_NAME = "app_name"

        fun createIntent(context: Context, config: UpdateConfig): Intent {
            return Intent(context, UpdateSettingsActivity::class.java).apply {
                putExtra(EXTRA_OWNER, config.owner)
                putExtra(EXTRA_REPO, config.repo)
                putExtra(EXTRA_APP_NAME, config.appName)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val owner = intent.getStringExtra(EXTRA_OWNER) ?: "ayankhatri655-wq"
        val repo = intent.getStringExtra(EXTRA_REPO) ?: "BGS-studio"
        val appName = intent.getStringExtra(EXTRA_APP_NAME) ?: "BGS Art"
        val config = UpdateConfig(owner, repo, appName)

        prefs = UpdatePreferences(this)
        downloader = ApkDownloader(this)
        val client = GitHubReleaseClient(this, config)

        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#090D16"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(24), px(20), px(32))
        }

        val header = TextView(this).apply {
            text = "App Updates"
            textSize = 22f
            setTextColor(Color.WHITE)
            paint.isFakeBoldText = true
            setPadding(0, 0, 0, px(16))
        }

        fun card(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(16), px(16), px(16))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131B2E"))
                cornerRadius = px(18).toFloat()
                setStroke(px(1), Color.parseColor("#1E293B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(14) }
        }

        val infoCard = card()
        val installedTv = TextView(this).apply {
            text = "Current Installed Version: v${VersionUtils.getInstalledVersionName(this@UpdateSettingsActivity)} (code ${VersionUtils.getInstalledVersionCode(this@UpdateSettingsActivity)})"
            textSize = 14f
            setTextColor(Color.WHITE)
        }
        val latestTv = TextView(this).apply {
            val known = prefs.latestKnownVersion.ifBlank { "Not checked" }
            text = "Latest Available Version: ${if (known == "Not checked") known else "v$known"}"
            textSize = 14f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, px(6), 0, 0)
        }
        val lastCheckedTv = TextView(this).apply {
            text = "Last Checked: ${prefs.getLastCheckedFormatted()}"
            textSize = 12.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, px(6), 0, 0)
        }
        infoCard.addView(installedTv)
        infoCard.addView(latestTv)
        infoCard.addView(lastCheckedTv)

        val toggleCard = card().apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val toggleLabel = TextView(this).apply {
            text = "Automatically Check for Updates"
            textSize = 14.5f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val autoSwitch = Switch(this).apply {
            isChecked = prefs.autoCheckEnabled
            setOnCheckedChangeListener { _, isChecked ->
                prefs.autoCheckEnabled = isChecked
            }
        }
        toggleCard.addView(toggleLabel)
        toggleCard.addView(autoSwitch)

        val actionCard = card()
        val statusTv = TextView(this).apply {
            text = "Tap Check for Updates to query GitHub Releases."
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, 0, 0, px(12))
        }
        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        val checkBtn = Button(this).apply {
            text = "Check for Updates"
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0284C7"))
                cornerRadius = px(12).toFloat()
            }
        }
        val downloadInstallBtn = Button(this).apply {
            text = "Download Update"
            visibility = View.GONE
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#059669"))
                cornerRadius = px(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10) }
        }
        actionCard.addView(statusTv)
        actionCard.addView(progressBar)
        actionCard.addView(checkBtn)
        actionCard.addView(downloadInstallBtn)

        val historyCard = card()
        val historyTitle = TextView(this).apply {
            text = "Update History"
            textSize = 14f
            setTextColor(Color.WHITE)
            paint.isFakeBoldText = true
            setPadding(0, 0, 0, px(8))
        }
        val historyTv = TextView(this).apply {
            val items = prefs.getHistoryFormatted()
            text = if (items.isEmpty()) "No updates recorded yet." else items.joinToString("\n")
            textSize = 12.5f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        historyCard.addView(historyTitle)
        historyCard.addView(historyTv)

        root.addView(header)
        root.addView(infoCard)
        root.addView(toggleCard)
        root.addView(actionCard)
        root.addView(historyCard)
        scroll.addView(root)
        setContentView(scroll)

        fun refreshHistory() {
            val items = prefs.getHistoryFormatted()
            historyTv.text = if (items.isEmpty()) "No updates recorded yet." else items.joinToString("\n")
        }

        checkBtn.setOnClickListener {
            checkBtn.isEnabled = false
            statusTv.text = "Checking GitHub Releases..."
            lifecycleScope.launch {
                val res = client.checkForUpdate()
                prefs.lastCheckedAtMs = System.currentTimeMillis()
                lastCheckedTv.text = "Last Checked: ${prefs.getLastCheckedFormatted()}"
                checkBtn.isEnabled = true

                when (res) {
                    is UpdateCheckResult.UpdateAvailable -> {
                        latestRelease = res.release
                        prefs.latestKnownVersion = res.release.versionName
                        latestTv.text = "Latest Available Version: v${res.release.versionName}"
                        statusTv.text = "Update available: v${res.release.versionName} (${VersionUtils.formatBytes(res.release.apkSizeBytes)})"
                        downloadInstallBtn.visibility = View.VISIBLE
                        downloadInstallBtn.text = "Download Update"
                    }
                    is UpdateCheckResult.UpToDate -> {
                        prefs.latestKnownVersion = VersionUtils.normalizeVersion(res.latestTag)
                        latestTv.text = "Latest Available Version: ${res.latestTag}"
                        statusTv.text = "You are on the latest version (v${res.installedVersion})."
                        downloadInstallBtn.visibility = View.GONE
                    }
                    is UpdateCheckResult.Failure -> {
                        statusTv.text = res.error.userMessage
                    }
                }
            }
        }

        downloadInstallBtn.setOnClickListener {
            val ready = readyApkFile
            if (ready != null && ready.exists()) {
                val err = ApkInstaller.launchInstaller(this, ready)
                if (err == UpdateError.UnknownSourcesRequired) {
                    statusTv.text = err.userMessage
                    ApkInstaller.openUnknownSourcesSettings(this)
                } else if (err != null) {
                    statusTv.text = err.userMessage
                } else {
                    prefs.addHistoryEntry(latestRelease?.versionName ?: "", "Installer Launched")
                    refreshHistory()
                }
                return@setOnClickListener
            }

            val rel = latestRelease ?: return@setOnClickListener
            progressBar.visibility = View.VISIBLE
            downloadInstallBtn.isEnabled = false
            downloadInstallBtn.text = "Downloading..."
            lifecycleScope.launch {
                val state = downloader.download(appName, rel) { p ->
                    if (p is DownloadProgressState.Downloading) {
                        progressBar.progress = p.percent
                        statusTv.text = "${p.percent}% • ${VersionUtils.formatBytes(p.bytesDownloaded)} / ${VersionUtils.formatBytes(p.totalBytes)} • ${VersionUtils.formatSpeed(p.speedBps)}"
                    }
                }
                when (state) {
                    is DownloadProgressState.ReadyToInstall -> {
                        val file = File(state.apkPath)
                        when (val v = ApkVerifier.verify(this@UpdateSettingsActivity, file)) {
                            is ApkVerifier.VerificationResult.Valid -> {
                                readyApkFile = file
                                progressBar.progress = 100
                                statusTv.text = "Verified v${v.versionName}. Ready to install."
                                downloadInstallBtn.isEnabled = true
                                downloadInstallBtn.text = "Install Update"
                                prefs.addHistoryEntry(rel.versionName, "Downloaded & Verified")
                                refreshHistory()
                            }
                            is ApkVerifier.VerificationResult.Invalid -> {
                                progressBar.visibility = View.GONE
                                statusTv.text = v.error.userMessage
                                downloadInstallBtn.isEnabled = true
                                downloadInstallBtn.text = "Retry Download"
                            }
                        }
                    }
                    is DownloadProgressState.Failed -> {
                        statusTv.text = state.error.userMessage
                        downloadInstallBtn.isEnabled = true
                        downloadInstallBtn.text = "Retry Download"
                    }
                    else -> {
                        downloadInstallBtn.isEnabled = true
                        downloadInstallBtn.text = "Download Update"
                    }
                }
            }
        }
    }
}

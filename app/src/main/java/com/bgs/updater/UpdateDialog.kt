package com.bgs.updater

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.method.ScrollingMovementMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.io.File

class UpdateDialog(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val config: UpdateConfig,
    private val release: ReleaseInfo,
    private val installedVersion: String,
    private val downloader: ApkDownloader,
    private val prefs: UpdatePreferences,
    private val onLater: () -> Unit
) {
    private var dialog: Dialog? = null
    private var readyApkFile: File? = null

    fun show() {
        val d = Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(true)
            setCanceledOnTouchOutside(false)
        }
        dialog = d

        val dp = context.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(22), px(22), px(22), px(18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131B2E"))
                cornerRadius = px(24).toFloat()
                setStroke(px(1), Color.parseColor("#334155"))
            }
        }

        val badge = TextView(context).apply {
            text = "UPDATE AVAILABLE!"
            textSize = 11f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, 0, 0, px(4))
        }

        val title = TextView(context).apply {
            text = "${config.appName} v${release.versionName}"
            textSize = 20f
            setTextColor(Color.WHITE)
            paint.isFakeBoldText = true
        }

        val meta = TextView(context).apply {
            text = "Current: v$installedVersion  •  Size: ${VersionUtils.formatBytes(release.apkSizeBytes)}\nReleased: ${release.publishedAt}"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, px(6), 0, px(12))
        }

        val notesTitle = TextView(context).apply {
            text = "What's New"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            paint.isFakeBoldText = true
            setPadding(0, 0, 0, px(4))
        }

        val notesText = TextView(context).apply {
            text = release.releaseNotes
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            movementMethod = ScrollingMovementMethod()
        }

        val notesScroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                px(120)
            )
            setPadding(px(12), px(10), px(12), px(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#090D16"))
                cornerRadius = px(14).toFloat()
                setStroke(px(1), Color.parseColor("#1E293B"))
            }
            addView(notesText)
        }

        // Progress UI (hidden initially)
        val progressBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, px(14), 0, 0)
        }

        val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }

        val progressStatus = TextView(context).apply {
            text = "Starting download..."
            textSize = 12.5f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, px(6), 0, 0)
        }

        val errorText = TextView(context).apply {
            visibility = View.GONE
            textSize = 12.5f
            setTextColor(Color.parseColor("#FCA5A5"))
            setPadding(0, px(10), 0, 0)
        }

        progressBox.addView(progressBar)
        progressBox.addView(progressStatus)

        // Buttons row
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, px(18), 0, 0)
        }

        val laterBtn = Button(context).apply {
            text = "Later"
            setTextColor(Color.parseColor("#94A3B8"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                cornerRadius = px(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = px(8)
            }
        }

        val primaryBtn = Button(context).apply {
            text = "Update Now"
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0284C7"))
                cornerRadius = px(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f)
        }

        btnRow.addView(laterBtn)
        btnRow.addView(primaryBtn)

        root.addView(badge)
        root.addView(title)
        root.addView(meta)
        root.addView(notesTitle)
        root.addView(notesScroll)
        root.addView(progressBox)
        root.addView(errorText)
        root.addView(btnRow)

        d.setContentView(root)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val width = (context.resources.displayMetrics.widthPixels * 0.90).toInt()
                .coerceAtMost(px(440))
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        fun startDownload() {
            errorText.visibility = View.GONE
            progressBox.visibility = View.VISIBLE
            primaryBtn.isEnabled = false
            primaryBtn.text = "Downloading..."
            laterBtn.text = "Cancel"

            lifecycleOwner.lifecycleScope.launch {
                val finalState = downloader.download(config.appName, release) { state ->
                    if (state is DownloadProgressState.Downloading) {
                        progressBar.progress = state.percent
                        val dl = VersionUtils.formatBytes(state.bytesDownloaded)
                        val tot = VersionUtils.formatBytes(state.totalBytes)
                        val spd = VersionUtils.formatSpeed(state.speedBps)
                        progressStatus.text = "${state.percent}%  •  $dl / $tot  •  $spd"
                    }
                }

                when (finalState) {
                    is DownloadProgressState.ReadyToInstall -> {
                        val file = File(finalState.apkPath)
                        when (val verify = ApkVerifier.verify(context, file)) {
                            is ApkVerifier.VerificationResult.Valid -> {
                                readyApkFile = file
                                progressBar.progress = 100
                                progressStatus.text = "Verified & ready to install (v${verify.versionName})"
                                primaryBtn.isEnabled = true
                                primaryBtn.text = "Install Now"
                                laterBtn.text = "Later"
                                prefs.addHistoryEntry(release.versionName, "Downloaded & Verified")
                            }
                            is ApkVerifier.VerificationResult.Invalid -> {
                                progressBox.visibility = View.GONE
                                errorText.visibility = View.VISIBLE
                                errorText.text = verify.error.userMessage
                                primaryBtn.isEnabled = true
                                primaryBtn.text = "Retry"
                                laterBtn.text = "Later"
                            }
                        }
                    }
                    is DownloadProgressState.Failed -> {
                        errorText.visibility = View.VISIBLE
                        errorText.text = finalState.error.userMessage
                        primaryBtn.isEnabled = true
                        primaryBtn.text = "Retry"
                        laterBtn.text = "Later"
                    }
                    is DownloadProgressState.Cancelled -> {
                        progressBox.visibility = View.GONE
                        primaryBtn.isEnabled = true
                        primaryBtn.text = "Update Now"
                        laterBtn.text = "Later"
                    }
                    else -> {}
                }
            }
        }

        laterBtn.setOnClickListener {
            if (downloader.isDownloading()) {
                downloader.cancel()
            } else {
                d.dismiss()
                onLater()
            }
        }

        primaryBtn.setOnClickListener {
            val file = readyApkFile
            if (file != null && file.exists()) {
                val err = ApkInstaller.launchInstaller(context, file)
                if (err == UpdateError.UnknownSourcesRequired) {
                    errorText.visibility = View.VISIBLE
                    errorText.text = err.userMessage
                    ApkInstaller.openUnknownSourcesSettings(context)
                } else if (err != null) {
                    errorText.visibility = View.VISIBLE
                    errorText.text = err.userMessage
                } else {
                    prefs.addHistoryEntry(release.versionName, "Installer Launched")
                }
            } else {
                startDownload()
            }
        }

        d.setOnCancelListener {
            if (downloader.isDownloading()) downloader.cancel()
            onLater()
        }

        d.show()
    }
}

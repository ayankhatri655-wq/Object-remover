package com.ayan.objectremover.inpaint

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.PowerManager
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.ayan.objectremover.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import kotlin.math.roundToInt

data class BackgroundJobState(
    val isRunning: Boolean = false,
    val progress: Float = 0f,
    val detail: String? = null,
    val completedMessage: String? = null
)

/**
 * Foreground service that runs video object removal in the background even when the user
 * switches apps or turns off the screen, keeping a live progress notification and partial wake lock.
 */
class VideoProcessingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var activeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                activeJob?.cancel()
                _jobState.value = BackgroundJobState(
                    isRunning = false,
                    completedMessage = "Video processing cancelled"
                )
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val videoUriStr = intent.getStringExtra(EXTRA_VIDEO_URI) ?: return START_NOT_STICKY
                val maskPath = intent.getStringExtra(EXTRA_MASK_PATH) ?: return START_NOT_STICKY
                val engineName = intent.getStringExtra(EXTRA_ENGINE_TYPE) ?: EngineType.FAST_LOCAL.name
                val engineType = runCatching { EngineType.valueOf(engineName) }.getOrDefault(EngineType.FAST_LOCAL)

                val initialNotification = buildProgressNotification(
                    title = "Removing object from video",
                    text = "Preparing frames...",
                    progress = 0,
                    max = 100
                )
                startForegroundCompat(initialNotification)
                startProcessing(Uri.parse(videoUriStr), File(maskPath), engineType)
            }
        }
        return START_NOT_STICKY
    }

    private fun startProcessing(videoUri: Uri, maskFile: File, engineType: EngineType) {
        activeJob?.cancel()
        activeJob = serviceScope.launch {
            acquireWakeLock()
            val modelManager = ModelManager(applicationContext)
            val onnxEngine = OnnxInpaintingEngine(modelManager)
            val fastEngine = FastLocalInpaintingEngine()
            val videoRemover = VideoObjectRemover(applicationContext)

            val outDir = File(cacheDir, "video_out").apply { mkdirs() }
            val outFile = File(outDir, "ObjectRemover_${System.currentTimeMillis()}.mp4")

            try {
                _jobState.value = BackgroundJobState(
                    isRunning = true,
                    progress = 0.02f,
                    detail = "Inspecting video..."
                )

                val videoInfo = videoRemover.inspectVideo(videoUri)
                    ?: error("Failed to read video metadata")
                val maskBitmap = BitmapFactory.decodeFile(maskFile.absolutePath)
                    ?: error("Failed to load mask")

                val engine: InpaintingEngine = if (engineType == EngineType.ONNX_AI && modelManager.getStatus().isAvailable) {
                    onnxEngine
                } else {
                    fastEngine
                }

                val result = videoRemover.processVideo(
                    videoInfo = videoInfo,
                    maskBitmap = maskBitmap,
                    engine = engine,
                    outputFile = outFile
                ) { currentFrame, totalFrames ->
                    val pct = ((currentFrame * 100f) / totalFrames.coerceAtLeast(1)).roundToInt().coerceIn(0, 100)
                    val detail = "Frame $currentFrame / $totalFrames"
                    _jobState.value = BackgroundJobState(
                        isRunning = true,
                        progress = currentFrame.toFloat() / totalFrames.coerceAtLeast(1),
                        detail = detail
                    )
                    notificationManager.notify(
                        NOTIFICATION_ID,
                        buildProgressNotification(
                            title = "Removing object from video",
                            text = detail,
                            progress = pct,
                            max = 100
                        )
                    )
                }

                maskBitmap.recycle()

                result.onSuccess { processedFile ->
                    val saved = withContext(Dispatchers.IO) {
                        writeVideoToMediaStore(processedFile)
                    }
                    processedFile.delete()
                    val msg = if (saved) {
                        "Video saved to Movies/ObjectRemover"
                    } else {
                        "Video processed, but failed to save to Gallery"
                    }
                    _jobState.value = BackgroundJobState(isRunning = false, completedMessage = msg)
                    showCompletionNotification(msg)
                }.onFailure { err ->
                    val msg = "Video failed: ${err.message ?: "Unknown error"}"
                    _jobState.value = BackgroundJobState(isRunning = false, completedMessage = msg)
                    showCompletionNotification(msg)
                }
            } catch (e: Exception) {
                val msg = if (e is kotlinx.coroutines.CancellationException) {
                    "Video processing cancelled"
                } else {
                    "Video failed: ${e.message ?: "Unknown error"}"
                }
                _jobState.value = BackgroundJobState(isRunning = false, completedMessage = msg)
                showCompletionNotification(msg)
            } finally {
                maskFile.delete()
                outFile.delete()
                onnxEngine.close()
                releaseWakeLock()
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ObjectRemover::VideoProcessingLock")
            .apply { acquire(30 * 60 * 1000L) }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Background Object Removal",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress while removing objects in the background"
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildProgressNotification(
        title: String,
        text: String,
        progress: Int,
        max: Int
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VideoProcessingService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(max, progress, progress == 0)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelIntent)
            .build()
    }

    private fun showCompletionNotification(message: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("Object Remover")
            .setContentText(message)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        notificationManager.notify(COMPLETION_NOTIFICATION_ID, notification)
    }

    private fun writeVideoToMediaStore(videoFile: File): Boolean {
        val resolver = applicationContext.contentResolver
        val filename = "ObjectRemover_${System.currentTimeMillis()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, filename)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_MOVIES}/ObjectRemover"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false

        return try {
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(videoFile).use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            } ?: return false

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }
            true
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            false
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.ayan.objectremover.action.START_VIDEO"
        const val ACTION_CANCEL = "com.ayan.objectremover.action.CANCEL_VIDEO"
        const val EXTRA_VIDEO_URI = "extra_video_uri"
        const val EXTRA_MASK_PATH = "extra_mask_path"
        const val EXTRA_ENGINE_TYPE = "extra_engine_type"

        private const val CHANNEL_ID = "object_remover_processing"
        private const val NOTIFICATION_ID = 1001
        private const val COMPLETION_NOTIFICATION_ID = 1002

        private val _jobState = MutableStateFlow(BackgroundJobState())
        val jobState: StateFlow<BackgroundJobState> = _jobState.asStateFlow()

        fun clearCompletedMessage() {
            _jobState.value = _jobState.value.copy(completedMessage = null)
        }
    }
}
